package com.alex.mfppro.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit

private const val TAG = "Repo"

/** Round a base-asset size down to the market's precision. */
fun roundSize(size: Double, m: Market?): Double =
    BigDecimal.valueOf(size).setScale(m?.sizeDecimals ?: 6, RoundingMode.DOWN).toDouble()
private const val BACKGROUND_GRACE_MS = 20_000L
/**
 * Risk snapshot (floors, margin) of an account holding positions or orders; [RISK_NEAR_MS] when close to a loss limit.
 * Equity is worked out locally from balance and live marks: these reads only move the floors (daily reset, trailing drawdown).
 */
private const val RISK_REFRESH_MS = 5 * 60_000L
private const val RISK_NEAR_MS = 150_000L
/** An account with less than this share of its loss allowance left is polled at [RISK_NEAR_MS]. */
private const val RISK_NEAR_ROOM = 0.25
/** Risk snapshot of an active account with nothing open: its balance only moves through fills. */
private const val RISK_IDLE_MS = 30 * 60_000L
/** REST cross-check of positions and orders: a safety net under the account stream. */
private const val CROSS_CHECK_MS = 30 * 60_000L
/**
 * Least time between background rounds that send GETs. MFP allows 120 authenticated GETs an hour per user,
 * shared by every key and device; each device keeps 55, and the user's own reads (fills, journal, ticket) need most.
 */
private const val RISK_GAP_MS = 150_000L
/** The first rounds after process start come this close together, so a cold start fills in quickly. */
private const val RISK_START_GAP_MS = 10_000L
private const val RISK_START_ROUNDS = 4
/** Trading policy: accounts in play, then the rest. A failed fetch is tried again after [POLICY_RETRY_MS]. */
private const val POLICY_PLAY_MS = 30 * 60_000L
private const val POLICY_IDLE_MS = 2 * 3_600_000L
private const val POLICY_RETRY_MS = 10 * 60_000L
/** With no accounts known from the stream, one account list call at most this often. */
private const val ACCOUNTS_LIST_MS = 15 * 60_000L
private const val POST_TRADE_DEBOUNCE_MS = 2_000L
/** A post-trade risk read waits until the account's last one is this old: the balance is on the stream already. */
private const val POST_TRADE_MIN_AGE_MS = 90_000L
private const val STALE_AFTER_MS = 60_000L

class Repo(val prefs: Prefs) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http = OkHttpClient.Builder()
        .pingInterval(5, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    val rest = RestApi(http)
    val trade = TradeApi(http)
    val oiHistory = OiHistoryApi(http)
    val account = AccountStream(http, scope, prefs) { k, id, c -> rest.fills(k, id, c) }
    val market = MarketStream(http, scope)

    /** Public trade prints straight from the venues, for the cross-exchange tape. */
    val venueTrades by lazy { VenueTrades(http) }

    /** Macro factors (VIX, 10Y, DXY) for analysis only. */
    val factors by lazy { FactorFeed(http) }

    /** Candle history for a market or a macro factor. */
    suspend fun history(m: Market, interval: String, bars: Int): List<Candle> =
        if (m.provider == FactorFeed.PROVIDER) factors.candles(m, interval, bars) else market.candleHistory(m.provider, m.coin, interval, bars)

    /** One-line results of trading actions, shown as snackbars. */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages = _messages.asSharedFlow()
    fun postMessage(text: String) { _messages.tryEmit(text) }

    /** What happened to a trading action, for the result banner. [ok] null = still in progress (queued). */
    data class TradeEvent(val what: String, val ok: Boolean?, val status: String, val detail: String, val time: Long = System.currentTimeMillis())
    private val _tradeEvents = MutableSharedFlow<TradeEvent>(extraBufferCapacity = 16)
    val tradeEvents = _tradeEvents.asSharedFlow()

    private val _markets = MutableStateFlow<List<Market>>(emptyList())
    val markets = _markets.asStateFlow()
    private val _selected = MutableStateFlow(prefs.selectedAccounts)
    val selected = _selected.asStateFlow()
    private val _apiKey = MutableStateFlow(prefs.apiKey)
    val apiKey = _apiKey.asStateFlow()
    // Declared before init: trackPositionMarks() reads it on startup.
    private val _realtime = MutableStateFlow(prefs.realtimePnl)
    val realtime = _realtime.asStateFlow()

    private var pauseJob: Job? = null
    private var riskJob: Job? = null
    /** App on screen. In the background the monitor keeps mark ticks only and checks less often. */
    private val _visible = MutableStateFlow(true)
    val visible = _visible.asStateFlow()

    init {
        Opens.configure(prefs.dayOpenZone, prefs.dayOpenHour)
        // The market feed needs the API key too (Bearer on the upgrade); say so once when MFP refuses it.
        market.setKey(_apiKey.value)
        scope.launch { market.blocked.collect { it?.let(::postMessage) } }
        scope.launch { market.notices.collect(::postMessage) }
        scope.launch { account.notices.collect(::postMessage) }
        loadMarkets()
        _apiKey.value?.let { account.start(it) }
        trackPositionMarks()
        // The daily open changes on the dot, whatever is on screen.
        scope.launch {
            while (isActive) {
                delay((Opens.untilNextDay() + 300).coerceIn(1_000, 60_000))
                if (rollDay()) loadOverviewExtras()
            }
        }
    }

    /** The app came on screen or left it (Android process lifecycle; desktop window shown or minimised). */
    fun setVisible(on: Boolean) {
        _visible.value = on
        if (on) onForeground() else onBackground()
    }

    /** A new default network (Wi-Fi <-> mobile, VPN, dock) leaves old sockets dead: reconnect at once. */
    fun networkChanged() {
        account.reconnect(); market.reconnect()
    }

    // ---- trading -------------------------------------------------------

    /** Closed positions (whole trades), newest first, up to [maxPages] × 100. */
    suspend fun closedPositions(accountId: String, maxPages: Int = 20): List<ClosedPosition> {
        val key = _apiKey.value ?: error("Add an API key first")
        val out = ArrayList<ClosedPosition>()
        var cursor: String? = null
        repeat(maxPages) {
            val page = rest.closedPositions(key, accountId, cursor)
            out += page.data
            cursor = page.nextCursor
            if (!page.hasMore || cursor == null) return out
        }
        return out
    }

    /** Fill history for the journal, newest first (up to 2,000 fills). */
    suspend fun fills(accountId: String, maxPages: Int = 20): List<Fill> {
        val key = _apiKey.value ?: error("Add an API key first")
        val out = ArrayList<Fill>()
        var cursor: String? = null
        repeat(maxPages) {
            val page = rest.fills(key, accountId, cursor)
            out += page.data
            cursor = page.nextCursor
            if (!page.hasMore || cursor == null) return out
        }
        return out
    }

    /** Smart market orders: several small IOC pieces that never pay past the candle. */
    val smart by lazy { SmartMarket(this) }
    fun smartMarket(label: String, rq: SmartRequest) = smart.start(label, rq)
    internal fun smartEvent(what: String, ok: Boolean?, status: String, detail: String, accountId: String? = null) {
        _tradeEvents.tryEmit(TradeEvent(what, ok, status, detail))
        if (ok != null) refreshRiskSoon(accountId)
    }

    /** A fill as the account stream sent it (REST-shaped by [AccountStream]), or null if it doesn't read as one. */
    fun fillOf(o: JsonObject): Fill? = runCatching { restJson.decodeFromJsonElement(Fill.serializer(), o) }.getOrNull()
        ?.takeIf { it.id.isNotBlank() && it.fillPrice > 0 }
        ?.let { f -> if (f.notional <= 0) f.copy(notional = f.size * f.fillPrice) else f }

    /** The saved max slippage, kept inside what MFP accepts on [accountId] (its trading policy names a floor and a ceiling). */
    fun slippageBps(accountId: String?): Double {
        val b = accountId?.let { _policies.value[it]?.slippageToleranceBps }
        val want = prefs.slippageBps.toDouble()
        val lo = b?.min?.takeIf { it > 0 } ?: want
        val hi = b?.max?.takeIf { it >= lo } ?: maxOf(want, lo)
        return want.coerceIn(lo, hi)
    }

    private fun requireKey(): String? = _apiKey.value.also { if (it == null) _messages.tryEmit("Add an API key first") }

    /**
     * Every trading result goes to the result banner: green tick, red cross, or amber while queued.
     * [accountId]: the account traded; its risk snapshot is refreshed once things settle.
     */
    private fun report(what: String, r: TradeResult, accountId: String? = null): TradeResult {
        _tradeEvents.tryEmit(
            when (r) {
                is TradeResult.Ok -> {
                    val st = r.order?.status?.lowercase()
                    when {
                        // Accepted by the API but the engine turned it down.
                        st == "rejected" || st == "canceled" || st == "cancelled" || st == "expired" ->
                            TradeEvent(what, false, st.replaceFirstChar { it.uppercase() }, "The order was not executed")
                        r.queued -> TradeEvent(what, null, "Queued", "Waiting for the venue")
                        else -> TradeEvent(what, true, when (st) {
                            "filled" -> "Filled"; "open", "new", "resting" -> "Placed"; "partially_filled" -> "Partly filled"
                            "triggered", "pending" -> "Pending"; null -> "Done"; else -> st.replace('_', ' ').replaceFirstChar { it.uppercase() }
                        }, r.order?.let { o -> listOfNotNull(o.side.uppercase().ifBlank { null }, o.type.replace('_', ' ').ifBlank { null }, (o.limitPrice ?: o.triggerPrice)?.let { "@ " + com.alex.mfppro.ui.fmtPrice(it) }).joinToString(" ") } ?: "")
                    }
                }
                // Plain words for the rejections a trader can act on.
                is TradeResult.Rejected -> TradeEvent(what, false, "Rejected", when (r.code) {
                    "exposure_cap" -> "Market exposure cap reached: size down or close some first"
                    "venue_conflict" -> "You already hold this on another venue: close that first or switch venue"
                    "network" -> "No answer from MFP. Check open orders before retrying; a retry of the same order reuses its key, so it can't go in twice. (${r.message})"
                    "stale_snapshot" -> "The TP/SL changed on MFP since the app last saw it. Wait a moment and try again." + (r.requestId?.let { " (req ${it.take(8)})" } ?: "")
                    // TradeApi words these itself: lockout end time, hourly room and retry time, the rate-limit wait.
                    else -> r.message
                } + if (r.code !in setOf("exposure_cap", "venue_conflict", "network")) "  [${r.code}]" else "")
            }
        )
        // MFP: refresh the trading policy after a rejection, not on a timer alone; only the rejected account's.
        // Picked up by the next post-trade read or background round.
        if (r is TradeResult.Rejected) {
            if (accountId != null) { policyAt.remove(accountId); policyRetryAt.remove(accountId) } else { policyAt.clear(); policyRetryAt.clear() }
        }
        refreshRiskSoon(accountId)
        return r
    }

    suspend fun placeScaled(label: String, body: JsonObject): TradeResult {
        val key = requireKey() ?: return TradeResult.Rejected("no_key", "No API key")
        return report(label, trade.placeScaled(key, body), body.str("account_id"))
    }

    suspend fun placeOrder(label: String, body: JsonObject): TradeResult {
        val key = requireKey() ?: return TradeResult.Rejected("no_key", "No API key")
        return report(label, trade.placeOrder(key, body), body.str("account_id"))
    }

    /**
     * Market close of [fraction] of the position, or a limit close at [limitPrice].
     * With [postOnly] the limit must rest: MFP rejects it instead of filling it at market
     * when it would cross the book.
     */
    suspend fun closePosition(p: Position, fraction: Double = 1.0, limitPrice: Double? = null, postOnly: Boolean = false): TradeResult {
        val key = requireKey() ?: return TradeResult.Rejected("no_key", "No API key")
        val m = market(p.marketId)
        val body = buildJsonObject {
            if (fraction < 1.0) put("size", roundSize(p.size * fraction, m))
            if (limitPrice != null) {
                put("type", "limit"); put("limit_price", m?.let { com.alex.mfppro.ui.snapTick(limitPrice, it) } ?: limitPrice)
                if (!postOnly) put("marketable_limit_acknowledged", true)
            } else {
                put("type", "market")
                market.marks.value[p.feedKey]?.let { put("expected_price", it) }
            }
        }
        val what = if (fraction < 1.0) "Close ${kotlin.math.round(fraction * 100).toInt()}% ${p.symbol}" else "Close ${p.symbol}"
        var r = trade.closePosition(key, p.id, body, p.accountId)
        val exits = exitsOf(p)
        if (r is TradeResult.Rejected && r.code == "rule_violation" && exits.isNotEmpty()) {
            // A triggered TP/SL limit resting for the full size blocks the close. A full market close
            // drops the exits anyway, so cancel them and try once more; a partial close says why.
            r = if (fraction >= 1.0 && limitPrice == null) {
                exits.forEach { trade.cancelOrder(key, it.id, p.accountId) }
                trade.closePosition(key, p.id, body, p.accountId)
            } else r.copy(message = r.message + " · A triggered TP/SL may be holding the size: cancel it under Orders first")
        }
        return report(what, r, p.accountId)
    }

    /**
     * Reduce-only chase close: rests at the best ask (closing a long) or bid (closing a short),
     * [offset] further out in price, and follows the touch on MFP's server until filled.
     * [cap] is the worst price it may follow to.
     */
    suspend fun chaseClose(p: Position, fraction: Double, offset: Double, cap: Double?): TradeResult {
        val m = market(p.marketId)
        val what = if (fraction < 1.0) "Chase close ${kotlin.math.round(fraction * 100).toInt()}% ${p.symbol}" else "Chase close ${p.symbol}"
        return placeOrder(what, buildJsonObject {
            put("type", "chase"); put("account_id", p.accountId); put("market_id", p.marketId)
            put("side", if (p.isLong) "sell" else "buy")
            put("size", roundSize(p.size * fraction, m))
            put("leverage", p.leverage); put("margin_mode", p.marginMode)
            put("reduce_only", true)
            put("chase_offset", offset)
            cap?.let { put("chase_cap_price", it) }
        })
    }

    /** Flip a position: one market order for twice its size on the other side. */
    suspend fun reverse(p: Position): TradeResult = placeOrder("Reverse ${p.symbol}", buildJsonObject {
        put("type", "market"); put("account_id", p.accountId); put("market_id", p.marketId)
        put("side", if (p.isLong) "sell" else "buy")
        put("size", roundSize(p.size * 2, market(p.marketId)))
        put("leverage", p.leverage); put("margin_mode", p.marginMode)
        // MFP rejects target_position_id on market orders; the size alone flips the position.
        put("slippage_tolerance_bps", slippageBps(p.accountId))
        market.marks.value[p.feedKey]?.let { put("expected_price", it) }
    })

    fun exitsOf(p: Position): List<Order> =
        account.accounts.value[p.accountId]?.orders?.values.orEmpty()
            .filter { it.marketId == p.marketId }
            .mapNotNull { o ->
                when {
                    o.exitGroup != null -> o
                    // A resting reduce-only limit on the closing side for the full size is the TP; a partial
                    // one is a scale-out the user placed and stays an ordinary order.
                    o.isRestingExit && o.side == (if (p.isLong) "sell" else "buy") && o.size >= p.size * 0.999 -> o.copy(restingTp = true)
                    else -> null
                }
            }

    /**
     * Set (or with null remove) the position's TP and SL in one atomic batch.
     * [tpExec] / [slExec] pick "market" (trigger, then market close) or "limit" (a resting
     * reduce-only limit at the price); null keeps what an existing exit uses, or the saved default.
     */
    suspend fun setTpSl(
        p: Position, tp: Double?, sl: Double?, label: String = "TP/SL ${p.symbol}",
        tpExec: String? = null, slExec: String? = null, retried: Boolean = false,
    ): TradeResult {
        val key = requireKey() ?: return TradeResult.Rejected("no_key", "No API key")
        val all = exitsOf(p)
        // Resting limits aren't MFP exit orders: they are cancelled and placed one by one.
        val current = all.filter { !it.isRestingExit }
        val restingCancels = mutableListOf<Order>()
        var restingPlace: Double? = null
        var restingModify: Pair<Order, Double>? = null
        val ops = mutableListOf<JsonObject>()
        val placed = mutableMapOf<String, Int>()
        // Every exit price lands on the market's tick (breakeven at an average entry, guard stops, drags).
        val m = market(p.marketId)
        fun snap(v: Double?) = v?.let { x -> m?.let { com.alex.mfppro.ui.snapTick(x, it) } ?: x }
        for ((group, price) in listOf("tp" to snap(tp), "sl" to snap(sl))) {
            val asked = if (group == "tp") tpExec else slExec
            val resting = all.filter { it.exitGroup == group && it.isRestingExit }
            var exec = asked ?: all.firstOrNull { it.exitGroup == group }?.exitExecution ?: if (group == "tp") prefs.tpExecution else prefs.slExecution
            if (group == "sl" && exec == "rest") exec = "limit" // a stop can not rest on the book
            val existing = current.filter { it.exitGroup == group }
            if (exec == "rest") {
                // Cancel any trigger TP; keep a resting one already at this price and size.
                existing.forEach { ops += buildJsonObject { put("kind", "cancel"); put("order_id", it.id) } }
                val keepRest = if (price == null) null else resting.firstOrNull()
                restingCancels += resting.filter { it !== keepRest }
                if (keepRest != null && price != null) {
                    if (keepRest.limitPrice != price || keepRest.size != p.size) restingModify = keepRest to price
                } else if (price != null) restingPlace = price
                continue
            }
            restingCancels += resting
            // Modify can't change how an exit executes; switching means cancel and place again.
            val keep = existing.firstOrNull()?.takeIf { it.exitExecution == exec }
            if (price == null) {
                existing.forEach { ops += buildJsonObject { put("kind", "cancel"); put("order_id", it.id) } }
            } else if (keep != null) {
                // One exit follows the whole position. With several (partial TPs) only this one moves,
                // keeping its own size, and the others stay where they are.
                val size = if (existing.size == 1) p.size else keep.size
                if (keep.exitPrice != price || keep.size != size)
                    ops += buildJsonObject { put("kind", "modify"); put("order_id", keep.id); put("price", price); put("size", size) }
            } else {
                existing.forEach { ops += buildJsonObject { put("kind", "cancel"); put("order_id", it.id) } }
                placed[group] = ops.size
                ops += buildJsonObject { put("kind", "place"); put("group", group); put("execution_type", exec); put("price", price); put("size", p.size) }
            }
        }
        // Pair a freshly placed TP and SL as OCO so one filling cancels the other.
        val t = placed["tp"]; val s = placed["sl"]
        if (t != null && s != null) {
            ops[t] = JsonObject(ops[t] + ("oco_pair_with_operation_index" to JsonPrimitive(s)))
            ops[s] = JsonObject(ops[s] + ("oco_pair_with_operation_index" to JsonPrimitive(t)))
        }
        if (ops.isEmpty() && restingCancels.isEmpty() && restingPlace == null && restingModify == null) return TradeResult.Ok(null)
        var r: TradeResult = TradeResult.Ok(null)
        if (ops.isNotEmpty()) {
            r = trade.replaceExits(key, p, current, ops)
            // Older limit exits may be known to MFP by their trigger rather than their limit: try that once.
            if (r is TradeResult.Rejected && r.code == "stale_snapshot" && current.any { it.triggerPrice != null && it.limitPrice != null })
                r = trade.replaceExits(key, p, current, ops, armPrice = true)
            // Still stale: the app's copy of the exits is out of date (a missed modify/replace event).
            // Load them fresh and build the batch again from what MFP actually has.
            if (r is TradeResult.Rejected && (r as TradeResult.Rejected).code == "stale_snapshot" && !retried && freshExits(key, p) != null)
                return setTpSl(p.fresh(), tp, sl, label, tpExec, slExec, retried = true)
            if (r is TradeResult.Rejected) return report(label, r, p.accountId)
        }
        // Old resting TPs go before the new one is placed, so reduce-only size never overlaps.
        for (o in restingCancels) {
            val c = trade.cancelOrder(key, o.id, p.accountId)
            if (c is TradeResult.Rejected) return report(label, c, p.accountId)
        }
        restingModify?.let { (o, px) ->
            r = trade.modifyOrder(key, o.id, px, p.size.takeIf { it != o.size }, p.accountId)
            // Not modifiable (or gone): fall back to a fresh resting limit.
            if (r is TradeResult.Rejected && (r as TradeResult.Rejected).code != "network") {
                val c = trade.cancelOrder(key, o.id, p.accountId)
                if (c !is TradeResult.Rejected) restingPlace = px
            }
        }
        restingPlace?.let { px ->
            // No marketable acknowledgement: MFP refuses it rather than filling at market if it would cross.
            r = trade.placeOrder(key, buildJsonObject {
                put("type", "limit"); put("account_id", p.accountId); put("market_id", p.marketId)
                put("side", if (p.isLong) "sell" else "buy")
                put("size", p.size); put("limit_price", px)
                put("leverage", p.leverage); put("margin_mode", p.marginMode)
                put("reduce_only", true)
            })
        }
        return report(label, r, p.accountId)
    }

    /** The position as the stream has it now (size may have changed since [this] was captured). */
    private fun Position.fresh() = account.accounts.value[accountId]?.positions?.get(id) ?: this

    /** Pull working orders from REST into the stream state; returns the position's exits, or null on failure. */
    private suspend fun freshExits(key: String, p: Position): List<Order>? {
        val at = System.currentTimeMillis()
        val list = runCatching { rest.workingOrders(key, p.accountId) }.getOrNull() ?: return null
        // A full page may be cut off (MFP pages at 100): never drop orders on the strength of it.
        if (list.size < 100) account.reconcileOrders(p.accountId, list, at).join()
        return exitsOf(p)
    }

    /** Move one TP/SL order to [price], leaving every other exit (and its size) as it is. */
    suspend fun moveExit(p: Position, o: Order, price: Double): TradeResult {
        // A resting limit TP is a plain reduce-only limit, not an exit order: exit-order edits can't move it.
        if (o.isRestingExit) return moveLimit(p, o, price)
        val key = requireKey() ?: return TradeResult.Rejected("no_key", "No API key")
        val label = "${if (o.exitGroup == "tp") "TP" else "SL"} ${p.symbol}"
        val px = market(p.marketId)?.let { com.alex.mfppro.ui.snapTick(price, it) } ?: price
        fun op(id: String, size: Double) = buildJsonObject { put("kind", "modify"); put("order_id", id); put("price", px); put("size", size) }
        // Only real exit orders go in the batch's snapshot; resting limit TPs would make MFP refuse it.
        val current = exitsOf(p).filter { !it.isRestingExit }
        var r = trade.replaceExits(key, p, current, listOf(op(o.id, o.size)))
        if (r is TradeResult.Rejected && r.code == "stale_snapshot" && current.any { it.triggerPrice != null && it.limitPrice != null })
            r = trade.replaceExits(key, p, current, listOf(op(o.id, o.size)), armPrice = true)
        if (r is TradeResult.Rejected && r.code == "stale_snapshot") {
            // Reload from MFP; the order may have been replaced under a new id at the same price.
            val fresh = freshExits(key, p)?.filter { !it.isRestingExit }
            val again = fresh?.firstOrNull { it.id == o.id } ?: fresh?.firstOrNull { it.exitGroup == o.exitGroup && it.exitPrice == o.exitPrice }
            if (fresh != null && again != null) r = trade.replaceExits(key, p.fresh(), fresh, listOf(op(again.id, again.size)))
        }
        return report(label, r, p.accountId)
    }

    /** Reduce-only limit orders working against [p] (limit take-profits placed as plain limits). */
    fun reduceLimitsOf(p: Position): List<Order> =
        account.accounts.value[p.accountId]?.orders?.values.orEmpty().filter {
            it.exitGroup == null && it.reduceOnly && it.limitPrice != null && it.triggerPrice == null &&
                (it.marketId == p.marketId || it.symbol == p.symbol) && (it.side == "sell") == p.isLong
        }

    /**
     * Move a reduce-only limit to [price]. Modified in place first, so the position is never without
     * it; only if MFP won't modify it is it cancelled and placed again. Never marketable: a price
     * through the book is refused rather than filled at market.
     */
    suspend fun moveLimit(p: Position, o: Order, price: Double): TradeResult {
        val key = requireKey() ?: return TradeResult.Rejected("no_key", "No API key")
        val label = "Limit ${p.symbol} → ${"%.6g".format(java.util.Locale.US, price)}"
        val px = market(p.marketId)?.let { com.alex.mfppro.ui.snapTick(price, it) } ?: price
        val m = trade.modifyOrder(key, o.id, px, accountId = p.accountId)
        if (m !is TradeResult.Rejected) return report(label, m, p.accountId)
        if (m.code == "network" || m.code == "account_trader_lockout_active" || m.code == "rate_limited") return report(label, m, p.accountId)
        val c = trade.cancelOrder(key, o.id, p.accountId)
        val gone = c is TradeResult.Rejected && (c.code == "not_found" || c.code == "order_not_found")
        if (c is TradeResult.Rejected && !gone) return report(label, c, p.accountId)
        // Gone already: it may just have filled. Size from the position as it is now, or stop if it's closed.
        val now = if (gone) account.accounts.value[p.accountId]?.positions?.get(p.id) ?: return report(label, c, p.accountId) else p
        val size = minOf(o.size, now.size)
        return placeOrder(label, buildJsonObject {
            put("client_order_id", "mfppro-" + java.util.UUID.randomUUID().toString().take(13))
            put("account_id", p.accountId); put("market_id", p.marketId)
            put("side", o.side); put("size", roundSize(size, market(p.marketId)))
            put("leverage", o.leverage ?: now.leverage); put("margin_mode", now.marginMode)
            put("reduce_only", true)
            put("type", "limit"); put("limit_price", px)
        })
    }

    /** Move the stop loss to the entry price, keeping any take profit. */
    suspend fun breakeven(p: Position): TradeResult {
        val tp = exitsOf(p).firstOrNull { it.exitGroup == "tp" }?.exitPrice
        return setTpSl(p, tp, p.entryPrice, "Breakeven ${p.symbol}")
    }

    /**
     * Breakeven for a losing position: a reduce-only limit at the entry price for the full size, a sell
     * closing a long or a buy closing a short. It rests on the book and closes the position if price
     * comes back to entry. Sent post-only (no marketable acknowledgement), so if price has already
     * crossed entry MFP turns it down instead of filling it at market.
     */
    suspend fun breakevenLimit(p: Position): TradeResult {
        val m = market(p.marketId)
        return placeOrder("Breakeven limit ${p.symbol}", buildJsonObject {
            put("type", "limit"); put("account_id", p.accountId); put("market_id", p.marketId)
            put("side", if (p.isLong) "sell" else "buy")
            put("size", roundSize(p.size, m))
            put("leverage", p.leverage); put("margin_mode", p.marginMode)
            put("reduce_only", true)
            put("limit_price", m?.let { com.alex.mfppro.ui.snapTick(p.entryPrice, it) } ?: p.entryPrice)
        })
    }

    suspend fun cancelOrder(o: Order): TradeResult {
        val key = requireKey() ?: return TradeResult.Rejected("no_key", "No API key")
        return report("Cancel ${o.symbol}", trade.cancelOrder(key, o.id, o.accountId.ifBlank { null }), o.accountId.ifBlank { null })
    }

    suspend fun closeAll(accountIds: Collection<String>) {
        val key = requireKey() ?: return
        for (id in accountIds) {
            val name = account.accounts.value[id]?.account?.name ?: id
            report("Close all ($name)", trade.closeAll(key, id), id)
        }
    }

    fun market(marketId: String) = _markets.value.firstOrNull { it.marketId == marketId }

    /** Accounts traded since the last post-trade refresh ran. */
    private val postTradeIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var postTradeJob: Job? = null

    /**
     * One refresh after trading settles: restarted by every result, it runs 2 s after the last one and
     * fetches only the risk snapshot (floors, margin: not on the stream) of the accounts traded, plus the
     * policy if due. An account read less than 90 s before waits until those 90 s are up; one read since
     * things settled (a background round) is enough and skips it.
     * Positions, orders and fills come from the account stream; the slow cross-check is in [startRiskRefresh].
     */
    @Synchronized private fun refreshRiskSoon(accountId: String? = null) {
        postTradeIds += accountId ?: _tradeAccount.value ?: return
        postTradeJob?.cancel()
        val settled = System.currentTimeMillis() + POST_TRADE_DEBOUNCE_MS
        postTradeJob = scope.launch {
            delay(POST_TRADE_DEBOUNCE_MS)
            val key = _apiKey.value ?: return@launch
            // Each id leaves the set only once fetched: a newer result that restarts this mid-way keeps the rest.
            // Longest unread first: those are ready soonest.
            for (id in postTradeIds.sortedBy { riskAt[it] ?: 0L }) {
                var last = riskAt[id] ?: 0L
                while (last < settled && last + POST_TRADE_MIN_AGE_MS > System.currentTimeMillis()) {
                    delay(last + POST_TRADE_MIN_AGE_MS - System.currentTimeMillis())
                    last = riskAt[id] ?: 0L
                }
                val st = account.accounts.value[id]
                if (last < settled && (st == null || st.account.status == "active")) {
                    refreshAccount(key, id)
                    riskAt[id] = System.currentTimeMillis()
                }
                postTradeIds.remove(id)
            }
        }
    }

    fun setApiKey(key: String?) {
        prefs.apiKey = key
        _apiKey.value = key
        if (key == null) account.stop() else account.start(key)
        market.setKey(key)
        startRiskRefresh()
    }

    /** The account the Markets screen and order ticket trade on. */
    private val _tradeAccount = MutableStateFlow(prefs.tradeAccountId)
    val tradeAccount = _tradeAccount.asStateFlow()
    fun setTradeAccount(id: String) { prefs.tradeAccountId = id; _tradeAccount.value = id }

    fun setSelected(ids: Set<String>) {
        prefs.selectedAccounts = ids
        _selected.value = ids
    }

    /** Bumped on every refresh; screens that load REST data once key their loads on it. */
    private val _refreshTick = MutableStateFlow(0)
    val refreshTick = _refreshTick.asStateFlow()
    @Volatile private var backgroundAt = 0L
    @Volatile private var foreground = true

    /**
     * Pull everything fresh without restarting the app: a new account snapshot (no resume),
     * a new market socket with chart history, markets and the overview stats, and a tick for
     * screens that loaded REST data. [manual] (a pull or a tap) also refetches every policy,
     * one per background round, and lets the next round go at once; a return to the app
     * ([onForeground]) leaves both on their clocks.
     */
    @Volatile private var lastRefreshAt = 0L

    fun refreshAll(manual: Boolean = true) {
        // Repeated pulls or badge taps would reopen the account socket each time (MFP caps sockets per key).
        val now = System.currentTimeMillis()
        if (now - lastRefreshAt < 3_000) return
        lastRefreshAt = now
        pauseJob?.cancel()
        account.resync()
        market.refresh()
        loadMarkets(force = true)
        // The 1h bars are not dropped: a refetch of every market is minutes of MFP's history allowance.
        // 1h and 4h changes now come from one per-market 1h fetch: a refresh lets every market load again.
        extrasLoadedAt = 0; chg1hAtById.clear()
        if (manual) { policyAt.clear(); policyRetryAt.clear(); roundAt = 0 }
        startRiskRefresh()
        _refreshTick.update { it + 1 }
    }

    /** [refreshAll], then wait (up to 8 s) until the account stream is live again. */
    suspend fun refreshAndWait() {
        refreshAll()
        // conn still reads Live until the serial reconnect runs: first see it leave Live, then come back.
        kotlinx.coroutines.withTimeoutOrNull(1_500) { account.conn.first { it != Conn.Live } }
        kotlinx.coroutines.withTimeoutOrNull(8_000) {
            account.conn.first { it == Conn.Live || it == Conn.AuthFailed || it == Conn.Off }
        }
    }

    private fun onForeground() {
        foreground = true
        pauseJob?.cancel()
        val away = if (backgroundAt > 0) System.currentTimeMillis() - backgroundAt else 0
        backgroundAt = 0
        // After a minute or more away the resume cursor and REST data are likely stale: start clean.
        // With the monitor service the sockets stayed open and current the whole time: keep them (a new
        // one costs a full snapshot and one of MFP's connection admissions) and only refresh the REST side.
        rollDay()
        if (monitoring) {
            account.resume(fresh = away > BACKGROUND_GRACE_MS, keepHealthy = true)
            market.resume(fresh = away > BACKGROUND_GRACE_MS, keepHealthy = true)
            startRiskRefresh()
            if (_markets.value.isEmpty()) loadMarkets()
            if (away > STALE_AFTER_MS) _refreshTick.update { it + 1 }
            return
        }
        if (away > STALE_AFTER_MS) { refreshAll(manual = false); return }
        // Away past the grace period the sockets were closed (or the frozen process left them backed up):
        // open fresh ones. A shorter switch keeps them and just probes, so app switching doesn't burn
        // MFP's connection admissions.
        val fresh = away > BACKGROUND_GRACE_MS
        account.resume(fresh = fresh)
        market.resume(fresh = fresh)
        startRiskRefresh()
        if (_markets.value.isEmpty()) loadMarkets()
    }

    /** While the monitor service runs, the sockets stay open in the background. */
    @Volatile private var monitoring = false
    fun setBackgroundMonitoring(on: Boolean) { monitoring = on; if (on) onForeground() }

    private fun onBackground() {
        foreground = false
        backgroundAt = System.currentTimeMillis()
        if (monitoring) return
        riskJob?.cancel()
        pauseJob = scope.launch {
            delay(BACKGROUND_GRACE_MS)
            // Checked again on each stream's thread: a thawed process can run this after onForeground.
            account.pause { !foreground }
            market.pause { !foreground }
        }
    }

    /** Every venue per instrument (default first), for switching venue on the trade screen. */
    private val _venues = MutableStateFlow<List<Market>>(emptyList())
    val venues = _venues.asStateFlow()
    private fun loadVenues() = scope.launch {
        runCatching { rest.allVenues() }.onSuccess { list -> _venues.value = list.filter { it.tradingEnabled } }
    }

    /** 4-hour change per market, from the same hourly candles as [chg1h] (see [load1h]). */
    private val _chg4h = MutableStateFlow<Map<String, Double>>(emptyMap())
    val chg4h = _chg4h.asStateFlow()
    /** Same load as [load1h]: one hourly fetch per market serves both the 1h and the 4h change. */
    fun load4h() = load1h()

    /**
     * Rolling 1-hour and 4-hour change per market, both from one fetch of 30 hourly candles (the
     * same request the custom daily open reads, so it is often cached already). The candles are
     * fetched once every 15 minutes per market (MFP allows 30 history requests a minute per key,
     * and the list holds over a hundred markets); between fetches the changes are
     * worked out again from the bars in hand and the live price, at no cost.
     */
    private val _chg1h = MutableStateFlow<Map<String, Double>>(emptyMap())
    val chg1h = _chg1h.asStateFlow()
    // Per market, so the scanner's short list doesn't hold back the full market list.
    private val chg1hAtById = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val bars1h = java.util.concurrent.ConcurrentHashMap<String, List<Candle>>()

    private fun livePrice(m: Market, bars: List<Candle>, now: Long): Double? =
        market.stats.value[m.feedKey]?.markPx ?: market.marks.value[m.feedKey]
            ?: bars.last().takeIf { now - it.openTime < 3_600_000L + 6 * 60_000 }?.c

    /** The live price against the price an hour ago, read inside the hourly bar it falls in (open to close, pro rata). */
    private fun hourChange(m: Market, bars: List<Candle>): Double? {
        val now = ServerClock.now()
        val t = now - 3_600_000L
        val bar = bars.lastOrNull { it.openTime <= t && t < it.openTime + 3_600_000L } ?: return null
        val frac = (t - bar.openTime) / 3_600_000.0
        val ref = (bar.o + (bar.c - bar.o) * frac).takeIf { it > 0 } ?: return null
        val last = livePrice(m, bars, now) ?: return null
        return (last / ref - 1) * 100
    }

    /** The live price against the open of the hourly bar three before the running one (about 4 hours). */
    private fun fourHourChange(m: Market, bars: List<Candle>): Double? {
        if (bars.size < 4) return null
        val now = ServerClock.now()
        // Bars too old to have a running bar among them say nothing about the last 4 hours.
        if (now - bars.last().openTime > 2 * 3_600_000L) return null
        val open = bars[bars.size - 4].o.takeIf { it > 0 } ?: return null
        val last = livePrice(m, bars, now) ?: bars.last().c
        return (last / open - 1) * 100
    }

    fun load1h(only: List<Market> = _markets.value) {
        // Screens keep their timers in the background; the history allowance is for what's on screen.
        if (!_visible.value || market.isPaused) return
        val now = System.currentTimeMillis()
        // Fresh numbers from the bars in hand; a market whose bars have aged out shows nothing rather than an old figure.
        fun setOrDrop(out: MutableMap<String, Double>, id: String, v: Double?) { if (v != null) out[id] = v else out.remove(id) }
        _chg1h.update { cur -> HashMap(cur).also { out -> for (m in only) { val b = bars1h[m.marketId] ?: continue; setOrDrop(out, m.marketId, hourChange(m, b)) } } }
        _chg4h.update { cur -> HashMap(cur).also { out -> for (m in only) { val b = bars1h[m.marketId] ?: continue; setOrDrop(out, m.marketId, fourHourChange(m, b)) } } }
        val vol = market.stats.value
        val due = only.filter { now - (chg1hAtById[it.marketId] ?: 0L) >= 15 * 60_000 }.sortedByDescending { vol[it.feedKey]?.dayNtlVlm ?: 0.0 }
        if (due.isEmpty()) return
        due.forEach { chg1hAtById[it.marketId] = now }
        scope.launch {
            // The day opens behind the default sort go first; both draw on the same 30 requests a minute.
            extrasJob?.join()
            // A few at a time, checking before each: hidden or paused halfway, the rest wait for the next pass.
            val gate = kotlinx.coroutines.sync.Semaphore(3)
            for (m in due) launch {
                gate.acquire()
                try {
                    if (!_visible.value || market.isPaused) { chg1hAtById.remove(m.marketId); return@launch }
                    val c = runCatching { market.candleHistory(m.provider, m.coin, "1h", 30) }.getOrNull().orEmpty()
                    if (c.size >= 5) {
                        bars1h[m.marketId] = c
                        hourChange(m, c)?.let { v -> _chg1h.update { it + (m.marketId to v) } }
                        fourHourChange(m, c)?.let { v -> _chg4h.update { it + (m.marketId to v) } }
                    } else chg1hAtById.remove(m.marketId) // nothing came back: next pass (an empty answer is cached in the stream, at no cost)
                } finally { gate.release() }
            }
        }
    }

    private fun loadMarkets(force: Boolean = false) = scope.launch {
        loadVenues()
        if (force) runCatching { rest.markets() }.onSuccess { list -> _markets.value = list.filter { it.tradingEnabled }.sortedBy { it.symbol } }
        var wait = 1_000L
        while (isActive && _markets.value.isEmpty()) {
            runCatching { rest.markets() }
                .onSuccess { list -> _markets.value = list.filter { it.tradingEnabled }.sortedBy { it.symbol } }
                .onFailure { Log.w(TAG, "markets: ${it.message}"); delay(wait); wait = minOf(wait * 2, 30_000) }
        }
    }

    /**
     * When each account's risk snapshot and position/order cross-check were last fetched. Kept here, not in
     * the refresh job, so a restart (every foreground, key change, pull to refresh) carries on from where it
     * was instead of sweeping every account again.
     */
    private val riskAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val crossAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var accountsListAt = 0L
    /** Start of the last background round that sent GETs, and how many there have been since process start. */
    @Volatile private var roundAt = 0L
    @Volatile private var rounds = 0
    /** Whether GET /v1/accounts carries the risk floors (null: not seen yet). False: one account read per round, for good. */
    @Volatile private var listHasFloors: Boolean? = null
    /** Active accounts the list returned without floors: read one by one. */
    private val listMisses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * After the account stream comes back from a drop, the busy accounts get one cross-check (at the next round,
     * ~10 s later at the soonest, once the snapshot has settled): events may have gone missing while it was down.
     */
    private val reconnectWatch = scope.launch {
        var wasLive = false
        var everLive = false
        account.conn.collect { c ->
            val live = c == Conn.Live
            if (live && !wasLive && everLive) {
                val soon = System.currentTimeMillis() - CROSS_CHECK_MS + 10_000
                for (id in crossAt.keys) crossAt[id] = minOf(crossAt[id] ?: soon, soon)
            }
            if (live) everLive = true
            wasLive = live
        }
    }

    /**
     * The stream carries realized balance only; floors and rule room come from REST. Each account is due on
     * its own clock: every 5 min while it holds positions or orders (150 s once less than a quarter of its loss
     * allowance is left, as the drawdown floor can trail equity), every 30 min with nothing open (its balance
     * only moves through fills, which refresh it after the trade anyway), twice as long in the background.
     * Breached or finished accounts: never.
     *
     * The work goes in rounds at least [RISK_GAP_MS] apart ([RISK_START_GAP_MS] for the first few after process
     * start); the gap and the count live in fields, so a restart of this job (every foreground) doesn't reset them.
     * A round sends at most one risk read, one policy read and one cross-check (2 GETs). The risk read is one
     * GET /v1/accounts for every account while that list carries the floors, else the most overdue account
     * alone (busy first). Positions and orders come from the account stream; REST checks them only every
     * 30 min per busy account (and once after a stream reconnect), never in the background.
     */
    private fun startRiskRefresh() {
        riskJob?.cancel()
        val key = _apiKey.value ?: return
        riskJob = scope.launch {
            var tries = 0
            while (isActive) {
                val known = account.accounts.value.values
                if (known.isEmpty()) {
                    // Give the stream a moment to list the accounts; failing that, one list call now and then.
                    if (tries++ < 10) { delay(1_000); continue }
                    val now = System.currentTimeMillis()
                    if (now - accountsListAt > ACCOUNTS_LIST_MS) {
                        accountsListAt = now
                        runCatching { rest.accounts(key) }.onSuccess(::mergeAccountList)
                    }
                    delay(5_000); continue
                }
                val vis = _visible.value
                val now = System.currentTimeMillis()
                if (now - roundAt < (if (rounds < RISK_START_ROUNDS) RISK_START_GAP_MS else RISK_GAP_MS)) { delay(5_000); continue }
                val marks = market.marks.value
                val active = known.filter { it.account.status == "active" }
                val due = active.mapNotNull { s ->
                    val id = s.account.id
                    // The first cross-check comes a full interval after the account is first seen: the snapshot is fresh.
                    crossAt.putIfAbsent(id, now)
                    val busy = s.positions.isNotEmpty() || s.orders.isNotEmpty()
                    val near = s.positions.isNotEmpty() && (riskOf(s, marks).roomFraction ?: 1.0) < RISK_NEAR_ROOM
                    val every = (if (near) RISK_NEAR_MS else if (busy) RISK_REFRESH_MS else RISK_IDLE_MS) * (if (vis) 1 else 2)
                    val late = now - (riskAt[id] ?: 0L) - every
                    if (late >= 0) Triple(id, busy, late) else null
                }.sortedWith(compareByDescending<Triple<String, Boolean, Long>> { it.second }.thenByDescending { it.third })
                val riskId = due.firstOrNull()?.first
                // The trade account's policy first, then the longest unread.
                val tradeId = _tradeAccount.value
                val policyId = active.map { it.account.id }.filter(::policyDue)
                    .sortedWith(compareBy<String> { it != tradeId }.thenBy { policyAt[it] ?: 0L }).firstOrNull()
                val crossId = if (!vis) null else active.filter { s -> (s.positions.isNotEmpty() || s.orders.isNotEmpty()) &&
                    now - (crossAt[s.account.id] ?: now) >= CROSS_CHECK_MS }.minByOrNull { crossAt[it.account.id] ?: now }?.account?.id
                if (riskId == null && policyId == null && crossId == null) { delay(5_000); continue }
                // Stamped before sending: a restart mid-round (foreground) must not start another at once.
                roundAt = now; rounds++
                if (riskId != null) {
                    if (listHasFloors == false || riskId in listMisses) {
                        riskAt[riskId] = now
                        refreshAccount(key, riskId, policy = false)
                    } else {
                        // Refused (budget) or failed: nothing more for risk this round.
                        runCatching { rest.accounts(key) }.onSuccess { list ->
                            mergeAccountList(list)
                            // Not in the list as active (the stream and REST disagree): wait its interval, not the next round.
                            if (listHasFloors != false && riskId !in listMisses && (riskAt[riskId] ?: 0L) < now) riskAt[riskId] = now
                        }.onFailure { Log.w(TAG, "accounts: ${it.message}") }
                    }
                }
                policyId?.let { fetchPolicy(key, it) }
                crossId?.let { crossAt[it] = now; crossCheck(key, it) }
                delay(5_000)
            }
        }
    }

    /**
     * Risk from GET /v1/accounts. Only items whose risk carries floors are merged: [AccountStream.mergeRisk]
     * replaces the whole block, so one without would wipe them (rule requirements missing from the list are
     * kept from what the account had). Learns whether the list carries floors at all.
     */
    private fun mergeAccountList(list: List<Account>) {
        val now = System.currentTimeMillis()
        val active = list.filter { it.status == "active" }
        val floored = active.filter { it.risk?.dailyLossFloor != null || it.risk?.maxDrawdownFloor != null }
        if (listHasFloors != false && active.isNotEmpty()) listHasFloors = floored.isNotEmpty()
        listMisses.clear()
        if (floored.isNotEmpty()) listMisses += active.filter { it !in floored }.map { it.id }
        for (acc in floored) {
            val r = acc.risk ?: continue
            // mergeRisk only updates accounts the stream holds: one it doesn't is not marked read.
            val old = (account.accounts.value[acc.id] ?: continue).account.risk
            account.mergeRisk(if (r.requirements != null || old?.requirements == null) acc else acc.copy(risk = r.copy(requirements = old.requirements)))
            riskAt[acc.id] = now
        }
    }

    /** Keep a mark-price subscription for every market with an open position. */
    /** Value positions off the live order book instead of mark ticks (display and alerts). */
    fun setRealtime(on: Boolean) {
        prefs.realtimePnl = on
        market.realtime = on
        _realtime.value = on
    }

    // Price feeds for every held market: mark ticks, plus the book when valuing in real time.
    private fun trackPositionMarks() = scope.launch {
        market.realtime = prefs.realtimePnl
        var held = emptySet<Sub>()
        // Order books only while the app is on screen: in the background mark ticks are enough for alerts,
        // and every held market's full book is the heaviest feed there is.
        kotlinx.coroutines.flow.combine(account.accounts, _realtime, _visible) { m, rt, vis ->
            m.values.flatMap { it.positions.values }.flatMap {
                listOfNotNull(Sub("ticks", it.provider, it.coin), if (rt && vis) Sub("books", it.provider, it.coin) else null)
            }.toSet()
        }
            .distinctUntilChanged()
            .collect { want ->
                (want - held).forEach { market.acquire(it) }
                (held - want).forEach { market.release(it) }
                held = want
            }
    }

    /** Exposure caps per account; they rarely change, so fetched at most every 30 min (2 h for accounts not in play). */
    private val _policies = MutableStateFlow<Map<String, TradingPolicy>>(emptyMap())
    val policies = _policies.asStateFlow()
    private val policyAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** A policy fetch that failed is not tried again before this. */
    private val policyRetryAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Policies: every 30 min for accounts in play, every 2 h for the rest (and at once after a rejection). */
    private fun policyDue(id: String): Boolean {
        val now = System.currentTimeMillis()
        if (now < (policyRetryAt[id] ?: 0L)) return false
        val st = account.accounts.value[id]
        val inPlay = st == null || st.positions.isNotEmpty() || st.orders.isNotEmpty() || id == _tradeAccount.value
        return now - (policyAt[id] ?: 0) > (if (inPlay) POLICY_PLAY_MS else POLICY_IDLE_MS)
    }

    private suspend fun fetchPolicy(key: String, id: String) {
        runCatching { rest.tradingPolicy(key, id) }.onSuccess { pol ->
            policyAt[id] = System.currentTimeMillis(); policyRetryAt.remove(id); _policies.update { it + (id to pol) }
            Competitions.ids = if (pol.competition != null) Competitions.ids + id else Competitions.ids - id
        }.onFailure { Log.w(TAG, "policy $id: ${it.message}"); policyRetryAt[id] = System.currentTimeMillis() + POLICY_RETRY_MS }
    }

    /** Rule floors and margin from REST, and the policy when due unless [policy] is false (the round fetches its own). */
    private suspend fun refreshAccount(key: String, id: String, policy: Boolean = true) {
        val acc = runCatching { rest.account(key, id) }.onFailure { Log.w(TAG, "account $id: ${it.message}") }.getOrNull() ?: return
        account.mergeRisk(acc)
        if (policy && acc.status == "active" && policyDue(id)) fetchPolicy(key, id)
    }

    /** REST cross-check of positions and orders: a safety net under the account stream. */
    private suspend fun crossCheck(key: String, id: String) {
        val asked = System.currentTimeMillis()
        runCatching { rest.positions(key, id) }.onSuccess { account.reconcilePositions(id, it, asked) }
            .onFailure { Log.w(TAG, "positions $id: ${it.message}") }
        refreshOrders(key, id, asked)
    }

    /** REST cross-check of working orders. A full page may be cut off (MFP pages at 100): never drop orders on the strength of it. */
    private suspend fun refreshOrders(key: String, id: String, asked: Long = System.currentTimeMillis()) {
        runCatching { rest.workingOrders(key, id) }.onSuccess { if (it.size < 100) account.reconcileOrders(id, it, asked) }
            .onFailure { Log.w(TAG, "orders $id: ${it.message}") }
    }

    // ---- market overview ----------------------------------------------

    private val _classes = MutableStateFlow(AssetClasses.decode(prefs.assetClasses))
    val classes = _classes.asStateFlow()
    private val _extras = MutableStateFlow(restoredOpens())
    val extras = _extras.asStateFlow()
    private var extrasLoadedAt = 0L
    private var extrasJob: Job? = null
    /** The session (its start time) the day opens in [extras] belong to. */
    @Volatile private var opensDay = Opens.dayStart()

    /** The opens found earlier today, so "today" is right from the first frame after a restart. */
    private fun restoredOpens(): Map<String, MarketExtra> {
        val lines = prefs.dayOpens.split('\n')
        if (lines.firstOrNull() != "${Opens.dayStart()}|${Opens.key}") return emptyMap()
        return lines.drop(1).mapNotNull { l ->
            val open = l.substringAfterLast('=', "").toDoubleOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            l.substringBeforeLast('=') to MarketExtra(dayOpen = open)
        }.toMap()
    }

    private fun saveOpens() {
        val day = opensDay
        val rows = _extras.value.mapNotNull { (id, e) -> e.dayOpen?.takeIf { it > 0 }?.let { "$id=$it" } }
        if (day == Opens.dayStart()) prefs.dayOpens = (listOf("$day|${Opens.key}") + rows).joinToString("\n")
    }

    /**
     * A new session has started (00:00 UTC, or the open time set in Settings): the opens of the
     * day before go at once instead of lingering until each market is reloaded, which at the
     * history allowance takes minutes. Caught on the dot, a market with a live price opens at
     * that price until its daily candle is read. True when the day changed.
     */
    @Synchronized private fun rollDay(): Boolean {
        val day = Opens.dayStart()
        if (opensDay == day) return false
        val onTheDot = ServerClock.now() - day < 20_000
        opensDay = day
        extrasJob?.cancel(); extrasLoadedAt = 0
        val byId = _markets.value.associateBy { it.marketId }
        _extras.update { m ->
            m.mapValues { (id, e) ->
                e.copy(dayOpen = if (onTheDot) byId[id]?.let { market.freshMark(it.feedKey, 15_000) } else null)
            }
        }
        saveOpens()
        return true
    }

    /** New daily open time: apply it and reload the opens behind every "today" change. */
    fun setDayOpen(zoneId: String, hour: Int) {
        prefs.dayOpenZone = zoneId; prefs.dayOpenHour = hour
        Opens.configure(zoneId, hour)
        extrasJob?.cancel(); extrasLoadedAt = 0
        opensDay = Opens.dayStart()
        _extras.update { m -> m.mapValues { it.value.copy(dayOpen = null) } }
        loadOverviewExtras()
    }

    /** Asset classes (cached), then 7-day change and 24h OI change for every market, every 15 min at most. */
    fun loadOverviewExtras() {
        rollDay()
        if (!_visible.value || extrasJob?.isActive == true || ServerClock.now() - extrasLoadedAt < 15 * 60_000 &&
            extrasLoadedAt >= Opens.dayStart()) return
        val day = opensDay
        extrasJob = scope.launch {
            extrasStopped = false
            runCatching { AssetClasses.load(http) }.onSuccess {
                if (it.isNotEmpty()) { _classes.value = it; prefs.assetClasses = AssetClasses.encode(it) }
            }
            // Busiest first: history requests are rationed (30 a minute), so the markets that matter fill in first.
            val vol = market.stats.value
            val list = _markets.value.sortedByDescending { vol[it.feedKey]?.dayNtlVlm ?: 0.0 }
            // First the opens still missing, straight from the venue where it publishes candles (Binance: most
            // of the list). That takes seconds; through MFP's rationed history the same list takes minutes, and
            // until then those rows could only show the rolling 24h.
            val missing = list.filter { (_extras.value[it.marketId]?.dayOpen ?: 0.0) <= 0 }
            if (missing.isNotEmpty()) {
                val fast = kotlinx.coroutines.sync.Semaphore(8)
                kotlinx.coroutines.coroutineScope {
                    for (m in missing) launch {
                        fast.acquire()
                        try {
                            val open = runCatching { oiHistory.openAt(m.provider, m.coin, day) }.getOrNull() ?: return@launch
                            if (day == opensDay) _extras.update { it + (m.marketId to (it[m.marketId] ?: MarketExtra()).copy(dayOpen = open)) }
                        } finally { fast.release() }
                    }
                }
                if (day == opensDay) saveOpens()
            }
            val gate = kotlinx.coroutines.sync.Semaphore(4)
            val done = java.util.concurrent.atomic.AtomicInteger()
            kotlinx.coroutines.coroutineScope {
                for (m in list) launch {
                    gate.acquire()
                    try {
                        // Hidden or paused halfway: the rest waits for the next load (this one isn't marked done).
                        if (!_visible.value || market.isPaused) { extrasStopped = true; return@launch }
                        val oi = runCatching { oiHistory.change24h(m.provider, m.coin) }.getOrNull()
                        // Shown straight away: it comes from the venue, not from MFP's rationed history.
                        if (oi != null) _extras.update { it + (m.marketId to (it[m.marketId] ?: MarketExtra()).copy(oi24h = oi)) }
                        // 40 daily bars: the same request as the charts' and sessions' daily history, so one
                        // cached answer (kept until the day rolls) serves them all.
                        val days = market.candleHistory(m.provider, m.coin, "1d", 40)
                        // Custom open time: today's open from hourly candles (UTC days don't line up).
                        val hours = if (Opens.custom) runCatching { market.candleHistory(m.provider, m.coin, "1h", 30) }.getOrNull() else null
                        val week = if (days.size >= 2) {
                            val ref = if (days.size >= 8) days[days.size - 8].c else days.first().o
                            // The daily bars are cached all day: the live price, not their last close, ends the week.
                            val last = market.freshMark(m.feedKey, 60_000) ?: days.last().c
                            if (ref > 0) (last / ref - 1) * 100 else null
                        } else null
                        // Answers that arrive after the day has turned belong to yesterday.
                        if (day != opensDay) return@launch
                        // A load that came back empty keeps what the last one found (always from today: see rollDay).
                        _extras.update {
                            val old = it[m.marketId]
                            it + (m.marketId to MarketExtra(week ?: old?.week, oi ?: old?.oi24h, Opens.dayOpen(days, hours) ?: old?.dayOpen))
                        }
                        // Kept as they come in: a restart halfway through the load starts from these.
                        if (done.incrementAndGet() % 10 == 0) saveOpens()
                    } finally { gate.release() }
                }
            }
            if (day != opensDay) return@launch
            saveOpens()
            if (extrasStopped) return@launch
            extrasLoadedAt = ServerClock.now()
        }
    }
    /** The last overview-extras load stopped early (hidden or paused): not counted as done. */
    @Volatile private var extrasStopped = false

    // ---- economic calendar --------------------------------------------

    private val _calendar = MutableStateFlow(CalendarState())
    val calendar = _calendar.asStateFlow()
    private var calendarJob: Job? = null
    private var calendarEarnings = emptySet<String>()

    /**
     * Loads the calendar, at most every 5 minutes (MFP caches it at the edge for that long, and each
     * call counts against the key's GET budget). [earnings]: stock symbols whose earnings to add, one
     * extra call each, so only the first three are asked for. [force] skips the wait.
     */
    fun loadCalendar(earnings: Collection<String> = emptyList(), force: Boolean = false) {
        val key = _apiKey.value ?: run { _calendar.update { it.copy(error = "Add an API key to load the calendar") }; return }
        val want = earnings.map { it.uppercase() }.filter { Regex("^[A-Z0-9.-]{1,32}$").matches(it) }.distinct().take(3).toSet()
        val cur = _calendar.value
        val fresh = cur.loadedAt > 0 && System.currentTimeMillis() - cur.loadedAt < 5 * 60_000 && cur.error == null
        if (calendarJob?.isActive == true || (fresh && !force && calendarEarnings.containsAll(want))) return
        _calendar.update { it.copy(loading = true) }
        calendarJob = scope.launch {
            runCatching {
                val base = rest.economicCalendar(key)
                // A symbol MFP does not list as a stock is turned down; the rest of the calendar still stands.
                val extra = want.flatMap { sym ->
                    runCatching { rest.economicCalendar(key, sym).events.filter { it.scope == "earnings_us" } }.getOrDefault(emptyList())
                }
                base to (base.events + extra).distinctBy { it.id }.sortedBy { it.time }
            }.onSuccess { (base, events) ->
                calendarEarnings = want
                _calendar.value = CalendarState(events, System.currentTimeMillis(), truncated = base.truncated)
            }.onFailure { e ->
                // Keep what was shown; the screen says it is stale.
                _calendar.update { it.copy(loading = false, error = e.message ?: "Couldn't load the calendar") }
            }
        }
    }
}

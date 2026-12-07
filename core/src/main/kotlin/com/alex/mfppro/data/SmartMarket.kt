package com.alex.mfppro.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Smart market order: the size goes out in several small immediate-or-cancel limit orders instead
 * of one market order, and no piece may pay past the candle.
 *
 * Why: a plain MFP market order walks the venue's book for its whole size, so a large one fills
 * well away from the last trade, outside the candle on the chart. Each piece here is
 *  - priced at the candle's edge (high for a buy, low for a sell, of the forming 1-minute candle and
 *    the one before it). MFP fills a crossing limit like a market order but never worse than its
 *    limit, so the fill stays inside the candle;
 *  - no larger than half of what the book shows inside that edge, so it does not sweep the levels;
 *  - sent only after the book has updated since the last piece, so the levels have had time to refill.
 * When price sits at the edge (a breakout), it waits for the candle to extend rather than chase.
 * Whatever is not filled when [SMART_TIMEOUT_MS] runs out is left unfilled and reported.
 */
object SmartPlan {
    /** Share of the book inside the candle that one piece may take. */
    const val TAKE = 0.5

    /** The worst price a piece may pay: the edge of the last two 1-minute candles, or null without fresh ones. */
    fun bound(candles: List<Candle>, buy: Boolean, now: Long): Double? {
        val recent = candles.takeLast(2).filter { now - it.openTime < 3 * 60_000L && it.h > 0 && it.l > 0 }
        if (recent.isEmpty()) return null
        return if (buy) recent.maxOf { it.h } else recent.minOf { it.l }
    }

    /** Size resting on the side the order takes from, at [bound] or better. */
    fun depthInside(book: Book, buy: Boolean, bound: Double): Double =
        (if (buy) book.asks.filter { it.px <= bound } else book.bids.filter { it.px >= bound }).sumOf { it.sz }

    /** Smallest size MFP accepts at [px], on the market's size step. */
    fun minSize(m: Market, px: Double): Double {
        val raw = maxOf(m.minSize, if (px > 0) m.minNotional * 1.02 / px else 0.0)
        return BigDecimal.valueOf(raw).setScale(m.sizeDecimals, RoundingMode.UP).toDouble()
    }

    /**
     * The next piece, or 0 to wait. At most [piece] and at most [TAKE] of [depth]. A remainder too
     * small to send by itself rides along with this piece when the book inside the candle covers it;
     * otherwise this piece is cut so that a sendable remainder is left.
     */
    fun slice(remaining: Double, piece: Double, depth: Double, m: Market, px: Double): Double {
        val min = minSize(m, px)
        if (remaining < min) return 0.0
        var s = minOf(remaining, piece, depth * TAKE)
        if (remaining - s in 1e-12..min) s = if (remaining <= depth) remaining else remaining - min
        s = roundSize(s, m)
        return if (s < min) 0.0 else s
    }

    /**
     * How much of a piece of [sent] executed, or null while MFP is still working on it.
     * On a filled order `size` is what executed; `filled_size` only counts earlier fragments and is
     * 0 for an order that filled in one go, so reading it alone counts a full fill as nothing.
     */
    fun executed(o: Order?, sent: Double): Double? {
        val fragments = o?.filledSize?.takeIf { it > 0 } ?: 0.0
        return when (o?.status?.lowercase()) {
            "filled" -> (fragments + o.size).takeIf { it > 0 }?.coerceAtMost(sent) ?: sent
            "rejected", "canceled", "cancelled", "expired" -> fragments.coerceAtMost(sent)
            else -> null
        }
    }
}

const val SMART_TIMEOUT_MS = 60_000L

data class SmartRequest(
    val accountId: String, val market: Market, val buy: Boolean, val size: Double,
    val leverage: Number, val marginMode: String, val reduceOnly: Boolean = false,
    val tp: Double? = null, val sl: Double? = null,
)

/** Runs smart market orders for a [Repo]; they outlive the screen that started them. */
class SmartMarket(private val repo: Repo) {
    /** Number of smart orders working now. */
    val running = MutableStateFlow(0)
    @Volatile private var stopAll = 0L
    private val fills = ConcurrentHashMap<String, Pair<Double, Double>>() // client order id -> price, size

    init {
        repo.scope.launch {
            repo.account.fills.collect { f ->
                val cid = f.str("client_order_id") ?: return@collect
                if (!cid.startsWith(PREFIX)) return@collect
                val px = f.dbl("fill_price") ?: f.dbl("price") ?: return@collect
                val sz = f.dbl("size") ?: return@collect
                fills.merge(cid, px to sz) { a, b -> ((a.first * a.second + b.first * b.second) / (a.second + b.second)) to (a.second + b.second) }
            }
        }
    }

    /** Stop every working smart order after the piece in flight; what has filled stays. */
    fun stop() { stopAll = System.currentTimeMillis() }

    fun start(label: String, rq: SmartRequest): Job = repo.scope.launch {
        running.value += 1
        try { run(label, rq) } finally { running.value -= 1 }
    }

    private suspend fun run(label: String, rq: SmartRequest) {
        val key = repo.apiKey.value ?: run { repo.smartEvent(label, false, "Rejected", "Add an API key first"); return }
        val m = rq.market
        val subs = listOf(Sub("candles", m.provider, m.coin, "1m"), Sub("books", m.provider, m.coin))
        subs.forEach { repo.market.acquire(it) }
        val startedAt = System.currentTimeMillis()
        val runId = UUID.randomUUID().toString().take(8)
        val pieces = repo.prefs.smartPieces.coerceIn(2, 20)
        val cooldown = maxOf(400L, repo.policies.value[rq.accountId]?.limits?.orderCooldownMs?.toLong() ?: 0L)
        val word = if (rq.buy) "buy" else "sell"
        var filled = 0.0; var cost = 0.0; var orders = 0; var strikes = 0
        var worst: Double? = null
        var why: String? = null
        var waiting = "price"
        var lastBookTime = -1L; var lastSendAt = 0L; var lastNoteAt = startedAt
        // The position itself is the last word on what has filled: if it has grown by more than the
        // pieces counted here, the count is behind and nothing more goes out on top of it.
        fun held(): Double? = repo.account.accounts.value[rq.accountId]?.positions?.values
            ?.filter { it.inMarket(m) }?.sumOf { if (it.isLong) it.size else -it.size }
        val heldAtStart = held()
        repo.smartEvent(label, null, "Smart 0%", "Working ${fmtSz(rq.size)} ${m.symbol} in up to $pieces pieces")
        try {
            while (true) {
                val now = System.currentTimeMillis()
                val moved = held()?.let { h -> heldAtStart?.let { (h - it) * if (rq.buy) 1 else -1 } }
                if (moved != null && moved > filled + 1e-9) {
                    val px = worst ?: repo.market.marks.value[m.feedKey] ?: 0.0
                    cost += (moved - filled) * px; filled = moved
                }
                val remaining = rq.size - filled
                if (stopAll >= startedAt) { why = "stopped"; break }
                if (now - startedAt > SMART_TIMEOUT_MS) {
                    why = if (waiting == "data") "no live 1m candle or order book for ${m.symbol}" else "price stayed at the candle's edge for ${SMART_TIMEOUT_MS / 1000}s"
                    break
                }
                val book = repo.market.books.value[m.feedKey]
                val bound = SmartPlan.bound(repo.market.candles.value[candleKey(m.provider, m.coin, "1m")].orEmpty(), rq.buy, ServerClock.now())
                val touch = if (rq.buy) book?.asks?.firstOrNull()?.px else book?.bids?.firstOrNull()?.px
                // A quiet market's book can stand unchanged for a while; it is current as long as the socket that sent it is live.
                if (book == null || bound == null || touch == null || !repo.market.live.value || (book.time > 0 && ServerClock.now() - book.time > 30_000)) { waiting = "data"; delay(100); continue }
                if (remaining < SmartPlan.minSize(m, touch)) break // done, or dust below the minimum order
                // One piece per book update (or a second apart on a book that stands still), never faster than MFP's order cooldown.
                if ((book.time == lastBookTime && now - lastSendAt < 1_000) || now - lastSendAt < cooldown) { delay(50); continue }
                val piece = maxOf(roundSize(rq.size / pieces, m), SmartPlan.minSize(m, touch))
                val s = SmartPlan.slice(remaining, piece, SmartPlan.depthInside(book, rq.buy, bound), m, touch)
                if (s <= 0) {
                    waiting = "price"
                    if (now - lastNoteAt > 5_000) {
                        lastNoteAt = now
                        repo.smartEvent(label, null, "Smart ${pct(filled, rq.size)}", "Waiting: the ${if (rq.buy) "ask" else "bid"} ${com.alex.mfppro.ui.fmtPrice(touch)} is at the candle's ${if (rq.buy) "high" else "low"} ${com.alex.mfppro.ui.fmtPrice(bound)}")
                    }
                    delay(100); continue
                }
                val cid = "$PREFIX$runId-${orders + 1}"
                lastBookTime = book.time; lastSendAt = now
                val heldBefore = held()
                val r = repo.trade.placeOrder(key, buildJsonObject {
                    put("client_order_id", cid)
                    put("account_id", rq.accountId); put("market_id", m.marketId)
                    put("side", word); put("size", s)
                    put("leverage", rq.leverage); put("margin_mode", rq.marginMode)
                    if (rq.reduceOnly) put("reduce_only", true)
                    put("type", "limit"); put("limit_price", bound)
                    put("time_in_force", "ioc")
                    put("marketable_limit_acknowledged", true)
                })
                orders++
                var got: Pair<Double, Double>? = null
                when (r) {
                    is TradeResult.Rejected -> {
                        // No answer: the piece may or may not be in. Never send more on a guess.
                        if (r.code == "network") { why = "no answer from MFP for piece $orders: check the position before sending more"; break }
                        // Request budget, trades-per-minute/hour rules, the hourly opening limit: more pieces only dig deeper.
                        if (r.code.startsWith("rate_limit")) { why = r.message + " [${r.code}]"; break }
                        if ("cooldown" in r.code) { delay(1_000); continue }
                        if (++strikes >= 3) { why = r.message + " [${r.code}]"; break }
                        delay(300); continue
                    }
                    is TradeResult.Ok -> {
                        var o = r.order
                        var done = SmartPlan.executed(o, s)
                        if (done == null) {
                            // Still executing: the account stream brings the outcome (a fill for this piece, the order
                            // leaving the book, the position growing). MFP is asked at most twice, at 1.5 s and 4 s,
                            // in case the stream is behind: polling every piece would eat the key's read budget.
                            val sentAt = System.currentTimeMillis()
                            val id = o?.id
                            var seenOnBook = false
                            var goneAt = -1L
                            var asked = 0
                            while (done == null && System.currentTimeMillis() - sentAt < 5_000) {
                                delay(100)
                                val t = System.currentTimeMillis() - sentAt
                                val got = fills[cid]?.second ?: 0.0
                                val h = held()
                                val grew = if (h != null && heldBefore != null) (h - heldBefore) * (if (rq.buy) 1 else -1) else 0.0
                                val live = if (id != null) repo.account.accounts.value[rq.accountId]?.orders?.get(id) else null
                                if (live != null) {
                                    seenOnBook = true
                                    val ex = SmartPlan.executed(live, s)
                                    if (ex != null) { o = live; done = ex; break }
                                }
                                if (got >= s - 1e-9 || grew >= s - 1e-9) { done = s; break }
                                if (seenOnBook && live == null) {
                                    // Off the book: give its fill a moment to arrive, then take what has been seen.
                                    if (goneAt < 0) goneAt = t
                                    else if (t - goneAt >= 500) { done = maxOf(got, grew).coerceIn(0.0, s); break }
                                    continue
                                }
                                if (id != null && asked < 2 && t >= (if (asked == 0) 1_500L else 4_000L)) {
                                    asked++
                                    val cur = runCatching { repo.trade.order(key, id) }.getOrNull()
                                    if (cur != null) { o = cur; done = SmartPlan.executed(cur, s) }
                                }
                            }
                            if (done == null && id == null && fills[cid] != null) done = fills[cid]?.second
                        }
                        val seen = fills[cid]
                        if (done == null) {
                            // An IOC order should never rest; if it somehow does, take it off the book.
                            o?.id?.let { id -> if (repo.account.accounts.value[rq.accountId]?.orders?.containsKey(id) == true) repo.trade.cancelOrder(key, id, rq.accountId) }
                            if (seen != null) { filled += seen.second; cost += seen.first * seen.second }
                            why = "piece $orders was not confirmed in 5s: check the position before sending more"; break
                        }
                        val sz = maxOf(done, seen?.second ?: 0.0).coerceAtMost(s)
                        if (sz > 0) got = (o?.fillPrice ?: seen?.first ?: bound) to sz
                        else {
                            // Price moved off before it executed: nothing filled, try the next book.
                            if (++strikes >= 6) { why = "MFP kept turning the pieces down (${o?.rejectReason ?: o?.cancelReason ?: o?.status})"; break }
                            delay(200); continue
                        }
                    }
                }
                val (px, sz) = got ?: continue
                strikes = 0
                filled += sz; cost += px * sz
                worst = if (worst == null) px else if (rq.buy) maxOf(worst, px) else minOf(worst, px)
                if (rq.size - filled >= SmartPlan.minSize(m, touch))
                    repo.smartEvent(label, null, "Smart ${pct(filled, rq.size)}", "${fmtSz(filled)} of ${fmtSz(rq.size)} ${m.symbol} at avg ${com.alex.mfppro.ui.fmtPrice(cost / filled)} · $orders orders")
            }
        } finally {
            subs.forEach { repo.market.release(it) }
            for (i in 1..orders) fills.remove("$PREFIX$runId-$i")
        }
        val avg = if (filled > 0) com.alex.mfppro.ui.fmtPrice(cost / filled) else ""
        val summary = "${fmtSz(filled)} ${m.symbol} at avg $avg, worst ${worst?.let { com.alex.mfppro.ui.fmtPrice(it) } ?: ""} · $orders orders"
        when {
            why == null && filled > 0 -> repo.smartEvent(label, true, "Filled", summary, rq.accountId)
            filled > 0 -> repo.smartEvent(label, false, "Partly filled", "$summary. ${fmtSz(rq.size - filled)} not sent: $why", rq.accountId)
            else -> repo.smartEvent(label, false, if (why == "stopped") "Stopped" else "Not filled", why ?: "Size below the market minimum", rq.accountId)
        }
        // Exits go on once, for what actually filled.
        if (filled > 0 && !rq.reduceOnly && (rq.tp != null || rq.sl != null)) {
            delay(800)
            val p = repo.account.accounts.value[rq.accountId]?.positions?.values?.firstOrNull { it.inMarket(m) && it.isLong == rq.buy }
            if (p != null) repo.setTpSl(p, rq.tp ?: repo.exitsOf(p).firstOrNull { it.exitGroup == "tp" }?.exitPrice, rq.sl ?: repo.exitsOf(p).firstOrNull { it.exitGroup == "sl" }?.exitPrice)
            else repo.smartEvent("TP/SL ${m.symbol}", false, "Not set", "The position was not found after the fill: set TP/SL by hand")
        }
    }

    private fun pct(a: Double, b: Double) = "${if (b > 0) Math.round(a / b * 100) else 0}%"
    private fun fmtSz(v: Double) = BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString().let { if (it == "0E-6") "0" else it }

    companion object { const val PREFIX = "mfppro-smart-" }
}

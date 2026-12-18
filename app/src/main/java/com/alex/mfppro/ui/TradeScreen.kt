package com.alex.mfppro.ui

import androidx.compose.foundation.background
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import com.alex.mfppro.data.AssetClasses
import com.alex.mfppro.data.Candle
import com.alex.mfppro.data.Killzones
import com.alex.mfppro.data.Opens
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.automirrored.filled.TrendingDown
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.Adjust
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CandlestickChart
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.CenterFocusWeak
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.HorizontalRule
import androidx.compose.material.icons.filled.Reorder
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alex.mfppro.data.Book
import com.alex.mfppro.data.Market
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.Sub
import com.alex.mfppro.data.Trade
import com.alex.mfppro.data.candleKey
import com.alex.mfppro.data.breachPrice
import com.alex.mfppro.data.riskOf
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.TextButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val INTERVALS = listOf("1m", "5m", "15m", "1h", "4h", "1d", "1w", "1M")

/** One colour per unit, so minutes, hours, days and weeks (and 1m against 1M) tell apart at a glance. */
private fun intervalColor(iv: String) = when (iv.last()) {
    'm' -> Color(0xFF38BDF8)
    'h' -> Color(0xFFF59E0B)
    'd' -> Color(0xFFA78BFA)
    else -> Color(0xFFF472B6)
}

/**
 * Chart intervals as roomy chips, the picked one filled in its unit's colour. When they don't all
 * fit, the row scrolls and a fading arrow on the hidden side says so (tap it to jump there).
 */
@Composable
private fun IntervalRow(interval: String, fontSize: androidx.compose.ui.unit.TextUnit, modifier: Modifier, onPick: (String) -> Unit) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    Box(modifier, contentAlignment = Alignment.CenterEnd) {
        Row(Modifier.horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            INTERVALS.forEach { iv ->
                val on = iv == interval
                val col = intervalColor(iv)
                Text(
                    iv, style = num.copy(fontSize = fontSize, color = if (on) col else col.copy(alpha = 0.7f), fontWeight = if (on) FontWeight.Bold else FontWeight.Medium),
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(if (on) col.copy(alpha = 0.18f) else Color.Transparent)
                        .clickable { onPick(iv) }.padding(horizontal = 7.dp, vertical = 5.dp),
                )
            }
        }
        @Composable
        fun Hint(left: Boolean) = Box(
            Modifier.align(if (left) Alignment.CenterStart else Alignment.CenterEnd).width(34.dp).height(30.dp)
                // Solid under the arrow, so the interval behind it never shows through.
                .background(if (left) androidx.compose.ui.graphics.Brush.horizontalGradient(0f to C.bg, 0.4f to C.bg, 1f to C.bg.copy(alpha = 0f))
                    else androidx.compose.ui.graphics.Brush.horizontalGradient(0f to C.bg.copy(alpha = 0f), 0.6f to C.bg, 1f to C.bg))
                .clickable { scope.launch { scroll.animateScrollTo(if (left) 0 else scroll.maxValue) } },
            contentAlignment = if (left) Alignment.CenterStart else Alignment.CenterEnd,
        ) {
            Icon(if (left) Icons.Filled.ChevronLeft else Icons.Filled.ChevronRight, if (left) "More intervals left" else "More intervals right",
                tint = C.text, modifier = Modifier.size(18.dp))
        }
        if (scroll.canScrollBackward) Hint(true)
        if (scroll.canScrollForward) Hint(false)
    }
}

/** One length for every motion of a Chart/Trade flip or the bar dropping away, so they move as one. */
const val FOCUS_MS = 320

@Composable
/**
 * [compact] = position-management layout: chart at about a third of the screen
 * with quick trade and positions under it. Otherwise the chart gets most of it.
 */
fun TradeScreen(repo: Repo, marketId: String?, compact: Boolean, onPickMarket: (String) -> Unit, focus: Boolean = false, onOpenMarkets: (() -> Unit)? = null, mini: Boolean = false) {
    val markets by repo.markets.collectAsStateWithLifecycle()
    val venues by repo.venues.collectAsStateWithLifecycle()
    // Alternate venues aren't in the main list; look there too.
    val market = (markets.firstOrNull { it.marketId == marketId } ?: venues.firstOrNull { it.marketId == marketId })
        ?: markets.firstOrNull { it.symbol == "BTC" } ?: markets.firstOrNull()
    if (market == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Loading markets…", color = C.muted) }
        return
    }
    var interval by rememberSaveable { mutableStateOf(repo.prefs.lastInterval) }
    var picker by remember { mutableStateOf(false) }

    // Subscriptions live exactly as long as this market/interval is on screen.
    DisposableEffect(market.marketId, interval) {
        val subs = listOf("ticks", "marketStats", "books", "trades").map { Sub(it, market.provider, market.coin) } +
            Sub("candles", market.provider, market.coin, interval)
        subs.forEach { repo.market.acquire(it) }
        onDispose { subs.forEach { repo.market.release(it) } }
    }
    // Daily candles for the UTC daily/weekly/monthly opens.
    var days by remember(market.marketId) { mutableStateOf<List<Candle>>(emptyList()) }
    LaunchedEffect(market.marketId) {
        while (true) {
            val d = repo.market.candleHistory(market.provider, market.coin, "1d", 40)
            if (d.isNotEmpty()) days = d
            // Every 10 min, and right after 00:00 UTC so the day open switches to the new daily candle at once.
            delay(if (d.isEmpty()) 30_000 else minOf(600_000L, com.alex.mfppro.data.ServerClock.untilUtcMidnight() + 3_000))
        }
    }
    // Custom daily open time (Settings): a week of 1h candles, since UTC daily candles don't line up with it.
    val opensKey = Opens.key
    var hours by remember(market.marketId, opensKey) { mutableStateOf<List<Candle>?>(null) }
    LaunchedEffect(market.marketId, opensKey) {
        if (!Opens.custom) return@LaunchedEffect
        while (true) {
            val h = repo.market.candleHistory(market.provider, market.coin, "1h", 200)
            if (h.isNotEmpty()) hours = h
            delay(if (h.isEmpty()) 30_000 else 300_000)
        }
    }

    val key = market.feedKey
    // Only this market's stats, book, candles and OI recompose the screen. Marks stay live (every
    // flush) because positions and risk across accounts need them. Collecting the whole maps rebuilt
    // the entire screen on every book, candle and stats update from any market.
    val s by repo.market.stats.collectKey(key, 1000)
    val marks by repo.market.marks.collectAsStateWithLifecycle()
    val venue by repo.market.venueMarks.collectThrottled(500)
    val chartCandles by repo.market.candles.collectKey(candleKey(market.provider, market.coin, interval), 250)
    val oiHere by repo.market.oi.collectKey(key, 1000)
    val accounts by repo.account.accounts.collectAsStateWithLifecycle()
    val connected by repo.market.live.collectAsStateWithLifecycle()
    val classes by repo.classes.collectAsStateWithLifecycle()
    val mark = marks[key] ?: s?.markPx
    // The book updates every 150 ms and leads the candle feed; use its mid as the live price.
    val book by repo.market.books.collectKey(key, 200)
    val bestBid = book?.bids?.firstOrNull()?.px
    val bestAsk = book?.asks?.firstOrNull()?.px
    val live = if (bestBid != null && bestAsk != null) (bestBid + bestAsk) / 2 else mark

    val extras by repo.extras.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { repo.loadOverviewExtras() }
    val oiChg = extras[market.marketId]?.oi24h
    val dOpen = Opens.dayOpen(days, hours)
    val wOpen = Opens.openAt(days, hours, Opens.weekStart())
    val mOpen = Opens.openAt(days, hours, Opens.monthStart())
    // "Today" is measured from the daily open set in Settings (00:00 UTC by default).
    val today = if (live != null && dOpen != null && dOpen > 0) (live / dOpen - 1) * 100 else s?.change24hPct

    // Only the trading account unless "All accounts" is on.
    val showAll = TradeScope.all
    var acctPick by remember { mutableStateOf(false) }
    val tradeAcc = rememberTradeAccount(repo)
    val scoped = if (showAll) activeAccounts(accounts) else listOfNotNull(tradeAcc)
    val multi = showAll && scoped.size > 1
    val myPositions = scoped.flatMap { a -> a.positions.values.filter { it.inMarket(market) } }

    // Section under the chart; -1 = none open. An open one is a sheet over the lower part of the chart,
    // so the chart itself never changes size or leaves the screen.
    var tab by rememberSaveable { mutableStateOf(-1) }
    // The sheet pulled up to most of the chart, and which order-flow view it shows.
    var sheetTall by rememberSaveable { mutableStateOf(false) }
    var flowView by rememberSaveable { mutableStateOf(0) }
    // Back closes the open sheet before it leaves the screen.
    androidx.activity.compose.BackHandler(enabled = tab >= 0 && !compact && !mini) { tab = -1 }
    var exitAsk by remember { mutableStateOf<ExitAsk?>(null) }
    var confirmAsk by remember { mutableStateOf<ChartAsk?>(null) }
    val tradeScope = rememberCoroutineScope()
    // Chart-box actions confirm when the settings ask for it, otherwise go straight away.
    // One at a time: a double tap on the box must not flip or close twice.
    var chartBusy by remember { mutableStateOf(false) }
    fun runChart(a: ChartAsk) {
        if (chartBusy) return
        chartBusy = true
        tradeScope.launch { try { a.run() } finally { chartBusy = false } }
    }
    fun chartAct(a: ChartAsk, kind: com.alex.mfppro.data.Confirm = com.alex.mfppro.data.Confirm.Order) {
        if (repo.prefs.needsConfirm(kind)) confirmAsk = a else runChart(a)
    }
    // How a chart exit executes: what the order being moved (or the position's exit on that side) already uses, else the last choice.
    fun exitExecOf(e: ExitAsk) = e.order?.takeIf { it.exitGroup != null }?.exitExecution
        ?: repo.exitsOf(e.p).firstOrNull { it.exitGroup == (if (e.tp) "tp" else "sl") }?.exitExecution
        ?: if (e.tp) repo.prefs.tpExecution else repo.prefs.slExecution
    fun applyExit(e: ExitAsk, exec: String) {
        val p = e.p; val moving = e.order
        when {
            moving != null && moving.exitGroup != null -> tradeScope.launch { repo.moveExit(p, moving, e.price) }
            moving != null -> tradeScope.launch { repo.moveLimit(p, moving, e.price) }
            else -> {
                if (e.tp) repo.prefs.tpExecution = exec else repo.prefs.slExecution = exec
                tradeScope.launch { repo.setTpSl(p, if (e.tp) e.price else e.tp0, if (e.tp) e.sl0 else e.price, tpExec = exec.takeIf { e.tp }, slExec = exec.takeIf { !e.tp }) }
            }
        }
    }
    // A TP or SL dropped from the chart: snapped to the tick, and only on its own side of the price,
    // since a stop through the price would close the position at once.
    // [order]: the existing TP/SL or reduce-only limit being moved; only that order changes.
    fun askExit(p: com.alex.mfppro.data.Position, tp: Boolean, raw: Double, tp0: Double?, sl0: Double?, order: com.alex.mfppro.data.Order? = null) {
        val px = repo.market(p.marketId)?.let { snapTick(raw, it) } ?: raw
        val now = mark ?: p.entryPrice
        val wrong = if (tp == p.isLong) px <= now else px >= now
        if (wrong) repo.postMessage(if (tp) "Take profit must be ${if (p.isLong) "above" else "below"} the price" else "Stop loss must be ${if (p.isLong) "below" else "above"} the price")
        else ExitAsk(p, tp, px, tp0, sl0, order).let { e ->
            // Same rule as every other order action: asks when "Confirm orders" is on, otherwise goes straight away.
            if (repo.prefs.needsConfirm(com.alex.mfppro.data.Confirm.Order)) exitAsk = e else applyExit(e, exitExecOf(e))
        }
    }
    var showOpens by remember { mutableStateOf(repo.prefs.showOpens) }
    var showPivots by remember { mutableStateOf(repo.prefs.showPivots) }
    var showVp by remember { mutableStateOf(repo.prefs.showVp) }
    var showVol by remember { mutableStateOf(repo.prefs.showVol) }
    var showPoc by remember { mutableStateOf(repo.prefs.showPoc) }
    var showSess by remember { mutableStateOf(repo.prefs.showSessions) }
    var showKz by remember { mutableStateOf(repo.prefs.killzones) }
    var showLiq by remember { mutableStateOf(repo.prefs.showLiq) }
    // Bumped when the quick Liq menu changes a setting, so the overlay is worked out again at once.
    var liqRev by remember { mutableStateOf(0) }
    // Liquidation pivots (and optional pools heat) and naked POCs, worked out off the main thread as the bars change.
    var liqOv by remember(market.marketId, interval) { mutableStateOf<LiqOverlay?>(null) }
    var npocs by remember(market.marketId, interval) { mutableStateOf<List<Pair<Long, Double>>>(emptyList()) }
    LaunchedEffect(chartCandles, showLiq, showPoc, interval, liqRev) {
        val bars = chartCandles.orEmpty()
        val settings = repo.prefs.liqSettings()
        val bands = repo.prefs.liqBands
        val heat = repo.prefs.liqHeat
        val history = repo.prefs.liqHistory
        val events = repo.prefs.liqEvents
        val naked = repo.prefs.nakedPocs
        val (ov, np) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val ov = if (showLiq && bars.size > 20) {
                LiqOverlay(
                    if (heat) com.alex.mfppro.data.Liquidity.pools(bars, settings) else emptyList(),
                    com.alex.mfppro.data.Liquidity.pivots(bars, settings, keepRanges = history, keepEvents = history, events = events),
                    if (bands) com.alex.mfppro.data.Liquidity.bands(com.alex.mfppro.data.Liquidity.base(bars, settings), settings) else emptyList(),
                    com.alex.mfppro.data.Liquidity.compression(bars),
                )
            } else null
            ov to if (showPoc && naked && interval in listOf("1m", "5m", "15m", "1h")) com.alex.mfppro.data.VolumeProfile.nakedPocs(bars) else emptyList()
        }
        liqOv = ov; npocs = np
    }
    // Where the volume profile starts (Settings > Chart): null = the bars on screen.
    val vpSince = when (repo.prefs.vpRange) {
        "visible" -> null
        "session" -> Opens.dayStart()
        else -> if (interval in listOf("1m", "5m", "15m", "1h")) Opens.dayStart() else null
    }
    var landscape by rememberSaveable { mutableStateOf(false) }
    // Two separate overlays: market hours (with the weekend band) and killzones.
    // Settings > Chart tuning: which windows, strip or band, names, and the session highs and lows.
    val sessCfg = remember { repo.prefs.sessionSettings() }
    val sessLiqs = remember(chartCandles, sessCfg, interval) {
        if (sessCfg.liqs && interval in listOf("1m", "5m", "15m", "1h"))
            Killzones.sessionLiqs(chartCandles.orEmpty(), sessCfg.liqWindows, sessCfg.liqKeep).filter { sessCfg.liqTaken || !it.taken }
        else emptyList()
    }
    val sessOpts = if (showSess || showKz || sessLiqs.isNotEmpty()) SessionOpts(markets = showSess, killzones = showKz, cfg = sessCfg, liqs = sessLiqs) else null

    // Dragging the position line sets TP (profit side) or SL (loss side); TP/SL lines drag to move.
    fun exitPreview(p: com.alex.mfppro.data.Position, px: Double, kind: String?): Pair<String, Color> {
        val pnl = p.pnlAt(px)
        val k = kind ?: if (pnl >= 0) "TP" else "SL"
        val pct = (px / p.entryPrice - 1) * 100 * (if (p.isLong) 1 else -1)
        return String.format(Locale.US, "%s %+.2f%% / %s", k, pct, fmtUsd(pnl, true)) to (if (k == "TP") C.up else C.down)
    }
    // Hidden only while its chip is offered; turning the chip off in Settings shows the lines again.
    var showPosPick by remember { mutableStateOf(repo.prefs.showPosLines) }
    val showPos = showPosPick || !repo.prefs.chipPos
    val draft = remember(market.marketId) { LimitDraft().apply { decimals = repo.prefs.priceDecimals(market.marketId) } }
    // Chart layers switched off in the Layers menu.
    var hidden by remember { mutableStateOf(repo.prefs.chartHidden) }
    fun shows(layer: String) = layer !in hidden
    // Your fills in this market, as candle markers. Loaded per account, not per market, so switching markets
    // costs no reads (fills count against the key's hourly read budget); new fills come in on the account stream.
    var accFills by remember(tradeAcc?.account?.id) { mutableStateOf<List<com.alex.mfppro.data.Fill>>(emptyList()) }
    val tick by repo.refreshTick.collectAsStateWithLifecycle()
    LaunchedEffect(tradeAcc?.account?.id, shows("fills"), tick) {
        val id = tradeAcc?.account?.id ?: return@LaunchedEffect
        if (!shows("fills")) { accFills = emptyList(); return@LaunchedEffect }
        suspend fun load() = runCatching { repo.fills(id, maxPages = 3) }.getOrNull()?.let { accFills = it }
        load()
        // New fills are added as they are; a fill that doesn't read as one reloads the list, at most once per 30 s.
        var loadedAt = System.currentTimeMillis()
        repo.account.fills.collect { j ->
            val f = repo.fillOf(j)
            if (f != null) {
                if (f.accountId == id && accFills.none { it.id == f.id }) accFills = listOf(f) + accFills
            } else if (System.currentTimeMillis() - loadedAt > 30_000) {
                loadedAt = System.currentTimeMillis(); delay(1500); load()
            }
        }
    }
    val fillMarks = remember(accFills, market.marketId) {
        accFills.filter { it.marketId == market.marketId || it.symbol.equals(market.symbol, true) }
            .map { FillMark(it.settledAt ?: it.requestedAt, it.side == "buy", it.fillPrice) }
    }
    fun pctAway(px: Double) = mark?.let { fmtPct((px / it - 1) * 100) } ?: ""
    // Resting entry orders in this market (not TP/SL, which ride on the position), plus the draft limit.
    // A position's resting TP draws as its TP line, not as an order line too.
    val exitIds = myPositions.flatMap { repo.exitsOf(it) }.mapTo(HashSet()) { it.id }
    val orderLines = scoped.flatMap { a -> a.orders.values }.filter { o -> shows("orders") && o.exitGroup == null && o.id !in exitIds && (o.marketId == market.marketId || o.symbol.equals(market.symbol, true)) }
        .mapNotNull { o ->
            val px = o.limitPrice ?: o.triggerPrice ?: return@mapNotNull null
            val buy = o.side == "buy"
            val kind = (if (o.type.startsWith("stop")) "Stop " else "Limit ") + (if (buy) "buy" else "sell") + (if (o.reduceOnly) " · reduce" else "")
            // A reduce-only limit against an open position is a limit take-profit: drag it to move it. It may
            // only go on the far side of the price (above it for a long): on the near side it would fill at once.
            val pos = myPositions.firstOrNull { p -> p.accountId == o.accountId && o.reduceOnly && o.triggerPrice == null && (o.side == "sell") == p.isLong }
            PriceLine(px, if (buy) C.up else C.down, kind, parts = listOf(kind, fmtUsd(o.size * px), pctAway(px)),
                drag = pos?.let { p -> LineDrag({ x -> exitPreview(p, x, "TP") }) { x -> askExit(p, true, x, null, null, o) } },
                onRemove = { chartAct(ChartAsk("Cancel order", "$kind ${fmtPrice(px, market)}", C.down,
                    listOf(ConfirmRow("Value", fmtUsd(o.size * px))), "Cancel order") { repo.cancelOrder(o) }.apply { dismiss = "Keep" }) })
        } + listOfNotNull(draft.price?.takeIf { compact && draft.on }?.let { px ->
            val col = if (draft.buy) C.up else C.down
            PriceLine(px, col, "Limit", parts = listOf(if (draft.buy) "Limit buy · draft" else "Limit sell · draft", pctAway(px)),
                drag = LineDrag({ p -> "Limit ${fmtPrice(draft.snap(p, market))} · ${pctAway(p)}" to col }) { p -> draft.price = draft.snap(p, market) },
                // Drops the draft and puts the quick panel back on market orders.
                onRemove = { draft.on = false; draft.price = null })
        })
    // Daily pivots on intraday candles; weekly once a candle is 4h or longer, where daily levels crowd together.
    val weeklyPivots = interval in listOf("4h", "1d", "1w", "1M")
    // Opens and previous day, as picked in Settings > Chart. Lines further than the fade distance from the price are faint.
    val openLines = run {
        val pf = repo.prefs
        val intraday = interval in listOf("1m", "5m", "15m", "1h")
        // NY midnight needs intraday bars; previous day high/low comes from the UTC dailies.
        val nyMid = remember(chartCandles, pf.opensNyMid, intraday) {
            if (pf.opensNyMid && intraday) Killzones.levels(chartCandles.orEmpty())
                .lastOrNull { it.current && it.kind == Killzones.Kind.NY_MIDNIGHT }?.price else null
        }
        val prev = remember(days, pf.prevDay) { if (pf.prevDay) Killzones.levels(days).filter { it.current } else emptyList() }
        val fade = pf.fadePct
        val ref = live ?: mark
        fun line(px: Double?, col: Color, label: String) = px?.let {
            val far = fade < 100f && ref != null && kotlin.math.abs(it / ref - 1) * 100 > fade
            PriceLine(it, if (far) col.copy(alpha = col.alpha * 0.45f) else col, label, ref = true)
        }
        fun kind(k: Killzones.Kind, px: Double?) = line(px, Color(k.rgb), k.short)
        listOfNotNull(
            line(mOpen.takeIf { pf.opensMonth }, OPEN_M, "M open"),
            line(wOpen.takeIf { pf.opensWeek }, OPEN_W, "W open"),
            line(dOpen.takeIf { pf.opensDay }, OPEN_D, "D open"),
            kind(Killzones.Kind.NY_MIDNIGHT, nyMid),
            kind(Killzones.Kind.PDH, prev.lastOrNull { it.kind == Killzones.Kind.PDH }?.price),
            kind(Killzones.Kind.PDL, prev.lastOrNull { it.kind == Killzones.Kind.PDL }?.price),
        )
    }
    val pivotLines = if (showPivots) Opens.pivots(days, weeklyPivots, hours)?.let { pv ->
        val tag = if (weeklyPivots) "W" else "D"
        listOf(
            PriceLine(pv.r3, PIVOT_R, "$tag R3", ref = true), PriceLine(pv.r2, PIVOT_R, "$tag R2", ref = true), PriceLine(pv.r1, PIVOT_R, "$tag R1", ref = true),
            PriceLine(pv.p, PIVOT_P, "$tag P", ref = true),
            PriceLine(pv.s1, PIVOT_S, "$tag S1", ref = true), PriceLine(pv.s2, PIVOT_S, "$tag S2", ref = true), PriceLine(pv.s3, PIVOT_S, "$tag S3", ref = true),
        )
    }.orEmpty() else emptyList()
    val chartLines = orderLines + (if (showPos) myPositions else emptyList()).flatMap { p ->
        val acc = accounts[p.accountId] ?: return@flatMap emptyList()
        val r = riskOf(acc, marks)
        val tag = if (multi) accountName(acc).take(14) else ""
        val pnl = net(mark?.let(p::pnlAt))
        val exits = repo.exitsOf(p)
        val tp = exits.firstOrNull { it.exitGroup == "tp" }?.exitPrice
        val sl = exits.firstOrNull { it.exitGroup == "sl" }?.exitPrice
        fun away(px: Double) = mark?.let { fmtPct((px / it - 1) * 100) } ?: ""
        // Every TP and SL gets its own line (partial TPs included); dragging one moves only that order.
        val exitLines = if (!shows("exits")) emptyList() else exits.mapNotNull { o ->
            val px = o.exitPrice ?: return@mapNotNull null
            val isTp = o.exitGroup == "tp"
            val part = if (p.size > 0 && o.size < p.size * 0.999) " " + kotlin.math.round(o.size / p.size * 100).toInt() + "%" else ""
            val name = (if (isTp) "TP" else "SL") + part + if (o.exitExecution == "limit") " L" else ""
            val share = if (p.size > 0) (o.size / p.size).coerceAtMost(1.0) else 1.0
            PriceLine(px, if (isTp) C.up else C.down, name,
                parts = listOfNotNull(name, away(px), fmtUsd(net(p.pnlAt(px) * share), true), tag.ifBlank { null }),
                drag = LineDrag({ x -> exitPreview(p, x, if (isTp) "TP" else "SL") }) { x -> askExit(p, isTp, x, tp, sl, o) },
                onRemove = {
                    // The only exit of its kind goes through setTpSl; a partial TP is cancelled on its own.
                    val alone = exits.count { it.exitGroup == o.exitGroup } <= 1
                    val run: suspend () -> Unit = {
                        if (!alone) repo.cancelOrder(o)
                        else if (isTp) repo.setTpSl(p, null, sl, "Remove TP ${p.symbol}")
                        else repo.setTpSl(p, tp, null, "Remove SL ${p.symbol}")
                    }
                    val head = "${ticker(p.symbol, p.provider)} $name ${fmtPrice(px, market)}"
                    // Removing a stop always asks: the position may be left without protection.
                    if (isTp) {
                        chartAct(ChartAsk("Remove take profit", head, C.down,
                            listOf(ConfirmRow("Stop loss", sl?.let { s -> fmtPrice(s, market) } ?: "none")), "Remove", run))
                    } else {
                        confirmAsk = ChartAsk("Remove stop loss", head, C.down,
                            listOf(ConfirmRow("Position", if (alone) "stays open without a stop" else "keeps its other stops")), "Remove", run)
                    }
                })
        }
        listOfNotNull(
            // With the PnL box off, the entry stays as a plain line.
            if (!shows("pnl")) PriceLine(p.entryPrice, if ((pnl ?: 0.0) >= 0) C.up else C.down, "Entry", solid = true, parts = listOf("Entry"))
            else PriceLine(p.entryPrice, if ((pnl ?: 0.0) >= 0) C.up else C.down, "", solid = true,
                box = PosBox(
                    fmtUsd(pnl, true),
                    // With several accounts on the chart, the box names its account (and so do its confirms).
                    label = tag.ifBlank { null },
                    tp = LineDrag({ exitPreview(p, it, "TP") }) { px -> askExit(p, true, px, tp, sl) },
                    sl = LineDrag({ exitPreview(p, it, "SL") }) { px -> askExit(p, false, px, tp, sl) },
                    onReverse = {
                        if (repo.prefs.locked()) repo.postMessage(repo.prefs.lockMessage())
                        else chartAct(ChartAsk("Reverse", "Flip to ${if (p.isLong) "short" else "long"}", C.accent,
                            listOfNotNull(ConfirmRow("Market", ticker(p.symbol, p.provider)), ConfirmRow("Account", accountName(acc)).takeIf { multi }, ConfirmRow("Order value", fmtUsd(p.size * 2 * (mark ?: p.entryPrice)))), "Reverse") { repo.reverse(p) })
                    },
                    onClose = {
                        chartAct(ChartAsk("Market close", "Close " + ticker(p.symbol, p.provider), C.down,
                            listOfNotNull(ConfirmRow("Account", accountName(acc)).takeIf { multi }, ConfirmRow("Value", fmtUsd(p.size * (mark ?: p.entryPrice))), ConfirmRow("PnL", fmtUsd(net(mark?.let(p::pnlAt)), true), pnlColor(mark?.let(p::pnlAt)))), "Close") { repo.closePosition(p) }, com.alex.mfppro.data.Confirm.Full)
                    },
                )),
            // Where this position takes the account onto each floor, with % away from the last price.
            // DLL and MLL at one level (before the first payout) are one line, "LL": two would sit on top of
            // each other and fight for the label slot when the chart is zoomed or stretched.
            mark?.takeIf { shows("floors") && !mini && r.floorsSame }?.let { m -> r.room?.let { room -> breachPrice(p, m, room)?.let { PriceLine(it, C.down, "LL", parts = listOfNotNull("LL", away(it), "-" + fmtUsd(room), tag.ifBlank { null })) } } },
            mark?.takeIf { shows("floors") && !mini && !r.floorsSame }?.let { m -> r.dailyRoom?.let { room -> breachPrice(p, m, room)?.let { PriceLine(it, C.accent, "DLL", parts = listOfNotNull("DLL", away(it), "-" + fmtUsd(room), tag.ifBlank { null })) } } },
            mark?.takeIf { shows("floors") && !mini && !r.floorsSame }?.let { m -> r.ddRoom?.let { room -> breachPrice(p, m, room)?.let { PriceLine(it, C.down, "MLL", parts = listOfNotNull("MLL", away(it), "-" + fmtUsd(room), tag.ifBlank { null })) } } },
            // Where this position alone would bring equity to the pass target.
            mark?.takeIf { shows("target") && !mini }?.let { m -> r.toTarget?.takeIf { it > 0 && p.size > 0 }?.let { need ->
                val px = if (p.isLong) m + need / p.size else m - need / p.size
                px.takeIf { it > 0 }?.let { PriceLine(it, PASS, "Pass target", parts = listOfNotNull("Pass target", away(it), "+" + fmtUsd(need), tag.ifBlank { null })) }
            } },
        ) + exitLines
    } + (if (showOpens && !mini) openLines else emptyList()) + (if (mini) emptyList() else pivotLines)

    Column(Modifier.fillMaxSize().background(C.bg)) {
    // Chart view never scrolls: sections open as a sheet over the chart.
    // Trade view is one long page: chart, quick panel and positions scroll together.
    val scrolls = !mini && compact
    val pageScroll = rememberScrollState()
    // Switching Chart/Trade starts at the top, positions below the fold.
    LaunchedEffect(compact) { pageScroll.scrollTo(0) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    // Opening a section never scrolls: the chart stays where it is and the list opens under it.
    Column(Modifier.weight(1f).then(if (scrolls) Modifier.verticalScroll(pageScroll) else Modifier)) {
        // Header: market + live price on one line, stats strip below.
        Row(Modifier.fillMaxWidth().padding(10.dp, 4.dp, 12.dp, 0.dp), verticalAlignment = Alignment.CenterVertically) {
            // Back to the market list: the ‹ marks the whole symbol as a button.
            Row(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable { onOpenMarkets?.invoke() ?: run { picker = true } }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Markets", tint = C.muted, modifier = Modifier.size(20.dp))
                MarketLogo(market, AssetClasses.classOf(market, classes), 22.dp)
                Spacer(Modifier.width(8.dp))
                Text(market.symbol, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = C.text)
                Spacer(Modifier.width(4.dp))
                val pols by repo.policies.collectAsStateWithLifecycle()
                Text("${com.alex.mfppro.data.maxLeverage(market, tradeAcc?.account, tradeAcc?.account?.id?.let { pols[it] })}x", color = C.muted, fontSize = 10.sp)
                if (!connected) Text("  ● tap ↻", color = C.accent, fontSize = 10.sp,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { repo.refreshAll() }.padding(horizontal = 2.dp))
            }
            if (!mini) FavStar(repo, market.marketId, 17.dp)
            VenueSwap(market, venues.ifEmpty { markets }, onPickMarket)
            Text(fmtPrice(live), style = num.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold, color = pnlColor(today)))
            Text(" " + fmtPct(today), style = num.copy(fontSize = 11.sp, color = pnlColor(today)))
        }
        if (!mini && !focus) FavStrip(repo, market.marketId, onPickMarket)
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
        // Chart/Trade swaps the stats strip for the account panel at once: folding one away while the other
        // unfolds shoved the toolbar and chart up and down on every flip. Only focus mode folds it.
        if (!compact && !mini) androidx.compose.animation.AnimatedVisibility(!focus,
            enter = androidx.compose.animation.expandVertically(androidx.compose.animation.core.tween(FOCUS_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing)) +
                androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(FOCUS_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing)),
            exit = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(FOCUS_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing)) +
                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(FOCUS_MS / 2, easing = androidx.compose.animation.core.FastOutSlowInEasing))) { Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            // The account in play (or all of them): tap to switch, same sheet as on the Trade view.
            Row(Modifier.clip(RoundedCornerShape(6.dp)).background(C.panel).clickable { acctPick = true }.padding(start = 7.dp, end = 3.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (showAll) "All accounts" else tradeAcc?.let(::accountName) ?: "Account", color = if (showAll) C.accent else C.text,
                    fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Icon(Icons.Filled.ArrowDropDown, "Switch account", tint = C.muted, modifier = Modifier.size(16.dp))
            }
            // The OI figures open the open-interest sheet (tap again to close it).
            HeadStat("OI", "$" + fmtCompact(s?.openInterestUsd)) { tab = if (tab == TAB_OI) -1 else TAB_OI }
            HeadStat("OI 24h", fmtPct(oiChg), pnlColor(oiChg)) { tab = if (tab == TAB_OI) -1 else TAB_OI }
            HeadStat("Funding", fmtFunding(s?.fundingRate) +
                (s?.nextFundingTime?.let { " · " + fmtCountdown(it - now) } ?: ""), pnlColor(s?.fundingRate))
            HeadStat("Vol 24h", "$" + fmtCompact(s?.dayNtlVlm))
            HeadStat("D open", fmtPrice(dOpen))
        } }
        if (acctPick) AccountPickerSheet(repo) { acctPick = false }

        // The account lives on the Trade view; Chart keeps just the asset and its stats on top.
        if (compact && !mini) RiskPanel(repo, Modifier.padding(top = 2.dp), showExposure = true)

        var barOpen by remember { mutableStateOf(repo.prefs.indBarOpen) }
        var crossKey by remember { mutableStateOf(0) }
        // Toolbar: indicator switch and intervals. The bottom bar's Trade button switches the layout.
        if (mini) IntervalRow(interval, 11.sp, Modifier.fillMaxWidth().padding(horizontal = 6.dp)) { interval = it; repo.prefs.lastInterval = it }
        else Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 1.dp), verticalAlignment = Alignment.CenterVertically) {
            // Tapping Chart folds the indicator row up or down. Depth, OI and order flow are tabs under the chart.
            ViewChip("Chart", Icons.Filled.CandlestickChart, true, trailing = if (barOpen) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown) {
                barOpen = !barOpen; repo.prefs.indBarOpen = barOpen
            }
            IntervalRow(interval, 12.sp, Modifier.weight(1f).padding(start = 4.dp)) { interval = it; repo.prefs.lastInterval = it }
        }
        // Indicator toggles sit above the chart so the plot stays clean. The tools button folds the bar away;
        // which toggles appear is set in Settings.
        androidx.compose.animation.AnimatedVisibility(barOpen && !mini,
            enter = androidx.compose.animation.expandVertically() + androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.shrinkVertically() + androidx.compose.animation.fadeOut()) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            val chipScroll = rememberScrollState()
            Box(Modifier.weight(1f)) {
                // Scrolls sideways when the chips don't fit, instead of squeezing the last ones.
                Row(Modifier.horizontalScroll(chipScroll), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (repo.prefs.chipPos) OverlayChip("Position", showPos, Icons.Filled.Layers) { showPosPick = !showPos; repo.prefs.showPosLines = showPosPick }
                    if (repo.prefs.chipOpens) OverlayChip("D/W/M", showOpens, Icons.Filled.HorizontalRule) { showOpens = !showOpens; repo.prefs.showOpens = showOpens }
                    if (repo.prefs.chipPivots) OverlayChip("Pivots", showPivots, Icons.Filled.Reorder) { showPivots = !showPivots; repo.prefs.showPivots = showPivots }
                    if (repo.prefs.chipVol) OverlayChip("Vol", showVol, Icons.Filled.BarChart) { showVol = !showVol; repo.prefs.showVol = showVol }
                    if (repo.prefs.chipVp) OverlayChip("VP", showVp, Icons.AutoMirrored.Filled.Notes) { showVp = !showVp; repo.prefs.showVp = showVp }
                    if (repo.prefs.chipPoc) OverlayChip("POC", showPoc, Icons.Filled.Adjust) { showPoc = !showPoc; repo.prefs.showPoc = showPoc }
                    if (repo.prefs.chipKz) OverlayChip("KZ", showKz, Icons.Filled.Schedule) { showKz = !showKz; repo.prefs.killzones = showKz }
                    if (repo.prefs.chipSess) OverlayChip("Sess", showSess, Icons.Filled.Public) { showSess = !showSess; repo.prefs.showSessions = showSess }
                    if (repo.prefs.chipLiq) OverlayChip("Liq", showLiq, Icons.Filled.Adjust) { showLiq = !showLiq; repo.prefs.showLiq = showLiq }
                    if (repo.prefs.chipLiq && showLiq) LiqQuickMenu(repo) { liqRev++ }
                }
                // More chips to the right fade out rather than stopping half-drawn at the tool icons.
                if (chipScroll.canScrollForward) Box(Modifier.align(Alignment.CenterEnd).width(28.dp).height(26.dp).background(androidx.compose.ui.graphics.Brush.horizontalGradient(0f to C.bg.copy(alpha = 0f), 0.6f to C.bg, 1f to C.bg)))
            }
            Spacer(Modifier.width(2.dp))
            // Layers: what the chart draws for your trades.
            Box {
                var layersOpen by remember { mutableStateOf(false) }
                Icon(Icons.Filled.Layers, "Layers", tint = if (hidden.isEmpty()) C.text else C.accent,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { layersOpen = true }.padding(3.dp).size(20.dp))
                androidx.compose.material3.DropdownMenu(layersOpen, onDismissRequest = { layersOpen = false }, containerColor = C.panel) {
                    Text("On the chart", color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                    for ((key, label) in listOf("pnl" to "PnL box", "exits" to "TP / SL lines", "floors" to "DLL / MLL floors (LL when one)",
                        "target" to "Pass target", "orders" to "Open orders", "fills" to "Fill markers ▲▼")) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { AppCheck(label, key !in hidden) { on -> hidden = if (on) hidden - key else hidden + key; repo.prefs.chartHidden = hidden } },
                            onClick = { hidden = if (key in hidden) hidden - key else hidden + key; repo.prefs.chartHidden = hidden },
                        )
                    }
                }
            }
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Filled.CenterFocusWeak, "Crosshair", tint = C.text, modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { crossKey++ }.padding(3.dp).size(20.dp))
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Filled.Fullscreen, "Landscape", tint = C.text, modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { landscape = true }.padding(3.dp).size(20.dp))
        }
        }
        val screenH = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp
        val chartH = (screenH * if (compact) 0.47f else 0.54f).dp
        // On the Chart view the chart always stretches down to the section tabs.
        // The chart glides between its sizes (Chart, Trade, a section open) instead of jumping. While it
        // fills the screen its height is noted, so the glide back knows where to end before it lets go.
        // Noted apart for focus (no nav bar, taller) and the normal Chart view: one shared figure sent the
        // glide back from Trade to the focus height, past the room there is, so the tabs dropped off the
        // bottom and the chart snapped back when it let go.
        val wantFill = mini || (!compact && !scrolls)
        val fillDps = remember { androidx.compose.runtime.mutableStateMapOf<Boolean, androidx.compose.ui.unit.Dp>() }
        val fillDp = fillDps[focus]
        val goal = if (wantFill) fillDp ?: chartH else chartH
        // The chart is the one thing that moves on a Chart/Trade flip, so it gets a calm ease-out.
        val animH by androidx.compose.animation.core.animateDpAsState(goal,
            androidx.compose.animation.core.tween(FOCUS_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing), label = "chartH")
        val fillNow = wantFill && (fillDp == null || animH == goal)
        val sized = if (fillNow) Modifier.fillMaxWidth().weight(1f).onSizeChanged { fillDps[focus] = with(density) { it.height.toDp() } }
            else Modifier.fillMaxWidth().height(animH)
        // The sheet's lists, worked out here so the tabs under the chart can show their counts.
        val allPositions = scoped.flatMap { it.positions.values }.byFocus(market.marketId, marks)
        val allOrders = scoped.flatMap { a -> a.orders.values.map { a to it } }
        var ordersAll by remember { mutableStateOf(repo.prefs.ordersAllMarkets) }
        val shownOrders = allOrders.filter { (_, o) -> ordersAll || o.marketId == market.marketId || o.symbol.equals(market.symbol, true) }
            .sortedWith(compareByDescending<Pair<com.alex.mfppro.data.AccountState, com.alex.mfppro.data.Order>> { it.second.marketId == market.marketId }.thenBy { it.second.symbol })
        androidx.compose.foundation.layout.BoxWithConstraints(sized) {
            val boxH = maxHeight
            androidx.compose.runtime.key(market.marketId, interval) { CandleChart(
                chartCandles.orEmpty().withLive(live), chartLines,
                Modifier.fillMaxSize().padding(start = 2.dp, top = 2.dp),
                // The mini window keeps to candles and your own lines.
                showVp = showVp && !mini,
                showVol = showVol,
                showPoc = showPoc && !mini,
                vpSince = vpSince,
                sessions = sessOpts.takeIf { !mini },
                crossKey = crossKey,
                fills = fillMarks,
                compactAxis = mini,
                liq = liqOv.takeIf { !mini },
                npocs = npocs,
            ) }
            // The open section: slides up over the lower part of the chart and scrolls inside itself.
            // It keeps its last content while it slides away.
            var lastTab by remember { mutableStateOf(0) }
            if (tab >= 0) lastTab = tab
            val sheetFrac by androidx.compose.animation.core.animateFloatAsState(if (sheetTall) 0.86f else 0.52f, androidx.compose.animation.core.tween(220), label = "sheet")
            androidx.compose.animation.AnimatedVisibility(
                tab >= 0 && !compact && !mini, Modifier.align(Alignment.BottomCenter),
                enter = androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(220)) { it } + androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(120)),
                exit = androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(180)) { it } + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(180)),
            ) {
                // Half-height sheets shrink to what they hold (an empty list is one line, not half the chart);
                // pulled up tall, the sheet takes the full height.
                Column(Modifier.fillMaxWidth().then(if (sheetTall) Modifier.fillMaxHeight(sheetFrac) else Modifier.heightIn(max = boxH * sheetFrac)).clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)).background(C.bg)
                    .border(1.dp, C.line, RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                    // Swallows taps so they don't reach the chart underneath.
                    .pointerInput(Unit) { detectTapGestures { } }) {
                    SheetHandle(sheetTall, onTall = { sheetTall = it }, onClose = { tab = -1 })
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        when (lastTab) {
                            TAB_POS -> Column(Modifier.padding(top = 2.dp)) {
                                if (allPositions.isEmpty()) Text("No open positions", color = C.muted, fontSize = 13.sp, modifier = Modifier.padding(16.dp, 10.dp))
                                allPositions.forEach { p -> androidx.compose.runtime.key(p.id) {
                                    val pm = marks[p.feedKey]
                                    Column(Modifier.padding(horizontal = 8.dp, vertical = 3.dp).clip(RoundedCornerShape(12.dp)).background(C.panel)) {
                                        val br = accounts[p.accountId]?.let { a -> pm?.let { mk -> riskOf(a, marks).room?.let { breachPrice(p, mk, it) } } }
                                        PositionRow(p, pm, accounts[p.accountId]?.let(::accountName) ?: "", showAccount = multi, breach = br, venueMark = venue[p.feedKey], tp = repo.exitPrice(p, "tp"), sl = repo.exitPrice(p, "sl"), market = repo.market(p.marketId)) { repo.setTradeAccount(p.accountId); onPickMarket(p.marketId) }
                                        QuickClose(repo, p, pm)
                                    }
                                } }
                                Spacer(Modifier.height(8.dp))
                            }
                            TAB_ORDERS -> Column {
                                Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(if (showAll) "All active accounts" else tradeAcc?.let(::accountName) ?: "", color = C.muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                    // This market or every market.
                                    MiniSwitch(market.symbol, "All", !ordersAll) { ordersAll = !it; repo.prefs.ordersAllMarkets = ordersAll }
                                }
                                if (shownOrders.isEmpty()) Text(if (ordersAll) "No open orders" else "No open ${market.symbol} orders", color = C.muted, fontSize = 13.sp, modifier = Modifier.padding(16.dp, 10.dp))
                                shownOrders.forEach { (a, o) -> androidx.compose.runtime.key(o.id) { OrderRow(repo, o, if (multi) accountName(a) else "") } }
                                Spacer(Modifier.height(8.dp))
                            }
                            TAB_OI -> TradingData(repo, market, s?.openInterestUsd, mark, oiHere.orEmpty())
                            TAB_FLOW -> Column {
                                // Everything about the book and the tape in one place.
                                val views = listOf("Book", "Trades", "Depth") + if (repo.prefs.showFlowChart) listOf("Bubbles α") else emptyList()
                                val fv = flowView.coerceIn(0, views.size - 1)
                                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    views.forEachIndexed { i, name -> Seg(name, fv == i, C.accent) { flowView = i } }
                                }
                                when (fv) {
                                    1 -> TradesTape(repo, market)
                                    2 -> { DepthChart(book, Modifier.fillMaxWidth().height(220.dp).padding(horizontal = 8.dp, vertical = 4.dp)); TopOfBook(book) }
                                    // Order-flow bubbles: still an alpha, only when switched on under Settings > About.
                                    3 -> { FlowChart(repo, key, Modifier.fillMaxWidth().height(280.dp).padding(start = 2.dp, top = 2.dp)); TopOfBook(book) }
                                    else -> OrderBook(repo, key) { px, bid -> OrderPanel.open = market.marketId to TicketRequest(buy = bid, limitPrice = px) }
                                }
                            }
                            else -> FillsTab(repo, tradeAcc, market, onPickMarket)
                        }
                    }
                }
            }
        }
        // Position management: one-tap open, reduce and close, then every open
        // position on the trading account whatever market the chart shows.
        // Mini window: each open position on one line with its three closes.
        if (mini) {
            val open = tradeAcc?.positions?.values?.byFocus(market.marketId, marks).orEmpty()
            Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (p in open.take(3)) androidx.compose.runtime.key(p.id) { MiniPosition(repo, p, marks[p.feedKey]) { onPickMarket(p.marketId) } }
                if (open.size > 3) Text("+${open.size - 3} more", color = C.muted, fontSize = 10.sp, modifier = Modifier.padding(start = 8.dp))
            }
        } else if (compact) {
            QuickTrade(repo, market, draft)
            val open = tradeAcc?.positions?.values?.byFocus(market.marketId, marks).orEmpty()
            Column(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                if (open.isEmpty()) Text("No open positions", color = C.muted, fontSize = 13.sp, modifier = Modifier.padding(16.dp, 10.dp))
                for (p in open) androidx.compose.runtime.key(p.id) {
                    val pm = marks[p.feedKey]
                    val br = pm?.let { mk -> tradeAcc?.let { riskOf(it, marks).room }?.let { breachPrice(p, mk, it) } }
                    Column(Modifier.padding(horizontal = 8.dp, vertical = 3.dp).clip(RoundedCornerShape(12.dp)).background(C.panel)) {
                        PositionRow(p, pm, "", showAccount = false, breach = br, venueMark = venue[p.feedKey], tp = repo.exitPrice(p, "tp"), sl = repo.exitPrice(p, "sl"), market = repo.market(p.marketId)) { onPickMarket(p.marketId) }
                        QuickClose(repo, p, pm)
                    }
                }
            }
        }

        // One strip for everything about this market: tap a tab to open its sheet, tap it again to close.
        if (!compact && !mini) PillTabs(listOf("Positions" to allPositions.size, "Orders" to shownOrders.size, "OI" to 0, "Flow" to 0, "Fills" to 0), tab) { tab = if (tab == it) -1 else it }
    }
        // No sticky position bar: the positions list is right below the chart.
    }


    // Landscape chart is drawn by MainActivity over the whole app (bottom bar included).
    if (landscape) {
        val lc = chartCandles.orEmpty().withLive(live)
        val lines = chartLines
        val since = vpSince
        androidx.compose.runtime.SideEffect {
            Overlay.content = {
                LandscapeChart(market.symbol, interval, { interval = it; repo.prefs.lastInterval = it }, lc, lines, showVp, showPoc, since, sessOpts, liqOv, npocs) { landscape = false }
            }
        }
        DisposableEffect(Unit) { onDispose { Overlay.content = null } }
    }

    confirmAsk?.let { a ->
        ConfirmDialog(a.title, a.headline, a.color, a.rows, confirm = a.confirm, dismiss = a.dismiss, onDismiss = { confirmAsk = null }) {
            confirmAsk = null; runChart(a)
        }
    }

    exitAsk?.let { e ->
        val p = e.p
        val em = repo.market(p.marketId)
        // How this exit executes: what it already uses, else the last choice.
        val moving = e.order
        var exec by remember(e) { mutableStateOf(exitExecOf(e)) }
        val pnl = p.pnlAt(e.price)
        val pct = (e.price / p.entryPrice - 1) * 100 * (if (p.isLong) 1 else -1)
        ConfirmDialog(
            if (e.tp) "Set take profit" else "Set stop loss", (if (e.tp) "TP " else "SL ") + fmtPrice(e.price, em), if (e.tp) C.up else C.down,
            listOf(
                ConfirmRow("Position", "${if (p.isLong) "Long" else "Short"} ${fmtUsd(p.size * p.entryPrice)} ${p.symbol}"),
                ConfirmRow("Entry", fmtPrice(p.entryPrice, em)),
                ConfirmRow("Est. PnL", String.format(Locale.US, "%+.2f%%  %s", pct, fmtUsd(pnl, true)), pnlColor(pnl)),
            ),
            confirm = if (moving != null) "Move" else if (e.tp) "Set TP" else "Set SL", onDismiss = { exitAsk = null },
            // Moving an existing order keeps how it executes; the picker is for new exits.
            extra = { if (moving == null) ExitExecPicker(e.tp, exec, p.provider) { exec = it } },
        ) {
            exitAsk = null
            applyExit(e, exec)
        }
    }

    if (picker) MarketPicker(repo, markets, classes, onDismiss = { picker = false }) { picker = false; onPickMarket(it.marketId) }
}

// Sections under the chart, in tab order.
private const val TAB_POS = 0
private const val TAB_ORDERS = 1
private const val TAB_OI = 2
private const val TAB_FLOW = 3

/** The sheet's grip: tap to switch between half and tall, drag up for tall, drag down to shrink and then close. */
@Composable
private fun SheetHandle(tall: Boolean, onTall: (Boolean) -> Unit, onClose: () -> Unit) {
    val tallNow by androidx.compose.runtime.rememberUpdatedState(tall)
    Box(
        Modifier.fillMaxWidth().height(22.dp)
            .pointerInput(Unit) { detectTapGestures { onTall(!tallNow) } }
            .pointerInput(Unit) {
                var moved = 0f
                detectVerticalDragGestures(
                    onDragStart = { moved = 0f },
                    onDragEnd = {
                        val step = 24.dp.toPx()
                        if (moved < -step) onTall(true) else if (moved > step) { if (tallNow) onTall(false) else onClose() }
                    },
                ) { _, dy -> moved += dy }
            },
        contentAlignment = Alignment.Center,
    ) { Box(Modifier.width(36.dp).height(4.dp).clip(RoundedCornerShape(50)).background(C.line)) }
}

/** A chart-box action waiting for confirmation. */
private class ChartAsk(val title: String, val headline: String, val color: Color, val rows: List<ConfirmRow>, val confirm: String, val run: suspend () -> Unit) {
    /** The button that backs out; "Keep" when the action itself is a cancel. */
    var dismiss = "Cancel"
}

private class ExitAsk(val p: com.alex.mfppro.data.Position, val tp: Boolean, val price: Double, val tp0: Double?, val sl0: Double?, val order: com.alex.mfppro.data.Order? = null)

private val PASS get() = C.target
private val OPEN_D get() = C.openD
private val OPEN_W = Color(0xFF38BDF8)
private val OPEN_M = Color(0xFFF472B6)
// Pivots: resistance red-ish, support green-ish, P amber; muted so they sit behind your own lines.
private val PIVOT_R = Color(0xFFF87171)
private val PIVOT_S = Color(0xFF4ADE80)
private val PIVOT_P = Color(0xFFFBBF24)

@Composable
private fun HeadStat(label: String, value: String, color: Color = C.text, onClick: (() -> Unit)? = null) {
    Row(if (onClick != null) Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick).padding(vertical = 2.dp) else Modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = C.muted, fontSize = 10.sp)
        Spacer(Modifier.width(5.dp))
        Text(value, style = num.copy(fontSize = 11.sp, color = color), maxLines = 1)
    }
}

@Composable
private fun ViewChip(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, on: Boolean, trailing: androidx.compose.ui.graphics.vector.ImageVector? = null, onClick: () -> Unit) {
    Row(
        Modifier.padding(end = 2.dp).clip(RoundedCornerShape(7.dp)).background(if (on) C.panel2 else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Icon only until selected, so four views and the intervals fit on one line.
        Icon(icon, label, tint = if (on) C.accent else C.muted, modifier = Modifier.size(16.dp))
        if (on) {
            Spacer(Modifier.width(4.dp))
            Text(label, fontSize = 12.sp, color = C.text, fontWeight = FontWeight.SemiBold)
            trailing?.let {
                Spacer(Modifier.width(2.dp))
                Icon(Icons.Filled.Build, null, tint = C.muted, modifier = Modifier.size(11.dp))
                Icon(it, null, tint = C.muted, modifier = Modifier.size(14.dp))
            }
        }
    }
}

@Composable
private fun OverlayChip(label: String, on: Boolean, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(6.dp)).background(if (on) C.panel2.copy(alpha = 0.95f) else C.bg.copy(alpha = 0.7f))
            .border(1.dp, if (on) C.accent.copy(alpha = 0.6f) else C.line, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (on) C.accent else C.muted, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(3.dp))
        Text(label, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = if (on) C.text else C.muted)
    }
}

@Composable
private fun OrderBook(repo: Repo, key: String, onPrice: (Double, Boolean) -> Unit) {
    val books by repo.market.books.collectThrottled(200)
    val b: Book = books[key] ?: run { Text("Waiting for book…", color = C.muted, modifier = Modifier.padding(16.dp)); return }
    val depth = 12
    val asks = b.asks.take(depth)
    val bids = b.bids.take(depth)
    val maxSz = (asks + bids).maxOfOrNull { it.sz }?.coerceAtLeast(1e-12) ?: 1.0
    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row { Text("Price", color = C.muted, fontSize = 11.sp, modifier = Modifier.weight(1f)); Text("Size", color = C.muted, fontSize = 11.sp) }
        // Tapping a level opens a limit ticket there: sell from the ask side, buy from the bid side.
        asks.asReversed().forEach { BookRow(it.px, it.sz, maxSz, C.down) { onPrice(it.px, false) } }
        val spread = if (asks.isNotEmpty() && bids.isNotEmpty()) asks.first().px - bids.first().px else null
        Text(
            "Spread ${spread?.let { String.format(Locale.US, "%,.${priceDecimals(bids.first().px)}f", it) } ?: "—"}" + (spread?.let { "  (" + String.format(Locale.US, "%.3f%%", it / bids.first().px * 100) + ")" } ?: ""),
            style = num.copy(fontSize = 11.sp, color = C.muted), modifier = Modifier.padding(vertical = 4.dp),
        )
        bids.forEach { BookRow(it.px, it.sz, maxSz, C.up) { onPrice(it.px, true) } }
    }
}

@Composable
private fun BookRow(px: Double, sz: Double, maxSz: Double, color: Color, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(22.dp).clickable(onClick = onClick)) {
        Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().fillMaxWidth((sz / maxSz).toFloat().coerceIn(0f, 1f)).background(color.copy(alpha = 0.12f)))
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Text(fmtPrice(px), style = num.copy(fontSize = 12.sp, color = color), modifier = Modifier.weight(1f))
            Text("$" + fmtCompact(sz * px), style = num.copy(fontSize = 12.sp))
        }
    }
}

private val timeFmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US).withZone(com.alex.mfppro.data.OSLO)

@Composable
private fun TradesTape(repo: Repo, market: Market) {
    val markets by repo.markets.collectAsStateWithLifecycle()
    // Same coin on every venue MFP carries, like aggr.trade.
    val venues = markets.filter { it.symbol.equals(market.symbol, ignoreCase = true) }.ifEmpty { listOf(market) }
    DisposableEffect(venues.map { it.feedKey }) {
        val subs = venues.map { Sub("trades", it.provider, it.coin) }
        subs.forEach { repo.market.acquire(it) }
        onDispose { subs.forEach { repo.market.release(it) } }
    }
    // Keep our own longer history: the shared buffer only holds the latest few per venue.
    val tape = remember(market.symbol) { ArrayDeque<Pair<String, Trade>>() }
    val seen = remember(market.symbol) { HashSet<String>() }
    var tick by remember { mutableLongStateOf(0L) }
    var dirty by remember { mutableStateOf(false) }
    fun add(v: String, t: Trade) {
        if (!seen.add(v + t.id)) return
        tape.addFirst(v to t)
        while (tape.size > 3000) { val (pv, old) = tape.removeLast(); seen.remove(pv + old.id) }
        dirty = true
    }
    val classes by repo.classes.collectAsStateWithLifecycle()
    // Crypto comes straight from Binance, Bybit, OKX and Hyperliquid; anything else from MFP's own feed.
    val direct = com.alex.mfppro.data.AssetClasses.classOf(market, classes) == "Crypto"
    if (direct) LaunchedEffect(market.symbol) { repo.venueTrades.stream(market.symbol).collect { (v, t) -> add(v, t) } }
    else LaunchedEffect(market.symbol, venues.size) {
        repo.market.trades.collect { m -> for (v in venues) for (t in m[v.feedKey].orEmpty().asReversed()) add(v.provider, t) }
    }
    // Redraw at most four times a second however fast prints arrive.
    LaunchedEffect(Unit) { while (true) { delay(250); if (dirty) { dirty = false; tick++ } } }
    var largeOnly by remember { mutableStateOf(repo.prefs.largeOnly) }
    var minUsd by remember { mutableStateOf(repo.prefs.largeTradeMin) }
    val rows = remember(tick, largeOnly, minUsd) {
        // One market order fills many levels: merge same venue + side within 100 ms into one print, like aggr.
        val merged = ArrayList<Pair<String, Trade>>()
        for ((v, t) in tape.sortedByDescending { it.second.time }) {
            val last = merged.lastOrNull()
            if (last != null && last.first == v && last.second.buy == t.buy && kotlin.math.abs(last.second.time - t.time) <= 100) {
                val a = last.second
                val size = a.size + t.size
                val px = if (t.buy) maxOf(a.price, t.price) else minOf(a.price, t.price)
                merged[merged.size - 1] = v to a.copy(size = size, price = px)
            } else merged += v to t
            if (merged.size > 400) break
        }
        merged.asSequence().filter { !largeOnly || it.second.price * it.second.size >= minUsd }.take(60).toList()
    }
    Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Large only", color = C.text, fontSize = 12.sp)
            AppSwitch(largeOnly, { largeOnly = it; repo.prefs.largeOnly = it })
            Spacer(Modifier.weight(1f))
            for ((v, txt) in listOf(50_000 to "50K", 100_000 to "100K", 250_000 to "250K", 1_000_000 to "1M")) {
                Seg(txt, minUsd == v, C.accent) { minUsd = v; repo.prefs.largeTradeMin = v }
            }
        }
        Row(Modifier.padding(top = 6.dp, bottom = 2.dp)) {
            Text("Venue", color = C.muted, fontSize = 10.sp, modifier = Modifier.width(44.dp))
            Text("Price", color = C.muted, fontSize = 10.sp, modifier = Modifier.weight(1f))
            Text("Value", color = C.muted, fontSize = 10.sp, modifier = Modifier.weight(1f))
            Text("Time", color = C.muted, fontSize = 10.sp)
        }
        if (rows.isEmpty()) Text(if (largeOnly) "No trades over $${fmtCompact(minUsd.toDouble())} yet" else "Waiting for trades…", color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
        rows.forEach { (venue, t) ->
            val usd = t.price * t.size
            val col = if (t.buy) C.up else C.down
            // Shade by size relative to the large-trade line, like aggr.
            val heat = (usd / minUsd).coerceIn(0.0, 1.0).toFloat()
            val big = usd >= minUsd
            Row(
                Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(3.dp)).background(col.copy(alpha = 0.04f + 0.36f * heat)).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(40.dp)) { VenueTag(venue, 14.dp) }
                Text(fmtPrice(t.price), style = num.copy(fontSize = 12.sp, color = col), modifier = Modifier.weight(1f))
                Text("$" + fmtCompact(usd), style = num.copy(fontSize = 12.sp, color = C.text, fontWeight = if (big) FontWeight.Bold else FontWeight.Normal), modifier = Modifier.weight(1f))
                Text(timeFmt.format(java.time.Instant.ofEpochMilli(t.time)), style = num.copy(fontSize = 11.sp, color = C.muted))
            }
            Spacer(Modifier.height(1.dp))
        }
    }
}

/**
 * Favourites as a row of chips under the header: ticker and the day's change, the open market
 * highlighted. One tap switches market. Hidden until something is starred.
 */
@Composable
private fun FavStrip(repo: Repo, current: String, onPick: (String) -> Unit) {
    val favs = Favs.of(repo).mapNotNull { repo.market(it) }
    if (favs.isEmpty()) return
    val stats by repo.market.stats.collectThrottled(1000)
    val extras by repo.extras.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { repo.loadOverviewExtras() }
    DisposableEffect(favs.map { it.marketId }) {
        val subs = favs.map { Sub("marketStats", it.provider, it.coin) }
        subs.forEach { repo.market.acquire(it) }
        onDispose { subs.forEach { repo.market.release(it) } }
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Star, "Favourites", tint = Color(0xFFF0B90B), modifier = Modifier.size(14.dp))
        for (m in favs) {
            val on = m.marketId == current
            // Since today's daily open, as the header and Markets show it; the rolling 24h until the open loads.
            val px = stats[m.feedKey]?.markPx
            val open = extras[m.marketId]?.dayOpen?.takeIf { it > 0 }
            val chg = if (px != null && open != null) (px / open - 1) * 100 else stats[m.feedKey]?.change24hPct
            Row(
                Modifier.clip(RoundedCornerShape(6.dp)).background(if (on) C.accent.copy(alpha = 0.16f) else C.panel)
                    .clickable(enabled = !on) { onPick(m.marketId) }.padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(m.symbol, color = if (on) C.accent else C.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(" " + fmtPct(chg), style = num.copy(fontSize = 11.sp, color = pnlColor(chg)), maxLines = 1)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MarketPicker(repo: Repo, markets: List<Market>, classes: Map<String, String>, onDismiss: () -> Unit, onPick: (Market) -> Unit) {
    var q by remember { mutableStateOf("") }
    var sortBy by remember { mutableStateOf(repo.prefs.pickerSort) }
    var venue by remember { mutableStateOf<String?>(null) }
    val venues by repo.venues.collectAsStateWithLifecycle()
    val stats by repo.market.stats.collectThrottled(500)
    val extras by repo.extras.collectAsStateWithLifecycle()
    val chg4h by repo.chg4h.collectAsStateWithLifecycle()
    val all = venues.ifEmpty { markets }
    DisposableEffect(Unit) {
        val subs = markets.map { Sub("marketStats", it.provider, it.coin) }
        subs.forEach { repo.market.acquire(it) }
        onDispose { subs.forEach { repo.market.release(it) } }
    }
    LaunchedEffect(Unit) { repo.loadOverviewExtras() }
    LaunchedEffect(sortBy) { if (sortBy == "4h") repo.load4h() }
    // 24h = change since today's daily open (Settings), falling back to the feed's rolling 24h for display.
    fun d24(m: Market): Double? {
        val px = stats[m.feedKey]?.markPx ?: return null
        val open = extras[m.marketId]?.dayOpen ?: return stats[m.feedKey]?.change24hPct
        return if (open > 0) (px / open - 1) * 100 else null
    }
    // Sort on the daily-open change only, never a mix of that and the rolling 24h.
    fun sinceOpen(m: Market): Double? {
        val px = stats[m.feedKey]?.markPx ?: return null
        val open = extras[m.marketId]?.dayOpen?.takeIf { it > 0 } ?: return null
        return (px / open - 1) * 100
    }
    // Until most opens have loaded (MFP limits history requests), rank on the feed's rolling 24h: one measure for all.
    val opensReady = markets.count { (extras[it.marketId]?.dayOpen ?: 0.0) > 0 } >= markets.size * 0.8
    fun value(m: Market): Double? = when (sortBy) { "24h" -> if (opensReady) sinceOpen(m) else stats[m.feedKey]?.change24hPct; "4h" -> chg4h[m.marketId]; "vol" -> stats[m.feedKey]?.dayNtlVlm; else -> null }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = C.panel) {
        AppInput("", q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp), placeholder = "Search")
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((k, label) in listOf("24h" to "Day", "4h" to "4h", "vol" to "Vol", "name" to "A–Z")) {
                Seg(label, sortBy == k, C.accent) { sortBy = k; repo.prefs.pickerSort = k }
            }
            Spacer(Modifier.weight(1f))
            // Venue filter: tap a logo to show only that venue, again to clear.
            for (v in all.map { it.provider }.distinct().sorted()) {
                Box(
                    Modifier.clip(RoundedCornerShape(6.dp)).background(if (venue == v) C.accent.copy(alpha = 0.25f) else Color.Transparent)
                        .clickable { venue = if (venue == v) null else v }.padding(5.dp),
                ) { VenueTag(v, 16.dp) }
            }
        }
        val base = (if (venue != null) all.filter { it.provider == venue } else markets)
            .filter { q.isBlank() || it.symbol.contains(q, true) || it.coin.contains(q, true) }
        val sorted = if (sortBy == "name") base.sortedBy { it.symbol }
            else base.partition { value(it) != null }.let { (has, none) -> has.sortedByDescending { value(it)!! } + none.sortedBy { it.symbol } }
        // Starred markets first, in the chosen sort among themselves.
        val favIds = Favs.of(repo)
        val filtered = sorted.partition { it.marketId in favIds }.let { (f, rest) -> f + rest }
        LazyColumn(Modifier.fillMaxWidth().height(480.dp)) {
            items(filtered, key = { it.marketId }) { m ->
                val cls = AssetClasses.classOf(m, classes)
                val chg = if (sortBy == "4h") chg4h[m.marketId] else d24(m)
                Row(Modifier.fillMaxWidth().clickable { onPick(m) }.padding(16.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    MarketLogo(m, cls, 28.dp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(m.symbol, color = C.text, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.width(5.dp))
                            VenueTag(m.provider, 12.dp)
                        }
                        Text("$cls · ${m.maxLeverage.toInt()}x", color = C.muted, fontSize = 10.sp)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(fmtPrice(stats[m.feedKey]?.markPx), style = num.copy(fontSize = 12.sp))
                        Text((if (sortBy == "4h") "4h " else "Day ") + fmtPct(chg), style = num.copy(fontSize = 11.sp, color = pnlColor(chg)))
                    }
                    Spacer(Modifier.width(4.dp))
                    FavStar(repo, m.marketId)
                }
            }
        }
    }
}

/** Best bid/ask with sizes, spread, and how the top 20 levels split between bids and asks. */
@Composable
private fun TopOfBook(b: Book?) {
    if (b == null) return
    val bid = b.bids.firstOrNull(); val ask = b.asks.firstOrNull()
    val bidNtl = b.bids.take(20).sumOf { it.px * it.sz }
    val askNtl = b.asks.take(20).sumOf { it.px * it.sz }
    val bidShare = if (bidNtl + askNtl > 0) bidNtl / (bidNtl + askNtl) else 0.5
    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Bid", color = C.muted, fontSize = 10.sp)
                Text(fmtPrice(bid?.px) + "  " + (bid?.let { "$" + fmtCompact(it.sz * it.px) } ?: ""), style = num.copy(fontSize = 12.sp, color = C.up))
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Spread", color = C.muted, fontSize = 10.sp)
                val sp = if (bid != null && ask != null) ask.px - bid.px else null
                Text(sp?.let { String.format(Locale.US, "%,.${priceDecimals(bid!!.px)}f", it) } ?: "—", style = num.copy(fontSize = 12.sp))
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                Text("Ask", color = C.muted, fontSize = 10.sp)
                Text((ask?.let { "$" + fmtCompact(it.sz * it.px) } ?: "") + "  " + fmtPrice(ask?.px), style = num.copy(fontSize = 12.sp, color = C.down))
            }
        }
        Row(Modifier.padding(top = 4.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))) {
            Box(Modifier.weight(bidShare.toFloat().coerceIn(0.02f, 0.98f)).fillMaxHeight().background(C.up))
            Box(Modifier.weight((1 - bidShare).toFloat().coerceIn(0.02f, 0.98f)).fillMaxHeight().background(C.down))
        }
        Row {
            Text(String.format(Locale.US, "Bid depth %.1f%%", bidShare * 100), style = num.copy(fontSize = 10.sp, color = C.up))
            Spacer(Modifier.weight(1f))
            Text(String.format(Locale.US, "%.1f%% Ask depth", (1 - bidShare) * 100), style = num.copy(fontSize = 10.sp, color = C.down))
        }
    }
}

/** Full-screen chart that turns the phone sideways while open. */
@Composable
private fun LandscapeChart(
    symbol: String, interval: String, onInterval: (String) -> Unit,
    candles: List<com.alex.mfppro.data.Candle>, lines: List<PriceLine>,
    showVp: Boolean, showPoc: Boolean, vpSince: Long?, sessions: SessionOpts?,
    liq: LiqOverlay?, npocs: List<Pair<Long, Double>>, onClose: () -> Unit,
) {
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    DisposableEffect(Unit) {
        activity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose { activity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
    }
    androidx.activity.compose.BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(C.bg).systemBarsPadding().padding(horizontal = 8.dp, vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(symbol, color = C.text, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Spacer(Modifier.width(12.dp))
            IntervalRow(interval, 12.sp, Modifier.weight(1f), onInterval)
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Filled.FullscreenExit, "Exit", tint = C.text, modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClose).padding(6.dp).size(22.dp))
        }
        // Keyed like the portrait chart: a new interval starts from a fresh zoom, pan and price range.
        androidx.compose.runtime.key(symbol, interval) { CandleChart(candles, lines, Modifier.fillMaxSize(), showVp = showVp, showPoc = showPoc, vpSince = vpSince, sessions = sessions, liq = liq, npocs = npocs) }
    }
}

/** Something drawn over the whole app, above the bottom bar (the landscape chart). */
object Overlay {
    var content by mutableStateOf<(@Composable () -> Unit)?>(null)
}

/** Venue logo for the market on screen; when the coin trades on several venues, tap to switch. */
@Composable
private fun VenueSwap(market: Market, markets: List<Market>, onPick: (String) -> Unit) {
    val alts = markets.filter { it.symbol.equals(market.symbol, ignoreCase = true) }
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(end = 8.dp)) {
        Row(
            Modifier.clip(RoundedCornerShape(6.dp)).background(C.panel2).clickable { open = true }
                .padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VenueTag(market.provider, 14.dp)
            Spacer(Modifier.width(3.dp))
            Icon(Icons.Filled.ArrowDropDown, "Venues", tint = C.muted, modifier = Modifier.size(14.dp))
        }
        androidx.compose.material3.DropdownMenu(open, { open = false }, containerColor = C.panel) {
            alts.forEach { m ->
                androidx.compose.material3.DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            VenueTag(m.provider, 16.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(m.provider.replaceFirstChar { it.uppercase() }, color = if (m.marketId == market.marketId) C.accent else C.text, fontSize = 14.sp)
                        }
                    },
                    onClick = { open = false; onPick(m.marketId) },
                )
            }
        }
    }
}

/** Small two-way switch: [left] when [leftOn], else [right]. */
@Composable
fun MiniSwitch(left: String, right: String, leftOn: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.height(26.dp).clip(RoundedCornerShape(13.dp)).background(C.panel2).padding(2.dp)) {
        for ((label, on) in listOf(left to leftOn, right to !leftOn)) {
            Box(
                Modifier.fillMaxHeight().clip(RoundedCornerShape(11.dp)).background(if (on) C.accent.copy(alpha = 0.25f) else Color.Transparent)
                    .clickable { onChange(label == left) }.padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) { Text(label, color = if (on) C.text else C.muted, fontSize = 11.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal) }
        }
    }
}

/**
 * Section switcher as a segmented control: one track, each section its own
 * cell, the selected cell raised with an accent underline and count badge.
 */
@Composable
private fun PillTabs(labels: List<Pair<String, Int>>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp).height(38.dp)
            .clip(RoundedCornerShape(10.dp)).background(C.panel2).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        labels.forEachIndexed { i, (name, n) ->
            val on = i == selected
            val count = n.takeIf { it > 0 }?.toString()
            Row(
                Modifier.weight(if (name.length > 6) 1.3f else 1f).fillMaxHeight().clip(RoundedCornerShape(8.dp))
                    .background(if (on) C.panel else Color.Transparent)
                    .then(if (on) Modifier.border(1.dp, C.line, RoundedCornerShape(8.dp)) else Modifier)
                    .clickable { onSelect(i) },
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(name, color = if (on) C.text else C.muted, fontSize = 12.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1)
                count?.let {
                    Spacer(Modifier.width(4.dp))
                    Text(it, style = num.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold, color = if (on) onColor(C.accent) else C.muted),
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) C.accent else C.line).padding(horizontal = 5.dp))
                }
            }
        }
    }
}


/**
 * The Liq chip's quick menu: which leverage tiers and sources the chart uses, how much history, and the
 * legend. Changes apply at once ([onChange]).
 */
@Composable
private fun LiqQuickMenu(repo: Repo, onChange: () -> Unit) {
    val p = repo.prefs
    var open by remember { mutableStateOf(false) }
    var guide by remember { mutableStateOf(false) }
    Box {
        Text("\u25BE", color = C.accent, fontSize = 14.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { open = true }.padding(horizontal = 6.dp, vertical = 2.dp))
        androidx.compose.material3.DropdownMenu(open, onDismissRequest = { open = false }, containerColor = C.panel) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Liquidation levels", color = C.text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                var tiers by remember { mutableStateOf(p.liqTiers) }
                Text("Leverage tiers", color = C.muted, fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (lev in listOf(10, 25, 50, 100)) Seg("${lev}x", lev in tiers, liqTierColor(lev)) {
                        val next = if (lev in tiers) tiers - lev else tiers + lev
                        if (next.isNotEmpty()) { tiers = next.sorted(); p.liqTiers = tiers; onChange() }
                    }
                }
                var hist by remember { mutableStateOf(p.liqHistory) }
                Text("Sources kept", color = C.muted, fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (k in listOf(1, 2, 3, 5)) Seg(if (k == 1) "latest" else "$k", hist == k, C.accent) { hist = k; p.liqHistory = k; onChange() }
                }
                var ev by remember { mutableStateOf(p.liqEvents) }
                AppCheck("Flushes and pumps too", ev) { ev = it; p.liqEvents = it; onChange() }
                var heat by remember { mutableStateOf(p.liqHeat) }
                AppCheck("Pools heat on the right edge", heat) { heat = it; p.liqHeat = it; onChange() }
                Text("Tap a label ⓘ for details", color = C.muted, fontSize = 11.sp)
                Text("How to read it \u2192", color = C.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { open = false; guide = true }.padding(vertical = 4.dp))
            }
        }
    }
    if (guide) LiqGuideDialog { guide = false }
}

/** The legend: every mark the liquidation levels draw, in plain words. */
@Composable
fun LiqGuideDialog(onDismiss: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss, containerColor = C.panel,
        title = { Text("Liquidation levels", color = C.text, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Where positions opened · where each leverage gets liquidated", color = C.muted, fontSize = 12.sp, lineHeight = 16.sp)
                for ((mark, meaning) in com.alex.mfppro.data.LiqGuide.LEGEND) Row {
                    Text(mark, color = C.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(110.dp))
                    Text(meaning, color = C.text, fontSize = 12.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Got it", color = C.accent) } },
    )
}

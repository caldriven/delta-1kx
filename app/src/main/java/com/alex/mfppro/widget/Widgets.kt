package com.alex.mfppro.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.RemoteViews
import com.alex.mfppro.MainActivity
import com.alex.mfppro.MfpApp
import com.alex.mfppro.R
import com.alex.mfppro.data.Candle
import com.alex.mfppro.data.Market
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.Sub
import com.alex.mfppro.data.feedKey
import com.alex.mfppro.ui.accountName
import com.alex.mfppro.ui.fmtCompact
import com.alex.mfppro.ui.fmtPrice
import com.alex.mfppro.ui.fmtUsd
import com.alex.mfppro.ui.ticker
import com.alex.mfppro.ui.withLive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Home-screen widget: one row per open position, exchange-style. A row opens the position in the app. */
class PositionWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = Widgets.refresh(ctx, goAsync())
    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, o: Bundle) = Widgets.refresh(ctx, goAsync())
}

/** Home-screen widget: candles of the largest position (or the last market looked at), TradingView-style. */
class ChartWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = Widgets.refresh(ctx, goAsync())
    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, o: Bundle) = Widgets.refresh(ctx, goAsync())
}

/** Home-screen widget: the markets starred in the app, with price and the day's change. A row opens its chart. */
class MarketsWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = Widgets.refresh(ctx, goAsync())
    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, o: Bundle) = Widgets.refresh(ctx, goAsync())
}

/**
 * Draws the widgets from the live streams. While the process is alive (app open, or the background
 * monitor running) a loop pushes new numbers every few seconds, only when they changed. Otherwise
 * Android wakes the widgets every half hour and they redraw from a fresh connection.
 *
 * Which account they show, the chart's candle size and its indicators come from Settings > Display.
 * Nothing here sends an order: every tap opens the app, where the action is confirmed.
 */
object Widgets {
    const val ACTION_LINK = "com.alex.mfppro.LINK"
    private const val SCHEME = "delta1kx"
    private const val CHART_BARS = 72
    /** Extra bars fetched before the drawn ones so EMA 50 and the bands are settled at the left edge. */
    private const val WARMUP = 50
    private const val CHART_EVERY_MS = 8_000L

    /** Indicator colours, apart from the up/down colours and from each other. */
    private const val EMA20 = 0xFFE8B84A.toInt()
    private const val EMA50 = 0xFFB794F6.toInt()
    private const val VWAP = 0xFF26C6DA.toInt()

    private val lock = Mutex()
    private var posSig = ""
    private var chartSig = ""
    private var chartPushedAt = 0L
    private var sub: Sub? = null
    private var candles: List<Candle> = emptyList()
    private var candlesKey = ""
    private var candlesAt = 0L
    private var mktSig = ""
    /** 24h-stats subscriptions held for the Favourites widget's markets. */
    private var statSubs: Set<Sub> = emptySet()

    fun start(ctx: Context, repo: Repo) {
        repo.scope.launch {
            while (isActive) {
                delay(4_000)
                runCatching { pass(ctx, repo, force = false) }
            }
        }
    }

    /** Redraw now (widget added, resized, settings changed, or Android's periodic update). */
    fun refresh(ctx: Context, pending: BroadcastReceiver.PendingResult?) {
        val app = ctx.applicationContext as MfpApp
        val repo = app.repo
        val work = repo.scope.launch {
            // A process started just for this broadcast has no data yet: give the streams a moment.
            withTimeoutOrNull(6_000) {
                while (!liveSnap(repo).let { s -> s.ready && s.positions.all { it.mark != null } }) delay(250)
            }
            runCatching { pass(app, repo, force = true) }
            // The Favourites widget's stats were only just subscribed: draw again once they arrive.
            fun missing() = statSubs.any { repo.market.stats.value[feedKey(it.provider, it.coin)]?.markPx == null }
            if (missing()) {
                withTimeoutOrNull(8_000) { while (missing()) delay(250) }
                runCatching { pass(app, repo, force = true) }
            }
        }
        // Android flags the whole app as not responding if a widget broadcast is held ~10 s: let it go
        // after 7 s at most and finish drawing in the background.
        if (pending != null) repo.scope.launch {
            try { withTimeoutOrNull(7_000) { work.join() } } finally { pending.finish() }
        }
    }

    private suspend fun pass(ctx: Context, repo: Repo, force: Boolean) = lock.withLock {
        val mgr = AppWidgetManager.getInstance(ctx)
        val posIds = mgr.getAppWidgetIds(ComponentName(ctx, PositionWidget::class.java))
        val chartIds = mgr.getAppWidgetIds(ComponentName(ctx, ChartWidget::class.java))
        val mktIds = mgr.getAppWidgetIds(ComponentName(ctx, MarketsWidget::class.java))
        if (chartIds.isEmpty()) hold(repo, null)
        if (mktIds.isEmpty()) holdStats(repo, emptySet())
        if (mktIds.isNotEmpty()) marketsPass(ctx, repo, mgr, mktIds, force)
        if (posIds.isEmpty() && chartIds.isEmpty()) return@withLock
        val p = repo.prefs
        val snap = liveSnap(repo, p.widgetAccountId)
        // Not connected yet: keep whatever the widget shows rather than blanking it.
        if (!snap.ready) return@withLock
        val col = WColors(p)
        val look = "${p.theme}${p.colorBlind}/${p.widgetAccountId}/${p.widgetTf}/${p.widgetIndicators.sorted()}"
        if (posIds.isNotEmpty()) {
            val sig = snap.positions.joinToString("|") { "${it.p.id},${fmtUsd(it.pnl)},${fmtRoe(it.roe)},${it.mark?.let(::fmtPrice)},${it.sizeText}" } +
                "/${fmtUsd(snap.room)}/${snap.hasKey}${snap.authFailed}${snap.connected}/$look/${LocalTime.now().minute}"
            if (force || sig != posSig) {
                posSig = sig
                for (id in posIds) mgr.updateAppWidget(id, positionsViews(ctx, repo, snap, col, mgr.getAppWidgetOptions(id)))
            }
        }
        if (chartIds.isNotEmpty()) chartPass(ctx, repo, mgr, chartIds, snap, col, look, force)
    }

    /** One tick subscription for the charted market, so its price is live even without a position. */
    private fun hold(repo: Repo, want: Sub?) {
        if (want == sub) return
        sub?.let { repo.market.release(it) }
        want?.let { repo.market.acquire(it) }
        sub = want
    }

    private fun holdStats(repo: Repo, want: Set<Sub>) {
        if (want == statSubs) return
        (statSubs - want).forEach { repo.market.release(it) }
        (want - statSubs).forEach { repo.market.acquire(it) }
        statSubs = want
    }

    /**
     * The Favourites widget: starred markets in the order they were starred; with none starred,
     * BTC, ETH and SOL, and a hint on how to choose. Day change as in the app's Markets list: since
     * today's daily open once that has loaded, the venue's rolling 24h until then.
     */
    private fun marketsPass(ctx: Context, repo: Repo, mgr: AppWidgetManager, ids: IntArray, force: Boolean) {
        val wl = repo.prefs.watchlists.let { ls -> ls.firstOrNull { it.id == repo.prefs.widgetListId } ?: ls.first() }
        val favs = wl.ids.mapNotNull { repo.market(it) }
        val all = repo.markets.value
        val list = favs.ifEmpty { listOf("BTC", "ETH", "SOL").mapNotNull { s -> all.firstOrNull { it.symbol == s } } }
        holdStats(repo, list.map { Sub("marketStats", it.provider, it.coin) }.toSet())
        val stats = repo.market.stats.value
        val marks = repo.market.marks.value
        val extras = repo.extras.value
        val col = WColors(repo.prefs)
        data class Row(val m: Market, val px: Double?, val chg: Double?, val vol: Double?)
        val rows = list.map { m ->
            val s = stats[m.feedKey]
            val px = marks[m.feedKey]?.takeIf { it > 0 } ?: s?.markPx
            val open = extras[m.marketId]?.dayOpen?.takeIf { it > 0 }
            Row(m, px, if (px != null && open != null) (px / open - 1) * 100 else s?.change24hPct, s?.dayNtlVlm)
        }
        val sig = rows.joinToString("|") { "${it.m.marketId},${fmtPrice(it.px, it.m)},${it.chg?.let { c -> String.format(Locale.US, "%.2f", c) }},${fmtCompact(it.vol)}" } +
            "/${favs.isEmpty()}/${repo.prefs.theme}${repo.prefs.colorBlind}/${LocalTime.now().minute}"
        if (!force && sig == mktSig) return
        mktSig = sig
        for (id in ids) {
            val v = RemoteViews(ctx.packageName, R.layout.widget_markets)
            v.setInt(R.id.bg, "setColorFilter", col.panel)
            v.setTextViewText(R.id.title, if (favs.isEmpty()) "Markets" else wl.name); v.setTextColor(R.id.title, col.text)
            v.setTextViewText(R.id.time, if (favs.isEmpty()) if (wl.id == com.alex.mfppro.data.WatchList.FAV) "star markets in the app to choose" else "${wl.name} is empty" else LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")))
            v.setTextColor(R.id.time, col.muted)
            v.setOnClickPendingIntent(R.id.header, link(ctx, "home"))
            v.removeAllViews(R.id.rows)
            val hDp = mgr.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
            val fit = if (hDp <= 0) 3 else ((hDp - 44) / 50).coerceIn(1, 10)
            for (r in rows.take(fit)) {
                val rv = RemoteViews(ctx.packageName, R.layout.widget_mkt_row)
                rv.setTextViewText(R.id.mkt_sym, ticker(r.m.symbol, r.m.provider)); rv.setTextColor(R.id.mkt_sym, col.text)
                rv.setTextViewText(R.id.mkt_vol, r.vol?.let { "Vol $" + fmtCompact(it) } ?: ""); rv.setTextColor(R.id.mkt_vol, col.muted)
                rv.setTextViewText(R.id.mkt_px, fmtPrice(r.px, r.m)); rv.setTextColor(R.id.mkt_px, col.text)
                val flat = r.chg == null || abs(r.chg) < 0.005
                rv.setInt(R.id.mkt_pill, "setColorFilter", if (flat) col.line else if (r.chg!! > 0) col.up else col.down)
                rv.setTextViewText(R.id.mkt_chg, r.chg?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—")
                rv.setTextColor(R.id.mkt_chg, if (flat) col.text else Color.WHITE)
                rv.setOnClickPendingIntent(R.id.mkt_main, link(ctx, "market", r.m.marketId))
                v.addView(R.id.rows, rv)
            }
            mgr.updateAppWidget(id, v)
        }
    }

    /** The name the widgets give the chosen account, or null when they show every account. */
    private fun chosenAccount(repo: Repo): String? =
        repo.prefs.widgetAccountId?.let { repo.account.accounts.value[it] }?.takeIf { it.account.status == "active" }?.let(::accountName)

    private suspend fun chartPass(
        ctx: Context, repo: Repo, mgr: AppWidgetManager, ids: IntArray, snap: LiveSnap, col: WColors, look: String, force: Boolean,
    ) {
        val tf = repo.prefs.widgetTf
        val ind = repo.prefs.widgetIndicators
        // The largest position; with nothing open, the market last looked at in the app.
        val lp = snap.positions.firstOrNull()
        val market: Market? = if (lp != null) repo.market(lp.p.marketId) else
            repo.prefs.lastMarketId?.let { repo.market(it) } ?: repo.markets.value.firstOrNull { it.symbol == "BTC" } ?: repo.markets.value.firstOrNull()
        val provider = lp?.p?.provider ?: market?.provider
        val coin = lp?.p?.coin ?: market?.coin
        if (provider.isNullOrEmpty() || coin.isNullOrEmpty()) return
        hold(repo, Sub("ticks", provider, coin))
        val key = feedKey(provider, coin)
        val now = System.currentTimeMillis()
        if ("$key/$tf" != candlesKey) { candles = emptyList(); candlesKey = "$key/$tf"; candlesAt = 0 }
        // Bars once a minute through the shared history limiter; the live price moves the last one in between.
        // Fetched outside the drawing lock: a slow history request must not hold up the other widgets.
        if (now - candlesAt > 60_000 && repo.market.live.value) {
            candlesAt = now
            val want = "$key/$tf"
            repo.scope.launch {
                val c = runCatching { repo.market.candleHistory(provider, coin, tf, CHART_BARS + WARMUP) }.getOrNull().orEmpty()
                lock.withLock {
                    if (candlesKey != want) return@withLock
                    if (c.isNotEmpty()) { candles = c; chartSig = ""; chartPushedAt = 0 } else candlesAt = System.currentTimeMillis() - 45_000
                }
                if (c.isNotEmpty()) runCatching { pass(ctx, repo, force = false) }
            }
        }
        val mark = repo.market.marks.value[key]
        val all = candles.withLive(mark)
        val price = mark ?: all.lastOrNull()?.c
        val exits = lp?.let { repo.exitsOf(it.p) }.orEmpty()
        val tp = exits.firstOrNull { it.exitGroup == "tp" }?.exitPrice
        val sl = exits.firstOrNull { it.exitGroup == "sl" }?.exitPrice
        val sig = "$key/${lp?.p?.id}/${fmtUsd(lp?.pnl)}/${fmtPrice(price, market)}/${all.size}/${all.lastOrNull()?.openTime}/$tp/$sl/$look"
        if (!force && (sig == chartSig || now - chartPushedAt < CHART_EVERY_MS)) return
        chartSig = sig; chartPushedAt = now

        val name = lp?.name ?: market?.let { ticker(it.symbol, it.provider) } ?: coin
        val shown = all.takeLast(CHART_BARS)
        val change = shown.firstOrNull()?.o?.takeIf { it > 0 }?.let { o -> price?.let { (it / o - 1) * 100 } }
        val open = when {
            lp != null -> link(ctx, "position", lp.p.id)
            market != null -> link(ctx, "market", market.marketId)
            else -> link(ctx, "home")
        }
        for (id in ids) {
            val v = RemoteViews(ctx.packageName, R.layout.widget_chart)
            v.setInt(R.id.bg, "setColorFilter", col.panel)
            v.setTextViewText(R.id.sym, name); v.setTextColor(R.id.sym, col.text)
            v.setTextViewText(R.id.tf, listOfNotNull(tf, chosenAccount(repo)).joinToString(" · ")); v.setTextColor(R.id.tf, col.muted)
            if (lp != null) {
                val side = if (lp.p.isLong) col.up else col.down
                v.setTextViewText(R.id.sub, "${lp.side} · ${lp.sizeText}"); v.setTextColor(R.id.sub, side)
                v.setTextViewText(R.id.pnl, fmtUsd(lp.pnl, true)); v.setTextColor(R.id.pnl, col.pnl(lp.pnl))
                v.setTextViewText(R.id.roe, fmtRoe(lp.roe)); v.setTextColor(R.id.roe, col.pnl(lp.pnl))
            } else {
                v.setTextViewText(R.id.sub, "No open position"); v.setTextColor(R.id.sub, col.muted)
                v.setTextViewText(R.id.pnl, fmtPrice(price, market)); v.setTextColor(R.id.pnl, col.text)
                v.setTextViewText(R.id.roe, change?.let { String.format(Locale.US, "%+.2f%%", it) } ?: ""); v.setTextColor(R.id.roe, col.pnl(change))
            }
            val o = mgr.getAppWidgetOptions(id)
            val wDp = (o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: 320) - 28
            val hDp = (o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 } ?: 190) - 74
            v.setImageViewBitmap(R.id.chart, chartBitmap(ctx, wDp, hDp, all, lp, tp, sl, market, col, ind, "$name · $tf"))
            v.setOnClickPendingIntent(R.id.root, open)
            mgr.updateAppWidget(id, v)
        }
    }

    private fun positionsViews(ctx: Context, repo: Repo, s: LiveSnap, col: WColors, opts: Bundle): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_positions)
        v.setInt(R.id.bg, "setColorFilter", col.panel)
        v.setTextViewText(R.id.title, chosenAccount(repo) ?: "Positions"); v.setTextColor(R.id.title, col.text)
        val offline = s.hasKey && !s.connected
        v.setTextViewText(R.id.time, if (offline) "offline" else LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")))
        v.setTextColor(R.id.time, if (offline) col.down else col.muted)
        v.setTextViewText(R.id.total, s.room?.let { "Room ${fmtUsd(it)}" } ?: ""); v.setTextColor(R.id.total, col.muted)
        v.setOnClickPendingIntent(R.id.header, link(ctx, "home"))
        for (c in listOf(R.id.col_market, R.id.col_mark, R.id.col_pnl)) v.setTextColor(c, col.muted)
        v.setViewVisibility(R.id.cols, if (s.positions.isEmpty()) View.GONE else View.VISIBLE)

        v.removeAllViews(R.id.rows)
        // Rows that fit between the header and the footer at the widget's current height.
        val hDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        val fit = if (hDp <= 0) 2 else ((hDp - 88) / 52).coerceIn(1, 8)
        val severalAccounts = s.positions.map { it.p.accountId }.distinct().size > 1
        for (lp in s.positions.take(fit)) {
            val r = RemoteViews(ctx.packageName, R.layout.widget_pos_row)
            val side = if (lp.p.isLong) col.up else col.down
            r.setInt(R.id.row_bar, "setColorFilter", side)
            r.setTextViewText(R.id.row_sym, lp.name); r.setTextColor(R.id.row_sym, col.text)
            r.setTextViewText(R.id.row_sub, listOfNotNull("${lp.side} · ${lp.sizeText}", lp.account.takeIf { severalAccounts }).joinToString(" · "))
            r.setTextColor(R.id.row_sub, side)
            r.setTextViewText(R.id.row_mark, lp.mark?.let { fmtPrice(it, repo.market(lp.p.marketId)) } ?: "—"); r.setTextColor(R.id.row_mark, col.text)
            r.setTextViewText(R.id.row_pnl, fmtUsd(lp.pnl, true)); r.setTextColor(R.id.row_pnl, col.pnl(lp.pnl))
            r.setTextViewText(R.id.row_roe, fmtRoe(lp.roe)); r.setTextColor(R.id.row_roe, col.pnl(lp.pnl))
            r.setOnClickPendingIntent(R.id.row_main, link(ctx, "position", lp.p.id))
            v.addView(R.id.rows, r)
        }
        if (s.positions.isEmpty()) {
            val n = RemoteViews(ctx.packageName, R.layout.widget_note)
            n.setTextViewText(R.id.note, when {
                !s.hasKey -> "Add your API key in the app."
                s.authFailed -> "Check the API key in Settings."
                else -> "No open positions"
            })
            n.setTextColor(R.id.note, col.muted)
            n.setOnClickPendingIntent(R.id.note, link(ctx, "home"))
            v.addView(R.id.rows, n)
        }
        // Footer: the total when there is more than one position, and how many didn't fit.
        val more = s.positions.size - fit
        val foot = SpannableStringBuilder()
        if (s.positions.size > 1) {
            foot.append("Total ")
            val at = foot.length
            foot.append(fmtUsd(s.pnl, true))
            foot.setSpan(ForegroundColorSpan(col.pnl(s.pnl)), at, foot.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (more > 0) foot.append(if (foot.isEmpty()) "" else "   ·   ").append("$more more position${if (more > 1) "s" else ""}")
        v.setTextViewText(R.id.footer, foot)
        v.setTextColor(R.id.footer, col.muted)
        v.setViewVisibility(R.id.footer, if (foot.isEmpty()) View.GONE else View.VISIBLE)
        return v
    }

    /** Opens the app at a position's manage screen, its close confirmation, a market's chart, or the Dashboard. */
    internal fun link(ctx: Context, host: String, id: String? = null, close: Boolean = false): PendingIntent {
        val uri = Uri.Builder().scheme(SCHEME).authority(host).apply {
            id?.let { appendPath(it) }
            if (close) appendQueryParameter("do", "close")
        }.build()
        return PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).setAction(ACTION_LINK).setData(uri),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun ema(c: List<Candle>, n: Int): List<Double?> {
        val k = 2.0 / (n + 1)
        var e: Double? = null
        return c.mapIndexed { i, b ->
            e = if (e == null) b.c else b.c * k + e!! * (1 - k)
            e.takeIf { i >= n - 1 }
        }
    }

    /** Bollinger Bands (20, 2): middle, upper, lower. */
    private fun bands(c: List<Candle>, n: Int = 20, k: Double = 2.0): List<Triple<Double, Double, Double>?> = c.indices.map { i ->
        if (i < n - 1) return@map null
        val w = c.subList(i - n + 1, i + 1).map { it.c }
        val m = w.average()
        val sd = sqrt(w.sumOf { (it - m) * (it - m) } / n)
        Triple(m, m + k * sd, m - k * sd)
    }

    /** VWAP starting again each UTC day, as exchanges and TradingView do by default. */
    private fun vwap(c: List<Candle>): List<Double?> {
        var day = -1L; var pv = 0.0; var vol = 0.0
        return c.map { b ->
            val d = Math.floorDiv(b.openTime, 86_400_000L)
            if (d != day) { day = d; pv = 0.0; vol = 0.0 }
            pv += (b.h + b.l + b.c) / 3 * b.v; vol += b.v
            if (vol > 0) pv / vol else null
        }
    }

    /** A round step for about [n] grid lines over [span]: 1, 2, 2.5 or 5 times a power of ten. */
    private fun niceStep(span: Double, n: Int): Double {
        val raw = span / n
        if (raw <= 0) return 1.0
        val mag = 10.0.pow(floor(log10(raw)))
        return listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * mag }.first { it >= raw }
    }

    /**
     * Candles drawn the way TradingView draws them: a faint grid, prices on the right axis, times along
     * the bottom, the ticker as a watermark, the chosen indicators with a legend, volume at the foot,
     * the position's entry, TP and SL, and the live price as a dotted line with its tag on the axis.
     */
    private fun chartBitmap(
        ctx: Context, wDp: Int, hDp: Int, all: List<Candle>, lp: LivePos?, tp: Double?, sl: Double?, market: Market?,
        col: WColors, ind: Set<String>, watermark: String,
    ): Bitmap {
        // Capped so the bitmap stays small enough to hand to the launcher.
        val d = min(ctx.resources.displayMetrics.density, 900f / wDp.coerceAtLeast(1))
        val w = (wDp * d).toInt().coerceAtLeast(64)
        val h = (hDp * d).toInt().coerceAtLeast(48)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9.5f * d }
        if (all.isEmpty()) {
            text.color = col.muted; text.textSize = 12f * d; text.textAlign = Paint.Align.CENTER
            c.drawText("Chart loads once the app is connected", w / 2f, h / 2f, text)
            return bmp
        }
        val from = max(0, all.size - CHART_BARS)
        val bars = all.subList(from, all.size)
        fun <T> tail(xs: List<T>) = xs.subList(from, xs.size)
        val e20 = if ("ema20" in ind) tail(ema(all, 20)) else null
        val e50 = if ("ema50" in ind) tail(ema(all, 50)) else null
        val vw = if ("vwap" in ind) tail(vwap(all)) else null
        val bb = if ("bb" in ind) tail(bands(all)) else null
        val levels = "levels" in ind && lp != null

        val last = bars.last().c
        val axisW = 54f * d
        val timeH = 14f * d
        val plotW = w - axisW
        val top = 6f * d
        val bot = h - timeH

        // Price range: the candles, the drawn indicators, and the position's levels when they are near.
        var lo = bars.minOf { it.l }
        var hi = bars.maxOf { it.h }
        bb?.filterNotNull()?.forEach { lo = min(lo, it.third); hi = max(hi, it.second) }
        // Overlaid lines count towards the scale, as TradingView autoscales to them.
        for (s in listOfNotNull(e20, e50, vw)) s.filterNotNull().forEach { lo = min(lo, it); hi = max(hi, it) }
        if (levels) {
            val span = hi - lo
            for (lv in listOfNotNull(lp!!.p.entryPrice, tp, sl)) if (lv > lo - span && lv < hi + span) { lo = min(lo, lv); hi = max(hi, lv) }
        }
        val pad = (hi - lo).takeIf { it > 0 }?.times(0.06) ?: (hi * 0.001).coerceAtLeast(1e-9)
        lo -= pad; hi += pad
        // Volume takes the bottom fifth, under the candles.
        val volTop = bot - (bot - top) * 0.2f
        val priceBot = if ("volume" in ind) bot - (bot - top) * 0.08f else bot
        fun y(v: Double) = (top + (hi - v) / (hi - lo) * (priceBot - top)).toFloat()
        val step = plotW / bars.size
        fun x(i: Int) = step * (i + 0.5f)

        // Grid and the price axis.
        val grid = (col.line and 0x00FFFFFF) or 0x55000000
        paint.color = grid; paint.strokeWidth = max(1f, d * 0.6f)
        text.color = col.muted; text.textAlign = Paint.Align.LEFT
        val tick = niceStep(hi - lo, 4)
        val lastY = y(last)
        var t = ceil(lo / tick) * tick
        while (t < hi) {
            val yy = y(t)
            c.drawLine(0f, yy, plotW, yy, paint)
            // Hide a label the live price tag would cover.
            if (abs(yy - lastY) > 11f * d) c.drawText(fmtPrice(t, market), plotW + 5f * d, yy - (text.descent() + text.ascent()) / 2, text)
            t += tick
        }
        // Times along the bottom, four or so, with their grid lines.
        val zone = ZoneId.systemDefault()
        val fmt = DateTimeFormatter.ofPattern("HH:mm")
        val every = max(1, bars.size / 4)
        text.textAlign = Paint.Align.CENTER
        for (i in every / 2 until bars.size step every) {
            c.drawLine(x(i), top, x(i), bot, paint)
            c.drawText(fmt.format(Instant.ofEpochMilli(bars[i].openTime).atZone(zone)), x(i), h - 3f * d, text)
        }

        // Watermark: the ticker and timeframe, large and faint behind the candles.
        text.textAlign = Paint.Align.CENTER; text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = min(26f * d, plotW / (watermark.length * 0.62f))
        text.color = (col.text and 0x00FFFFFF) or 0x12000000
        c.drawText(watermark, plotW / 2, (top + priceBot) / 2 - (text.descent() + text.ascent()) / 2, text)
        text.typeface = Typeface.DEFAULT; text.textSize = 9.5f * d

        // Volume.
        if ("volume" in ind) {
            val vmax = bars.maxOf { it.v }.takeIf { it > 0 }
            if (vmax != null) bars.forEachIndexed { i, b ->
                paint.color = ((if (b.c >= b.o) col.up else col.down) and 0x00FFFFFF) or 0x40000000
                val vh = (b.v / vmax * (bot - volTop)).toFloat()
                c.drawRect(x(i) - step * 0.35f, bot - vh, x(i) + step * 0.35f, bot, paint)
            }
        }

        // Everything price-scaled stays inside the plot: nothing runs into the volume, axis or time labels.
        c.save()
        c.clipRect(0f, top, plotW, priceBot)
        // Bollinger Bands: a faint fill between the bands, the bands, and the basis.
        if (bb != null) {
            val band = (col.muted and 0x00FFFFFF)
            val fill = Path(); var started = false
            bb.forEachIndexed { i, b -> if (b != null) { if (!started) { fill.moveTo(x(i), y(b.second)); started = true } else fill.lineTo(x(i), y(b.second)) } }
            for (i in bb.indices.reversed()) bb[i]?.let { fill.lineTo(x(i), y(it.third)) }
            if (started) { fill.close(); paint.style = Paint.Style.FILL; paint.color = band or 0x14000000; c.drawPath(fill, paint) }
            line(c, paint, bb.map { it?.second }, ::x, ::y, band or 0x80000000.toInt(), d)
            line(c, paint, bb.map { it?.third }, ::x, ::y, band or 0x80000000.toInt(), d)
            line(c, paint, bb.map { it?.first }, ::x, ::y, band or 0x60000000, d)
        }

        // Candles.
        paint.style = Paint.Style.FILL
        val half = max(1f, step * 0.33f)
        bars.forEachIndexed { i, b ->
            paint.color = if (b.c >= b.o) col.up else col.down
            paint.strokeWidth = max(1f, d * 0.8f)
            c.drawLine(x(i), y(b.h), x(i), y(b.l), paint)
            val yo = y(b.o); val yc = y(b.c)
            c.drawRect(x(i) - half, min(yo, yc), x(i) + half, max(max(yo, yc), min(yo, yc) + d), paint)
        }

        vw?.let { line(c, paint, it, ::x, ::y, VWAP, d * 1.3f) }
        e50?.let { line(c, paint, it, ::x, ::y, EMA50, d * 1.3f) }
        e20?.let { line(c, paint, it, ::x, ::y, EMA20, d * 1.3f) }
        c.restore()

        // Position levels: dashed, labelled at the left edge so they never sit under the price tag.
        fun level(v: Double?, color: Int, label: String) {
            if (v == null || v < lo || v > hi) return
            val yy = y(v)
            paint.style = Paint.Style.STROKE; paint.color = color; paint.strokeWidth = max(1f, d)
            paint.pathEffect = DashPathEffect(floatArrayOf(6f * d, 4f * d), 0f)
            c.drawLine(0f, yy, plotW, yy, paint)
            paint.pathEffect = null; paint.style = Paint.Style.FILL
            text.textAlign = Paint.Align.LEFT; text.color = color; text.typeface = Typeface.DEFAULT_BOLD
            val above = yy - 3f * d > top + 10f * d
            c.drawText("$label ${fmtPrice(v, market)}", 3f * d, if (above) yy - 3f * d else yy + 11f * d, text)
            text.typeface = Typeface.DEFAULT
        }
        if (levels) {
            level(tp, col.up, "TP")
            level(sl, col.down, "SL")
            level(lp!!.p.entryPrice, col.muted, "Entry")
        }

        // Live price: dotted line in the last candle's colour, its tag on the axis.
        val lastCol = if (last >= bars.last().o) col.up else col.down
        paint.style = Paint.Style.STROKE; paint.color = lastCol; paint.strokeWidth = max(1f, d)
        paint.pathEffect = DashPathEffect(floatArrayOf(1.5f * d, 2.5f * d), 0f)
        c.drawLine(0f, lastY, plotW, lastY, paint)
        paint.pathEffect = null; paint.style = Paint.Style.FILL
        val tagH = 8f * d
        val cy = lastY.coerceIn(tagH, h - timeH - tagH + 4f * d)
        c.drawRoundRect(RectF(plotW + 1f * d, cy - tagH, w.toFloat(), cy + tagH), 3f * d, 3f * d, paint)
        val lum = 0.299 * Color.red(lastCol) + 0.587 * Color.green(lastCol) + 0.114 * Color.blue(lastCol)
        text.color = if (lum > 150) Color.BLACK else Color.WHITE; text.textAlign = Paint.Align.CENTER; text.typeface = Typeface.DEFAULT_BOLD
        c.drawText(fmtPrice(last, market), plotW + 1f * d + (axisW - 1f * d) / 2, cy - (text.descent() + text.ascent()) / 2, text)
        text.typeface = Typeface.DEFAULT

        // Legend for the lines drawn, top left, as TradingView lists its studies.
        text.textAlign = Paint.Align.LEFT; text.textSize = 9f * d
        var lx = 3f * d
        for ((on, label, color) in listOf(Triple(e20 != null, "EMA 20", EMA20), Triple(e50 != null, "EMA 50", EMA50),
            Triple(vw != null, "VWAP", VWAP), Triple(bb != null, "BB 20 2", col.muted))) {
            if (!on) continue
            text.color = color
            c.drawText(label, lx, top - text.ascent(), text)
            lx += text.measureText(label) + 8f * d
        }
        return bmp
    }

    /** A study line through the values that exist; gaps (warm-up) are skipped. */
    private fun line(c: Canvas, paint: Paint, vs: List<Double?>, x: (Int) -> Float, y: (Double) -> Float, color: Int, width: Float) {
        val path = Path(); var pen = false
        vs.forEachIndexed { i, v -> if (v == null) pen = false else if (!pen) { path.moveTo(x(i), y(v)); pen = true } else path.lineTo(x(i), y(v)) }
        paint.style = Paint.Style.STROKE; paint.color = color; paint.strokeWidth = width; paint.strokeJoin = Paint.Join.ROUND
        c.drawPath(path, paint)
        paint.style = Paint.Style.FILL
    }
}

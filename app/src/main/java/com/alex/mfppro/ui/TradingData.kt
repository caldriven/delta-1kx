package com.alex.mfppro.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alex.mfppro.data.Market
import com.alex.mfppro.data.OiHistory
import com.alex.mfppro.data.OiPoint
import com.alex.mfppro.data.OiRange
import com.alex.mfppro.data.OiSample
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.changeOver
import com.alex.mfppro.data.priceChangeOver
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

private const val HOUR = 3_600_000L

/**
 * What price and open interest moving together say about who is trading. [tone]: 1 bullish,
 * -1 bearish, 0 neither, 2 a build-up that usually comes before a move.
 */
private enum class OiRead(val label: String, val note: String, val tone: Int) {
    LongsIn("Longs opening", "Price up on rising OI: new money behind the move.", 1),
    ShortsOut("Shorts covering", "Price up on falling OI: shorts closing, not new buyers. Rallies like this fade easily.", 0),
    ShortsIn("Shorts opening", "Price down on rising OI: new shorts pressing it lower.", -1),
    LongsOut("Longs exiting", "Price down on falling OI: longs closing or liquidated. Selling may be running out.", 0),
    Building("Building", "OI rising while price holds: positions stacking up before a move.", 2),
    Unwinding("Unwinding", "OI falling while price holds: traders stepping out.", 0),
    NoFuel("No new positions", "Price moved but OI didn't: little conviction behind it.", 0),
    Quiet("Quiet", "Price and OI both flat.", 0),
}

/** Noise bands widen with the window: about ±0.4% OI and ±0.25% price over an hour. */
private fun readOf(price: Double?, oi: Double?, hours: Int): OiRead? {
    if (oi == null || price == null) return null
    val oiT = 0.4 * sqrt(hours.toDouble())
    val pT = 0.25 * sqrt(hours.toDouble())
    val o = if (oi > oiT) 1 else if (oi < -oiT) -1 else 0
    val p = if (price > pT) 1 else if (price < -pT) -1 else 0
    return when {
        p > 0 && o > 0 -> OiRead.LongsIn
        p > 0 && o < 0 -> OiRead.ShortsOut
        p < 0 && o > 0 -> OiRead.ShortsIn
        p < 0 && o < 0 -> OiRead.LongsOut
        o > 0 -> OiRead.Building
        o < 0 -> OiRead.Unwinding
        p != 0 -> OiRead.NoFuel
        else -> OiRead.Quiet
    }
}

private fun toneColor(tone: Int): Color = when (tone) {
    1 -> C.up
    -1 -> C.down
    2 -> C.accent
    else -> C.muted
}

@Composable
fun TradingData(repo: Repo, market: Market, liveOi: Double?, mark: Double?, sessionOi: List<OiPoint>) {
    if (!repo.oiHistory.supported(market.provider)) {
        SessionOnly(market, liveOi, sessionOi)
        return
    }
    var range by rememberSaveable { mutableStateOf(OiRange.H24) }
    var hist by remember(market.marketId, range) { mutableStateOf<OiHistory?>(null) }
    var day by remember(market.marketId) { mutableStateOf<OiHistory?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    // Venue data is 5-minute granular; refresh once a minute while visible.
    LaunchedEffect(market.marketId, range) {
        while (true) {
            runCatching {
                val h = repo.oiHistory.load(market.provider, market.coin, range, mark)
                hist = h
                if (range == OiRange.H24) day = h
                else if (day == null) day = repo.oiHistory.load(market.provider, market.coin, OiRange.H24, mark)
                error = null
            }.onFailure { error = it.message }
            delay(60_000)
        }
    }

    val samples = hist?.samples.orEmpty()
    val daySamples = day?.samples.orEmpty()
    val windows = listOf(1, 4, 24).map { h ->
        val oi = daySamples.changeOver(h * HOUR)
        val px = daySamples.priceChangeOver(h * HOUR)
        Triple(h, oi to px, readOf(px, oi, h))
    }
    // The 4-hour read leads: long enough to mean something, short enough to trade on today.
    val lead = windows[1].third ?: windows[0].third
    val oiNow = liveOi ?: daySamples.lastOrNull()?.usd
    val coins = daySamples.lastOrNull()?.coins

    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        // Headline: what the flow says, then the size of the market.
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (lead != null) ReadTag(lead.label, toneColor(lead.tone))
            else Text(if (error != null) "OI unavailable" else "Reading OI…", color = C.muted, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            Column(horizontalAlignment = Alignment.End) {
                Text("OI $" + fmtCompact(oiNow), style = num.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold))
                coins?.let { Text("${fmtCompact(it)} ${market.symbol}", style = num.copy(fontSize = 10.sp, color = C.muted)) }
            }
        }
        lead?.let {
            Text((if (windows[1].third != null) "4h · " else "1h · ") + it.note, color = C.text, fontSize = 12.sp, lineHeight = 16.sp,
                modifier = Modifier.padding(top = 4.dp))
        }

        // One cell per window: OI and price change side by side, and the read.
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((h, ch, read) in windows) WindowCell("${h}h", ch.first, ch.second, read, Modifier.weight(1f))
        }

        // Chart header: legend and range.
        Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Dot(C.up); Text(" OI", color = C.muted, fontSize = 11.sp)
            if (samples.any { it.price != null }) { Spacer(Modifier.width(8.dp)); Dot(C.accent); Text(" Price", color = C.muted, fontSize = 11.sp) }
            Spacer(Modifier.width(8.dp)); Text("▮ OI Δ", color = C.muted, fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) { OiRange.entries.forEach { r -> MiniSeg(r.label, r == range) { range = r } } }
        }
        when {
            samples.size >= 2 -> OiHistoryChart(samples, range, Modifier.fillMaxWidth().height(170.dp).padding(top = 4.dp))
            error != null -> Text("Couldn't load OI history: $error", color = C.down, fontSize = 12.sp, modifier = Modifier.padding(vertical = 20.dp))
            else -> Text("Loading…", color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 20.dp))
        }

        (hist?.longPct ?: day?.longPct)?.let { LongShortBar(it, day?.longPctAgo ?: hist?.longPctAgo) }
        Text("${market.provider.replaceFirstChar { it.uppercase() }} public futures data · hold the chart to inspect", color = C.muted, fontSize = 10.sp,
            modifier = Modifier.padding(top = 6.dp))
    }
}

/** Venues with no OI history: the live figure and what this session has seen. */
@Composable
private fun SessionOnly(market: Market, liveOi: Double?, sessionOi: List<OiPoint>) {
    val first = sessionOi.firstOrNull()?.oi
    val last = sessionOi.lastOrNull()?.oi
    val chg = if (first != null && last != null && first > 0 && sessionOi.size >= 2) (last / first - 1) * 100 else null
    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("OI $" + fmtCompact(liveOi), style = num.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold))
            Spacer(Modifier.width(8.dp))
            if (chg != null) Text(fmtPct(chg) + " this session", style = num.copy(fontSize = 12.sp, color = pnlColor(chg)))
        }
        Text("${market.provider} publishes no OI history, so this only covers the time the app has been open.",
            color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(vertical = 6.dp))
        OiSparkline(sessionOi, Modifier.fillMaxWidth().height(140.dp))
    }
}

@Composable
private fun ReadTag(label: String, color: Color) {
    Text(label, color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.15f)).padding(horizontal = 8.dp, vertical = 4.dp))
}

@Composable
private fun Dot(color: Color) = Box(Modifier.size(7.dp).clip(CircleShape).background(color))

@Composable
private fun MiniSeg(label: String, on: Boolean, onClick: () -> Unit) {
    Text(label, fontSize = 11.sp, color = if (on) C.text else C.muted, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.clip(RoundedCornerShape(5.dp)).background(if (on) C.panel2 else Color.Transparent)
            .pointerInput(onClick) { detectTapGestures { onClick() } }.padding(horizontal = 8.dp, vertical = 3.dp))
}

@Composable
private fun WindowCell(label: String, oi: Double?, price: Double?, read: OiRead?, modifier: Modifier) {
    val tone = read?.let { toneColor(it.tone) } ?: C.muted
    Column(modifier.clip(RoundedCornerShape(8.dp)).background(C.panel).padding(horizontal = 8.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = C.muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Dot(tone)
        }
        Row(Modifier.padding(top = 2.dp)) {
            Text("OI", color = C.muted, fontSize = 10.sp, modifier = Modifier.width(18.dp))
            Text(fmtPct(oi), style = num.copy(fontSize = 12.sp, color = pnlColor(oi)), maxLines = 1)
        }
        Row {
            Text("Px", color = C.muted, fontSize = 10.sp, modifier = Modifier.width(18.dp))
            Text(fmtPct(price), style = num.copy(fontSize = 12.sp, color = pnlColor(price)), maxLines = 1)
        }
        Text(read?.label ?: "—", color = tone, fontSize = 10.sp, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun LongShortBar(longPct: Double, longPctAgo: Double?) {
    val shift = longPctAgo?.let { longPct - it }
    Column(Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Long ${String.format(Locale.US, "%.1f%%", longPct)}", style = num.copy(fontSize = 12.sp, color = C.up))
            Spacer(Modifier.weight(1f))
            Text(
                "Accounts" + (shift?.let { String.format(Locale.US, " · %+.1f pts long in 24h", it) } ?: ""),
                color = C.muted, fontSize = 10.sp,
            )
            Spacer(Modifier.weight(1f))
            Text("Short ${String.format(Locale.US, "%.1f%%", 100 - longPct)}", style = num.copy(fontSize = 12.sp, color = C.down))
        }
        Row(Modifier.fillMaxWidth().height(5.dp).padding(top = 1.dp).clip(RoundedCornerShape(3.dp))) {
            Box(Modifier.weight(longPct.toFloat().coerceIn(1f, 99f)).fillMaxHeight().background(C.up))
            Spacer(Modifier.width(2.dp))
            Box(Modifier.weight((100 - longPct).toFloat().coerceIn(1f, 99f)).fillMaxHeight().background(C.down))
        }
        // A one-sided crowd is the fuel for a squeeze the other way.
        val crowd = when {
            longPct >= 65 -> "Crowd heavily long: a drop can cascade through their stops."
            longPct <= 35 -> "Crowd heavily short: a rise can squeeze them."
            else -> null
        }
        crowd?.let { Text(it, color = C.muted, fontSize = 10.sp, modifier = Modifier.padding(top = 3.dp)) }
    }
}

private val axis get() = TextStyle(fontFamily = Mono, fontSize = 9.sp, color = C.muted, fontFeatureSettings = "tnum")

/**
 * OI as a filled line, price over it on its own scale, and each sample's change in OI as bars along
 * the bottom. Press and drag to read any point.
 */
@Composable
private fun OiHistoryChart(samples: List<OiSample>, range: OiRange, modifier: Modifier) {
    val tm = rememberTextMeasurer()
    val fmt = remember(range) { SimpleDateFormat(if (range == OiRange.H24) "HH:mm" else "dd MMM", Locale.US) }
    val fmtAt = remember { SimpleDateFormat("dd MMM HH:mm", Locale.US) }
    var touch by remember(samples) { mutableStateOf<Float?>(null) }
    val upC = C.up; val downC = C.down; val accentC = C.accent; val lineC = C.line; val panelC = C.panel2; val textC = C.text
    Canvas(modifier
        .pointerInput(samples) { detectTapGestures(onPress = { touch = it.x; tryAwaitRelease(); touch = null }) }
        .pointerInput(samples) {
            detectHorizontalDragGestures(
                onDragStart = { touch = it.x }, onDragEnd = { touch = null }, onDragCancel = { touch = null },
            ) { change, _ -> touch = change.position.x }
        }) {
        val left = 40.dp.toPx(); val right = 46.dp.toPx(); val bottom = 13.dp.toPx()
        val w = size.width - left - right
        val total = size.height - bottom
        val barBand = total * 0.2f
        val h = total - barBand - 4.dp.toPx()
        val t0 = samples.first().time; val t1 = samples.last().time
        val x = { t: Long -> left + (t - t0).toFloat() / (t1 - t0).coerceAtLeast(1) * w }

        val oHi = samples.maxOf { it.usd }; val oLo = samples.minOf { it.usd }
        val oy = { v: Double -> ((oHi - v) / (oHi - oLo).coerceAtLeast(1e-9) * h * 0.9 + h * 0.05).toFloat() }
        for (i in 0..3) {
            val v = oLo + (oHi - oLo) * i / 3
            val yy = oy(v)
            drawLine(lineC.copy(alpha = 0.35f), Offset(left, yy), Offset(left + w, yy), 1f)
            drawText(tm, "$" + fmtCompact(v), Offset(0f, yy - 6.dp.toPx()), axis)
        }
        val area = Path().apply {
            moveTo(x(t0), h)
            samples.forEach { lineTo(x(it.time), oy(it.usd)) }
            lineTo(x(t1), h); close()
        }
        drawPath(area, Brush.verticalGradient(listOf(upC.copy(alpha = 0.28f), upC.copy(alpha = 0.0f)), 0f, h))
        val line = Path().apply { samples.forEachIndexed { i, s -> if (i == 0) moveTo(x(s.time), oy(s.usd)) else lineTo(x(s.time), oy(s.usd)) } }
        drawPath(line, upC, style = Stroke(1.8f))

        val priced = samples.filter { it.price != null }
        var py: ((Double) -> Float)? = null
        if (priced.size >= 2) {
            val pHi = priced.maxOf { it.price!! }; val pLo = priced.minOf { it.price!! }
            val f = { v: Double -> ((pHi - v) / (pHi - pLo).coerceAtLeast(1e-12) * h * 0.9 + h * 0.05).toFloat() }
            py = f
            val pl = Path().apply { priced.forEachIndexed { i, s -> if (i == 0) moveTo(x(s.time), f(s.price!!)) else lineTo(x(s.time), f(s.price!!)) } }
            drawPath(pl, accentC, style = Stroke(1.5f))
            for (i in 0..3) {
                val v = pLo + (pHi - pLo) * i / 3
                drawText(tm, fmtPrice(v), Offset(left + w + 4.dp.toPx(), f(v) - 6.dp.toPx()), axis)
            }
        }

        // OI delta bars: green where OI grew over the sample, red where it shrank.
        val deltas = samples.zipWithNext { a, b -> b.usd - a.usd }
        val maxAbs = deltas.maxOfOrNull { abs(it) }?.takeIf { it > 0 } ?: 1.0
        val mid = h + 4.dp.toPx() + barBand / 2
        val bw = (w / samples.size.coerceAtLeast(1)).coerceAtLeast(1f)
        drawLine(lineC.copy(alpha = 0.35f), Offset(left, mid), Offset(left + w, mid), 1f)
        deltas.forEachIndexed { i, d ->
            val bh = (abs(d) / maxAbs * barBand / 2).toFloat().coerceAtLeast(0.5f)
            val xx = x(samples[i + 1].time) - bw / 2
            drawRect(if (d >= 0) upC.copy(alpha = 0.8f) else downC.copy(alpha = 0.8f),
                topLeft = Offset(xx, if (d >= 0) mid - bh else mid), size = Size((bw * 0.7f).coerceAtLeast(1f), bh))
        }

        for (i in 0..3) {
            val t = t0 + (t1 - t0) * i / 3
            val label = fmt.format(Date(t))
            val lw = tm.measure(label, axis).size.width
            drawText(tm, label, Offset((x(t) - lw / 2f).coerceIn(left, left + w - lw), total + 1.dp.toPx()), axis)
        }

        // Crosshair: the nearest sample to the finger and its values.
        touch?.let { tx ->
            val t = t0 + ((tx - left) / w).coerceIn(0f, 1f).let { (it * (t1 - t0)).toLong() }
            val idx = samples.indices.minByOrNull { abs(samples[it].time - t) } ?: return@let
            val s = samples[idx]
            val sx = x(s.time)
            drawLine(textC.copy(alpha = 0.5f), Offset(sx, 0f), Offset(sx, total), 1f)
            drawCircle(upC, 3.dp.toPx(), Offset(sx, oy(s.usd)))
            val f = py
            s.price?.let { p -> if (f != null) drawCircle(accentC, 3.dp.toPx(), Offset(sx, f(p))) }
            val d = if (idx > 0) s.usd - samples[idx - 1].usd else null
            val text = buildString {
                append(fmtAt.format(Date(s.time)))
                append("   OI $").append(fmtCompact(s.usd))
                d?.let { append(" (").append(if (it >= 0) "+" else "-").append("$").append(fmtCompact(abs(it))).append(")") }
                s.price?.let { append("   ").append(fmtPrice(it)) }
            }
            val style = axis.copy(color = textC, fontSize = 10.sp)
            val m = tm.measure(text, style)
            val pad = 4.dp.toPx()
            val bx = (sx - m.size.width / 2f - pad).coerceIn(0f, size.width - m.size.width - pad * 2)
            drawRoundRect(panelC.copy(alpha = 0.95f), Offset(bx, 0f), Size(m.size.width + pad * 2, m.size.height + pad), CornerRadius(4.dp.toPx()))
            drawText(m, topLeft = Offset(bx + pad, pad / 2))
        }
    }
}

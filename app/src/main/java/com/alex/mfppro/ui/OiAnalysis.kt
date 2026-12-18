package com.alex.mfppro.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alex.mfppro.data.AssetClasses
import com.alex.mfppro.data.OiBar
import com.alex.mfppro.data.OiRegime
import com.alex.mfppro.data.OiTf
import com.alex.mfppro.data.OiVenue
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.regimeOf
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

private val BINANCE_C = Color(0xFFF0B90B)
private val BYBIT_C = Color(0xFF9CA3AF)

/** Colour of a bar's read: strong moves in full colour, weak ones (covering, liquidation) faded. */
private fun regimeColor(r: OiRegime): Color = when (r) {
    OiRegime.LONGS_IN -> C.up
    OiRegime.SHORTS_OUT -> C.up.copy(alpha = 0.4f)
    OiRegime.SHORTS_IN -> C.down
    OiRegime.LONGS_OUT -> C.down.copy(alpha = 0.4f)
    OiRegime.FLAT -> C.muted.copy(alpha = 0.5f)
}

/** One bar as the chart draws it: the venue picked, or both summed. [oiB]/[oiY] are each venue's own OI. */
private data class Row(val bar: OiBar, val oiB: Double?, val oiY: Double?)

/** Bars shown at once: enough history to read a trend, wide enough to tap one. */
private const val SHOWN = 120

/**
 * Open interest under price, bar by bar, from Binance or Bybit (or both, summed or side by side).
 * Every OI bar is coloured by what price and OI did together (Shaleen's general rule), and Compare marks
 * the bars where the two venues disagree: one adding positions while the other sheds them.
 */
@Composable
fun OiAnalysis(repo: Repo) {
    val markets by repo.markets.collectAsStateWithLifecycle()
    val classes by repo.classes.collectAsStateWithLifecycle()
    val stats by repo.market.stats.collectAsStateWithLifecycle()
    // Crypto only (stocks and FX have no Binance or Bybit perpetual), busiest first, one per symbol.
    val symbols = remember(markets, classes, stats.size) {
        markets.filter { AssetClasses.classOf(it, classes) == "Crypto" }
            .sortedByDescending { stats[it.feedKey]?.dayNtlVlm ?: 0.0 }
            .map { it.symbol.uppercase() }.distinct().take(40)
    }
    val lastChart = remember(markets) { markets.firstOrNull { it.marketId == repo.prefs.lastMarketId }?.symbol?.uppercase() }
    var symbol by remember { mutableStateOf(repo.prefs.oiSymbol ?: lastChart?.takeIf { it in symbols } ?: "BTC") }
    var venue by remember { mutableStateOf(OiVenue.entries.firstOrNull { it.name == repo.prefs.oiVenue } ?: OiVenue.BINANCE) }
    var tf by remember { mutableStateOf(OiTf.entries.firstOrNull { it.name == repo.prefs.oiTf } ?: OiTf.H1) }
    var showVol by remember { mutableStateOf(repo.prefs.oiShowVol) }

    var rows by remember { mutableStateOf<List<Row>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(symbol, venue, tf) {
        rows = null; error = null
        while (true) {
            runCatching { load(repo, symbol, venue, tf) }
                .onSuccess { rows = it; error = if (it.isEmpty()) "No ${venueName(venue)} perpetual for $symbol" else null }
                .onFailure { if (rows == null) error = "No ${venueName(venue)} data for $symbol (${it.message})" }
            // A new bar every few minutes at most; a minute keeps the newest one current.
            delay(60_000)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // Market: the one shown first, then the one on the chart, then the busiest crypto markets.
        val order = (listOfNotNull(symbol, lastChart?.takeIf { it in symbols }) + symbols).distinct()
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (s in order) Pick(s, s == symbol) { symbol = s; repo.prefs.oiSymbol = s }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Segments(OiVenue.entries.map { it.label }, venue.ordinal, Modifier.weight(1f)) { venue = OiVenue.entries[it]; repo.prefs.oiVenue = venue.name }
            Spacer(Modifier.width(8.dp))
            Pick("Vol", showVol) { showVol = !showVol; repo.prefs.oiShowVol = showVol }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp)) {
            Segments(OiTf.entries.map { it.label }, tf.ordinal, Modifier.fillMaxWidth()) { tf = OiTf.entries[it]; repo.prefs.oiTf = tf.name }
        }

        val list = rows
        when {
            error != null && list.isNullOrEmpty() -> Text(error!!, color = C.muted, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
            list == null -> Text("Loading ${venueName(venue)} $symbol…", color = C.muted, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
            else -> {
                val shown = list.takeLast(SHOWN)
                Summary(shown, venue, tf, symbol)
                OiChart(shown, venue, showVol, tf)
                Legend(venue)
            }
        }
    }
}

private fun venueName(v: OiVenue) = when (v) { OiVenue.BYBIT -> "Bybit"; OiVenue.BINANCE -> "Binance"; else -> "Binance or Bybit" }

/** Loads the venue picked; Both and Compare load the two and line them up by bar time. */
private suspend fun load(repo: Repo, symbol: String, venue: OiVenue, tf: OiTf): List<Row> = when (venue) {
    OiVenue.BINANCE -> repo.oiBars.load(OiVenue.BINANCE, symbol, tf).map { Row(it, it.oi, null) }
    OiVenue.BYBIT -> repo.oiBars.load(OiVenue.BYBIT, symbol, tf).map { Row(it, null, it.oi) }
    else -> coroutineScope {
        val b = async { runCatching { repo.oiBars.load(OiVenue.BINANCE, symbol, tf) }.getOrDefault(emptyList()) }
        val y = async { runCatching { repo.oiBars.load(OiVenue.BYBIT, symbol, tf) }.getOrDefault(emptyList()) }
        val bb = b.await(); val yy = y.await().associateBy { it.time }
        if (bb.isEmpty()) yy.values.sortedBy { it.time }.map { Row(it, null, it.oi) }
        // Price is Binance's; volume and (for Both) OI are the two added, only where both venues have the bar.
        else bb.map { k ->
            val other = yy[k.time]
            val a = k.oi; val c = other?.oi
            val sum = if (a != null && c != null) a + c else null
            Row(k.copy(volUsd = k.volUsd + (other?.volUsd ?: 0.0), oi = if (venue == OiVenue.BOTH) sum else k.oi), k.oi, other?.oi)
        }
    }
}

private fun pct(a: Double?, b: Double?) = if (a != null && b != null && a > 0) (b / a - 1) * 100 else null

/** Headline: OI now, its change over the bars shown, the read of the last few bars and, side by side, where the venues part. */
@Composable
private fun Summary(rows: List<Row>, venue: OiVenue, tf: OiTf, symbol: String) {
    val last = rows.lastOrNull() ?: return
    // The read over the last ~4 hours' worth of bars (at least 3): one bar alone is mostly noise.
    val n = max(3, (4 * 3_600_000L / tf.ms).toInt()).coerceAtMost(rows.size - 1)
    val from = rows.getOrNull(rows.size - 1 - n)
    val dPx = from?.let { (last.bar.c / it.bar.c - 1) * 100 }
    val dOi = pct(from?.bar?.oi, last.bar.oi)
    val read = if (dPx != null && dOi != null) regimeOf(dPx, dOi, flat = 0.15) else null
    val first = rows.firstOrNull { it.bar.oi != null }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.panel).padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$symbol ${venue.label} ${tf.label}  ", color = C.muted, fontSize = 12.sp)
            if (read != null) Text(read.label, color = if (read == OiRegime.FLAT) C.muted else regimeColor(read).copy(alpha = 1f),
                fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Column(horizontalAlignment = Alignment.End) {
                Text((when (venue) { OiVenue.COMPARE -> "Binance OI $"; OiVenue.BOTH -> "Total OI $"; else -> "OI $" }) + fmtCompact(last.bar.oi), style = num.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold))
                Text(fmtPct(pct(first?.bar?.oi, last.bar.oi)) + " over ${rows.size} bars", style = num.copy(fontSize = 10.sp, color = C.muted))
            }
        }
        if (read != null) Text("Last $n bars: price ${fmtPct(dPx)}, OI ${fmtPct(dOi)}. ${read.note}", color = C.muted, fontSize = 11.sp, lineHeight = 15.sp,
            modifier = Modifier.padding(top = 4.dp))
        if (venue == OiVenue.COMPARE || venue == OiVenue.BOTH) {
            val b0 = rows.getOrNull(rows.size - 1 - n)
            val db = pct(b0?.oiB, last.oiB); val dy = pct(b0?.oiY, last.oiY)
            val split = db != null && dy != null && db * dy < 0 && abs(db) > 0.15 && abs(dy) > 0.15
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Dot(BINANCE_C); Text(" Binance $" + fmtCompact(last.oiB) + " " + fmtPct(db), style = num.copy(fontSize = 11.sp))
                Spacer(Modifier.width(12.dp))
                Dot(BYBIT_C); Text(" Bybit $" + fmtCompact(last.oiY) + " " + fmtPct(dy), style = num.copy(fontSize = 11.sp))
            }
            if (split) Text("Venues disagree: one is adding positions while the other sheds them.", color = C.accent, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

@Composable
private fun Dot(c: Color) = Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(c))

/**
 * Price candles (volume at their foot) over a boxed OI pane on the same bars. OI bars run from the previous
 * bar's OI to this one's, coloured by the read. Compare draws each venue's OI as % from the first bar shown
 * and marks the bars where they move opposite ways. Drag across to read any bar.
 */
@Composable
private fun OiChart(rows: List<Row>, venue: OiVenue, showVol: Boolean, tf: OiTf) {
    val tm = rememberTextMeasurer()
    var cross by remember(rows) { mutableStateOf<Int?>(null) }
    val axis = TextStyle(fontSize = 10.sp, color = C.muted, fontFeatureSettings = "tnum")
    val timeFmt = remember(tf) { SimpleDateFormat(if (tf.ms >= 86_400_000) "d MMM" else "d MMM HH:mm", Locale.getDefault()) }
    Box(Modifier.padding(horizontal = 8.dp).fillMaxWidth().height(420.dp)) {
        Canvas(Modifier.fillMaxSize().pointerInput(rows) {
            val axisW = 52.dp.toPx()
            fun idx(x: Float) = ((x / ((size.width - axisW) / rows.size)).toInt()).coerceIn(0, rows.size - 1)
            detectDragGestures(onDragStart = { cross = idx(it.x) }, onDragEnd = { cross = null }, onDragCancel = { cross = null }) { ch, _ -> cross = idx(ch.position.x) }
        }.pointerInput(rows) {
            val axisW = 52.dp.toPx()
            detectTapGestures { o -> val i = ((o.x / ((size.width - axisW) / rows.size)).toInt()).coerceIn(0, rows.size - 1); cross = if (cross == i) null else i }
        }) {
            if (rows.isEmpty()) return@Canvas
            val axisW = 52.dp.toPx()
            val w = size.width - axisW
            val barW = w / rows.size
            val gap = 8.dp.toPx()
            val oiH = size.height * 0.36f
            val pxH = size.height - oiH - gap - 14.dp.toPx()
            val volH = if (showVol) pxH * 0.18f else 0f
            // Price pane.
            val hi = rows.maxOf { it.bar.h }; val lo = rows.minOf { it.bar.l }
            val span = (hi - lo).takeIf { it > 0 } ?: 1.0
            fun py(p: Double) = ((hi - p) / span * (pxH - volH - 4f)).toFloat() + 2f
            val maxVol = rows.maxOf { it.bar.volUsd }.coerceAtLeast(1e-9)
            rows.forEachIndexed { i, r ->
                val x = i * barW + barW / 2
                val k = r.bar
                val col = if (k.c >= k.o) C.up else C.down
                drawLine(col, Offset(x, py(k.h)), Offset(x, py(k.l)), 1f)
                val top = py(max(k.o, k.c)); val bot = py(minOf(k.o, k.c))
                drawRect(col, Offset(x - barW * 0.35f, top), Size(max(1f, barW * 0.7f), max(1f, bot - top)))
                if (showVol) {
                    val vh = (k.volUsd / maxVol * volH * 0.9).toFloat()
                    drawRect(col.copy(alpha = 0.3f), Offset(x - barW * 0.35f, pxH - vh), Size(max(1f, barW * 0.7f), vh))
                }
            }
            axisLabels(tm, axis, hi, lo, 0f, pxH - volH, w, ::fmtPrice)
            // OI pane, boxed.
            val top = pxH + gap
            drawRect(C.panel, Offset(0f, top), Size(w, oiH))
            drawRect(C.line, Offset(0f, top), Size(w, oiH), style = Stroke(1f))
            if (venue == OiVenue.COMPARE) compareOi(rows, top, oiH, w, barW, tm, axis)
            else {
                val vals = rows.mapNotNull { it.bar.oi }
                if (vals.size >= 2) {
                    val oHi = vals.max(); val oLo = vals.min(); val oSpan = (oHi - oLo).takeIf { it > 0 } ?: 1.0
                    fun oy(v: Double) = (top + 4f + (oHi - v) / oSpan * (oiH - 8f)).toFloat()
                    rows.forEachIndexed { i, r ->
                        val prev = rows.getOrNull(i - 1)?.bar?.oi ?: return@forEachIndexed
                        val cur = r.bar.oi ?: return@forEachIndexed
                        val dPx = (r.bar.c / r.bar.o - 1) * 100
                        val reg = regimeOf(dPx, (cur / prev - 1) * 100, flat = 0.02)
                        val x = i * barW + barW / 2
                        val a = oy(prev); val b = oy(cur)
                        drawRect(regimeColor(reg), Offset(x - barW * 0.35f, minOf(a, b)), Size(max(1f, barW * 0.7f), max(1.5f, abs(a - b))))
                    }
                    axisLabels(tm, axis, oHi, oLo, top + 4f, oiH - 8f, w) { "$" + fmtCompact(it) }
                } else drawText(tm.measure("No OI history this far back", axis), topLeft = Offset(8f, top + 8f))
            }
            // Time labels under the OI pane.
            listOf(0, rows.size / 2, rows.size - 1).forEach { i ->
                val t = tm.measure(timeFmt.format(Date(rows[i].bar.time)), axis)
                val x = (i * barW + barW / 2 - t.size.width / 2f).coerceIn(0f, w - t.size.width)
                drawText(t, topLeft = Offset(x, size.height - t.size.height))
            }
            // Crosshair: a line through both panes and the bar's numbers on top.
            cross?.let { i ->
                val r = rows[i]
                val x = i * barW + barW / 2
                drawLine(C.text.copy(alpha = 0.4f), Offset(x, 0f), Offset(x, top + oiH), 1f)
                val prev = rows.getOrNull(i - 1)
                val dOi = pct(prev?.bar?.oi, r.bar.oi)
                val reg = if (dOi != null) regimeOf((r.bar.c / r.bar.o - 1) * 100, dOi, flat = 0.02) else null
                val txt = listOfNotNull(timeFmt.format(Date(r.bar.time)), fmtPrice(r.bar.c), "OI $" + fmtCompact(r.bar.oi) + " " + fmtPct(dOi),
                    "Vol $" + fmtCompact(r.bar.volUsd), reg?.label).joinToString("  ")
                val t = tm.measure(txt, axis.copy(color = C.text))
                drawRect(C.panel2, Offset(0f, 0f), Size(t.size.width + 12f, t.size.height + 6f))
                drawText(t, topLeft = Offset(6f, 3f))
            }
        }
    }
}

/** Three price labels on the right of a pane. */
private fun DrawScope.axisLabels(tm: androidx.compose.ui.text.TextMeasurer, st: TextStyle, hi: Double, lo: Double, top: Float, h: Float, x: Float, f: (Double) -> String) {
    for (k in 0..2) {
        val v = hi - (hi - lo) * k / 2
        val t = tm.measure(f(v), st)
        drawText(t, topLeft = Offset(x + 4f, (top + h * k / 2 - t.size.height / 2f).coerceIn(top, top + h - t.size.height)))
    }
}

/** Each venue's OI as % from the first bar shown, so their sizes don't matter; split bars marked on top. */
private fun DrawScope.compareOi(rows: List<Row>, top: Float, h: Float, w: Float, barW: Float, tm: androidx.compose.ui.text.TextMeasurer, st: TextStyle) {
    val b0 = rows.firstOrNull { it.oiB != null }?.oiB; val y0 = rows.firstOrNull { it.oiY != null }?.oiY
    val bs = rows.map { r -> if (b0 != null && r.oiB != null) (r.oiB / b0 - 1) * 100 else null }
    val ys = rows.map { r -> if (y0 != null && r.oiY != null) (r.oiY / y0 - 1) * 100 else null }
    val all = (bs + ys).filterNotNull()
    if (all.size < 2) { drawText(tm.measure("No OI history this far back", st), topLeft = Offset(8f, top + 8f)); return }
    val hi = all.max(); val lo = all.min(); val span = (hi - lo).takeIf { it > 0 } ?: 1.0
    fun y(v: Double) = (top + 10f + (hi - v) / span * (h - 16f)).toFloat()
    // Bars where one venue added and the other shed (each over 0.05%): a small mark at the top.
    rows.indices.drop(1).forEach { i ->
        val db = pct(rows[i - 1].oiB, rows[i].oiB); val dy = pct(rows[i - 1].oiY, rows[i].oiY)
        if (db != null && dy != null && db * dy < 0 && abs(db) > 0.05 && abs(dy) > 0.05)
            drawCircle(C.accent, 2.5f * density, Offset(i * barW + barW / 2, top + 5f))
    }
    for ((series, col) in listOf(bs to BINANCE_C, ys to BYBIT_C)) {
        val p = Path(); var started = false
        series.forEachIndexed { i, v ->
            if (v == null) { started = false; return@forEachIndexed }
            val x = i * barW + barW / 2
            if (!started) { p.moveTo(x, y(v)); started = true } else p.lineTo(x, y(v))
        }
        drawPath(p, col, style = Stroke(1.6f * density))
    }
    axisLabels(tm, st, hi, lo, top + 10f, h - 16f, w) { fmtPct(it) }
}

@Composable
private fun Legend(venue: OiVenue) {
    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        if (venue == OiVenue.COMPARE) Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(BINANCE_C); Text(" Binance   ", color = C.muted, fontSize = 11.sp)
            Dot(BYBIT_C); Text(" Bybit   ", color = C.muted, fontSize = 11.sp)
            Dot(C.accent); Text(" venues split", color = C.muted, fontSize = 11.sp)
        } else for (r in OiRegime.entries.filter { it != OiRegime.FLAT }) Row(Modifier.padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(regimeColor(r)))
            Text("  " + r.label + ": ", color = C.text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(r.note.substringAfter(": "), color = C.muted, fontSize = 11.sp, maxLines = 1)
        }
        if (venue == OiVenue.BOTH) Text("Both: Binance and Bybit OI and volume added together; price is Binance's.", color = C.muted, fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun Pick(label: String, on: Boolean, onClick: () -> Unit) {
    Text(label, color = if (on) C.text else C.muted, fontSize = 12.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(if (on) C.panel2 else C.panel)
            .border(1.dp, if (on) C.accent.copy(alpha = 0.6f) else C.line, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 5.dp))
}

@Composable
private fun Segments(labels: List<String>, selected: Int, modifier: Modifier, onPick: (Int) -> Unit) {
    Row(modifier.clip(RoundedCornerShape(8.dp)).background(C.panel)) {
        labels.forEachIndexed { i, l ->
            Text(l, color = if (i == selected) C.text else C.muted, fontSize = 12.sp, fontWeight = if (i == selected) FontWeight.SemiBold else FontWeight.Normal,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(if (i == selected) C.panel2 else Color.Transparent)
                    .clickable { onPick(i) }.padding(vertical = 6.dp))
        }
    }
}

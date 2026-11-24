package com.alex.mfppro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alex.mfppro.data.AssetClasses
import com.alex.mfppro.data.Candle
import com.alex.mfppro.data.Market
import com.alex.mfppro.data.MarketExtra
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.Stats
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/** Hours of 1h candles: a week, enough for a "normal" volatility and a stable beta. */
private const val BARS = 168
/** "Now" for volatility and volume: the last 12 hours. */
private const val RECENT = 12

/** One coin's short-term picture against BTC and against its own week. */
private class Setup(
    val m: Market,
    val beta: Double,        // moves this much per 1% BTC move
    val rs24: Double,        // 24h return beyond what its beta to BTC explains, %
    val volRatio: Double,    // last 12h volatility ÷ its 7d normal
    val volumeRatio: Double, // last 12h volume ÷ its 7d average 12h
    val chg24: Double,
) {
    val tags = mutableListOf<Pair<String, Color>>()
}

private enum class SetupFilter(val label: String) { SETUPS("Setups"), BETA("High beta"), COILED("Coiled"), AVOID("Avoid"), ALL("All") }

private fun rets(c: List<Candle>): Map<Long, Double> {
    val out = HashMap<Long, Double>()
    for (i in 1 until c.size) if (c[i - 1].c > 0 && c[i].c > 0) out[c[i].openTime] = ln(c[i].c / c[i - 1].c)
    return out
}

private fun sd(x: List<Double>): Double {
    if (x.size < 3) return 0.0
    val m = x.average()
    return sqrt(x.sumOf { (it - m) * (it - m) } / (x.size - 1))
}

private fun build(m: Market, c: List<Candle>, btc: Map<Long, Double>, btc24: Double): Setup? {
    if (c.size < 48) return null
    val r = rets(c)
    val times = r.keys.sorted()
    val series = times.map { r[it]!! }
    val base = sd(series)
    if (base <= 0) return null
    val volRatio = sd(series.takeLast(RECENT)) / base
    // Beta on the hours both traded.
    val both = times.filter { it in btc }
    val xs = both.map { btc[it]!! }; val ys = both.map { r[it]!! }
    val mx = xs.average(); val my = ys.average()
    val varX = xs.sumOf { (it - mx) * (it - mx) }
    val beta = if (varX > 0) xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / varX else 1.0
    val last = c.last().c
    val back = c.getOrNull(c.size - 25)?.c ?: c.first().c
    val chg24 = (last / back - 1) * 100
    // Volume in dollars, last 12h against the week's average 12h.
    val usd = c.map { it.v * it.c }
    val recentVol = usd.takeLast(RECENT).sum()
    val avg12 = usd.sum() / usd.size * RECENT
    val volumeRatio = if (avg12 > 0) recentVol / avg12 else 1.0
    return Setup(m, beta, chg24 - beta * btc24, volRatio, volumeRatio, chg24)
}

/**
 * Short-term setups across the busiest crypto: which coins lead BTC with high beta, which are
 * coiling (volatility compressed while volume and open interest build), and which to stay away
 * from (overheated, dead, or lagging BTC). Refreshed every 5 minutes while on screen.
 */
@Composable
internal fun SetupScanner(
    repo: Repo, markets: List<Market>, stats: Map<String, Stats>, extras: Map<String, MarketExtra>,
    classes: Map<String, String>, onOpenMarket: (String) -> Unit,
) {
    val chg1h by repo.chg1h.collectAsStateWithLifecycle()
    var filter by remember { mutableStateOf(SetupFilter.SETUPS) }
    // Long or short ideas: the same numbers, read for the other side.
    var short by remember { mutableStateOf(repo.prefs.scannerShort) }
    var setups by remember { mutableStateOf<List<Setup>?>(null) }
    // Freeze the universe once volume ranks are in, so live re-ranking doesn't restart the scan.
    val crypto = markets.filter { AssetClasses.classOf(it, classes) == "Crypto" }
    val haveVol = crypto.isNotEmpty() && crypto.count { stats[it.feedKey]?.dayNtlVlm != null } >= crypto.size * 0.8
    var universe by remember { mutableStateOf<List<Market>>(emptyList()) }
    if (universe.isEmpty() && haveVol) universe = crypto.sortedByDescending { stats[it.feedKey]?.dayNtlVlm ?: 0.0 }.take(30)
        .let { top -> (listOfNotNull(crypto.firstOrNull { it.symbol == "BTC" }) + top).distinctBy { it.marketId } }

    LaunchedEffect(universe) {
        if (universe.isEmpty()) return@LaunchedEffect
        while (true) {
            repo.load1h(universe)
            val candles = coroutineScope {
                universe.map { m -> async { runCatching { repo.history(m, "1h", BARS + 1) }.getOrDefault(emptyList()) } }.awaitAll()
            }
            val btcIdx = universe.indexOfFirst { it.symbol == "BTC" }
            val btcC = candles.getOrNull(btcIdx).orEmpty()
            val btcR = rets(btcC)
            val btc24 = if (btcC.size > 25) (btcC.last().c / btcC[btcC.size - 25].c - 1) * 100 else 0.0
            setups = universe.indices.filter { it != btcIdx }.mapNotNull { i -> build(universe[i], candles[i], btcR, btc24) }
            delay(5 * 60_000L)
        }
    }

    Card {
        SlideSwitch(listOf("Long ideas", "Short ideas"), if (short) 1 else 0, listOf(C.up, C.down), Modifier.fillMaxWidth().padding(bottom = 6.dp), height = 30.dp) {
            short = it == 1; repo.prefs.scannerShort = short
        }
        Text(
            if (short) "Short the laggards, not the leaders: high beta to BTC and weaker than BTC fall hardest when BTC dips. Coiled = calm price while volume and OI build, often before a move."
            else "Long the leaders, not the laggards: high beta to BTC and stronger than BTC. Coiled = calm price while volume and OI build, often before a move.",
            color = C.muted, fontSize = 11.sp, lineHeight = 15.sp,
        )
        Row(Modifier.padding(vertical = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            SetupFilter.entries.forEach { f -> Seg(f.label, filter == f, if (short) C.down else C.accent) { filter = f } }
        }
        val list = setups
        if (list == null) {
            Text(if (universe.isEmpty()) "Waiting for market volumes…" else "Scanning ${universe.size} markets…", color = C.muted, fontSize = 12.sp)
            return@Card
        }
        // Tags, in the order they matter for the chosen side.
        for (s in list) {
            s.tags.clear()
            val oi = extras[s.m.marketId]?.oi24h
            if (s.volRatio < 0.7 && s.volumeRatio > 1.2 && (oi ?: 0.0) > 2) s.tags += "Coiled" to Color(0xFF22D3EE)
            if (s.beta >= 1.2 && s.rs24 > 0) s.tags += "Leader" to (if (short) C.accent else C.up)
            if (s.beta >= 1.2 && s.rs24 < 0) s.tags += "Laggard" to (if (short) C.down else C.accent)
            if (s.rs24 < -2) s.tags += "Weak vs BTC" to (if (short) C.down else C.accent)
            if (s.rs24 > 2) s.tags += "Strong vs BTC" to (if (short) C.accent else C.up)
            // Price stretched while OI piles in: crowded longs, fuel for a flush.
            if (s.chg24 > 5 && (oi ?: 0.0) > 5) s.tags += "Crowded long" to (if (short) C.down else C.accent)
            if (s.chg24 < -5 && (oi ?: 0.0) > 5) s.tags += "Crowded short" to (if (short) C.accent else C.up)
            if (s.volRatio > 2) s.tags += "Overheated" to C.muted
            if (s.volRatio < 0.5 && s.volumeRatio < 0.8) s.tags += "Dead" to C.muted
        }
        fun has(s: Setup, t: String) = s.tags.any { it.first == t }
        // Best first: strongest vs BTC for longs, weakest for shorts.
        val edge: (Setup) -> Double = { if (short) -it.rs24 else it.rs24 }
        val shown = if (!short) when (filter) {
            SetupFilter.SETUPS -> list.filter { has(it, "Coiled") || has(it, "Leader") || has(it, "Crowded short") }.sortedByDescending(edge)
            SetupFilter.BETA -> list.filter { it.beta >= 1.2 }.sortedByDescending(edge)
            SetupFilter.COILED -> list.filter { it.volRatio < 0.8 }.sortedBy { it.volRatio }
            SetupFilter.AVOID -> list.filter { has(it, "Overheated") || has(it, "Dead") || has(it, "Weak vs BTC") || has(it, "Crowded long") }.sortedBy(edge)
            SetupFilter.ALL -> list.sortedByDescending(edge)
        } else when (filter) {
            SetupFilter.SETUPS -> list.filter { has(it, "Coiled") || has(it, "Laggard") || has(it, "Weak vs BTC") || has(it, "Crowded long") }.sortedByDescending(edge)
            SetupFilter.BETA -> list.filter { it.beta >= 1.2 }.sortedByDescending(edge)
            SetupFilter.COILED -> list.filter { it.volRatio < 0.8 }.sortedBy { it.volRatio }
            // Don't short strength, squeezes in the making, or dead markets.
            SetupFilter.AVOID -> list.filter { has(it, "Overheated") || has(it, "Dead") || has(it, "Strong vs BTC") || has(it, "Crowded short") }.sortedBy(edge)
            SetupFilter.ALL -> list.sortedByDescending(edge)
        }
        if (shown.isEmpty()) Text("Nothing matches right now.", color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
        shown.forEach { s -> SetupRow(s, chg1h[s.m.marketId], extras[s.m.marketId]?.oi24h, short) { onOpenMarket(s.m.marketId) } }
        Text(
            "β: moves per 1% BTC move · vs BTC: 24h move beyond what β explains · Vol: last 12h vs its week (<0.7 calm, >2 wild) · Volume: last 12h vs average · OI: 24h change",
            color = C.muted, fontSize = 10.sp, lineHeight = 14.sp, modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun SetupRow(s: Setup, chg1h: Double?, oi: Double?, short: Boolean, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(vertical = 6.dp, horizontal = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.m.symbol, color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            s.tags.forEach { (t, col) ->
                Spacer(Modifier.width(5.dp))
                Text(t, color = col, fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(5.dp)).background(col.copy(alpha = 0.14f)).padding(horizontal = 5.dp, vertical = 1.dp))
            }
            Spacer(Modifier.weight(1f))
            Text("1h ", color = C.muted, fontSize = 10.sp)
            Text(fmtPct(chg1h), style = num.copy(fontSize = 12.sp, color = pnlColor(chg1h)))
            Text("  24h ", color = C.muted, fontSize = 10.sp)
            Text(fmtPct(s.chg24), style = num.copy(fontSize = 12.sp, color = pnlColor(s.chg24)))
        }
        // One line of numbers; β is highlighted when it helps the chosen side (high β moves most either way).
        val st = SpanStyle(color = C.muted)
        Text(buildAnnotatedString {
            fun part(label: String, value: String, col: Color) { withStyle(st) { append(label) }; withStyle(SpanStyle(color = col)) { append(value) }; withStyle(st) { append("   ") } }
            part("β ", String.format(Locale.US, "%.2f", s.beta), if (s.beta >= 1.2) (if (short) C.down else C.up) else C.text)
            part("vs BTC ", fmtPct(s.rs24), pnlColor(s.rs24))
            part("Vol ", String.format(Locale.US, "%.1f×", s.volRatio), when { s.volRatio > 2 -> C.down; s.volRatio < 0.7 -> Color(0xFF22D3EE); else -> C.text })
            part("Volume ", String.format(Locale.US, "%.1f×", s.volumeRatio), if (s.volumeRatio > 1.2) C.up else if (s.volumeRatio < 0.8) C.muted else C.text)
            part("OI ", fmtPct(oi), pnlColor(oi))
        }, style = num.copy(fontSize = 11.sp), maxLines = 1, modifier = Modifier.padding(top = 2.dp))
    }
}

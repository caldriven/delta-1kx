package com.alex.mfppro.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.alex.mfppro.data.AssetClasses
import com.alex.mfppro.data.EconEvent
import com.alex.mfppro.data.OSLO
import com.alex.mfppro.data.Repo
import com.alex.mfppro.data.ServerClock
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val IMPACT_HIGH = Color(0xFFEF4444)
private val IMPACT_MED = Color(0xFFF59E0B)

private val hhmm = DateTimeFormatter.ofPattern("HH:mm", Locale.US).withZone(OSLO)
private val dayFmt = DateTimeFormatter.ofPattern("EEE d MMM", Locale.US)

private fun dayOf(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(OSLO).toLocalDate()

/** "1d 4h", "2h 05m", "12m": how far off, coarse enough to sit still in a list. */
private fun fmtAway(ms: Long): String {
    val m = ms / 60_000
    return when {
        ms <= 0 -> "now"
        m >= 1440 -> "${m / 1440}d ${m / 60 % 24}h"
        m >= 60 -> String.format(Locale.US, "%dh %02dm", m / 60, m % 60)
        else -> "${maxOf(1, m)}m"
    }
}

/** The same with seconds once it is under an hour, for the one live countdown on top. */
private fun fmtLive(ms: Long): String =
    if (ms in 1 until 3_600_000) String.format(Locale.US, "%02d:%02d", ms / 60_000, ms / 1000 % 60) else fmtAway(ms)

/** The leading number of a displayed value ("3.2%", "-12.5K", "1,250"), to tell above from below forecast. */
private fun leadNum(s: String?): Double? {
    val t = s?.replace(",", "") ?: return null
    val m = Regex("-?\\d+(\\.\\d+)?").find(t) ?: return null
    val mult = when (t.substring(m.range.last + 1).trim().firstOrNull()?.uppercaseChar()) { 'K' -> 1e3; 'M' -> 1e6; 'B' -> 1e9; 'T' -> 1e12; else -> 1.0 }
    return m.value.toDouble() * mult
}

private sealed interface CalRow {
    class Day(val date: LocalDate, val restricted: Int) : CalRow
    class Ev(val e: EconEvent) : CalRow
    data object Now : CalRow
}

/**
 * Economic calendar: what is released when, how much it matters, and which releases put the
 * funded-account news restriction on. The next restricted release counts down on top; the list
 * below opens at "now" and keeps its place while it refreshes.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CalendarTab(repo: Repo, onOpenMarket: (String) -> Unit) {
    val cal by repo.calendar.collectAsStateWithLifecycle()
    val markets by repo.markets.collectAsStateWithLifecycle()
    val classes by repo.classes.collectAsStateWithLifecycle()
    val acc = rememberTradeAccount(repo)
    // Open positions as (symbol, asset class): what a release covers of your own book.
    val held = acc?.positions?.values.orEmpty().map { p ->
        val m = repo.market(p.marketId)
        (m?.symbol ?: p.symbol) to (m?.let { AssetClasses.classOf(it, classes) } ?: "Other")
    }.distinct()
    // Earnings are asked for per stock, so only for the ones held.
    val stocks = held.filter { it.second == "Stocks" }.map { it.first }.sorted()
    // The repo fetches at most every 5 minutes; this only keeps asking while the tab is open.
    LaunchedEffect(stocks.joinToString(",")) { while (true) { repo.loadCalendar(stocks); delay(60_000) } }

    // The list moves on a slow clock so rows don't recompose every second; only the card on top ticks.
    var now by remember { mutableLongStateOf(ServerClock.now()) }
    LaunchedEffect(Unit) { while (true) { delay(15_000); now = ServerClock.now() } }

    var minRank by remember { mutableIntStateOf(repo.prefs.calImpact) }
    var onlyRestricted by remember { mutableStateOf(repo.prefs.calRestricted) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }

    val today = dayOf(now)
    val todayStart = today.atStartOfDay(OSLO).toInstant().toEpochMilli()
    val shown = remember(cal.events, minRank, onlyRestricted, todayStart) {
        cal.events.filter { e ->
            e.time >= todayStart && (if (onlyRestricted) e.payoutRestricted
            // A restricted release and earnings (never rated) show at every impact level.
            else e.rank >= minRank || e.payoutRestricted || e.scope == "earnings_us")
        }
    }
    val firstAhead = shown.firstOrNull { it.time >= now || it.restrictedAt(now) }
    val rows = remember(shown, firstAhead?.id) {
        val out = ArrayList<CalRow>(shown.size + 16)
        var day: LocalDate? = null
        for (e in shown) {
            val d = dayOf(e.time)
            if (d != day) { day = d; out += CalRow.Day(d, shown.count { it.payoutRestricted && dayOf(it.time) == d }) }
            // The line between what is out and what is still to come, when today has both.
            if (e.id == firstAhead?.id && out.last() is CalRow.Ev) out += CalRow.Now
            out += CalRow.Ev(e)
        }
        out
    }

    val listState = rememberLazyListState()
    // Opens at "now": on first data and whenever the filter changes, never on a refresh.
    LaunchedEffect(rows.isNotEmpty(), minRank, onlyRestricted) {
        val i = rows.indexOfFirst { it is CalRow.Now }.takeIf { it >= 0 }
            ?: rows.indexOfFirst { it is CalRow.Ev && it.e.id == firstAhead?.id }.let { if (it > 0) it - 1 else it }
        if (i > 0) listState.scrollToItem(i)
    }

    Column(Modifier.fillMaxSize().background(C.bg)) {
        NextUp(cal.events, held)
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            for ((label, rank) in listOf("High" to 3, "Med+" to 2, "All" to 0)) {
                Seg(label, !onlyRestricted && minRank == rank, C.accent) { minRank = rank; onlyRestricted = false; repo.prefs.calImpact = rank; repo.prefs.calRestricted = false }
            }
            Seg("Restricted", onlyRestricted, IMPACT_HIGH) { onlyRestricted = !onlyRestricted; repo.prefs.calRestricted = onlyRestricted }
            Spacer(Modifier.weight(1f))
            // Quiet status: the list never blanks while it refreshes.
            val status = when {
                cal.error != null && cal.loadedAt > 0 -> "Stale · retry"
                cal.error != null -> "Retry"
                cal.loadedAt > 0 -> hhmm.format(Instant.ofEpochMilli(cal.loadedAt))
                else -> ""
            }
            Text(status, style = num.copy(fontSize = 10.sp, color = if (cal.error != null) C.accent else C.muted),
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { repo.loadCalendar(stocks, force = true) }.padding(horizontal = 6.dp, vertical = 4.dp))
        }
        when {
            cal.events.isEmpty() -> Text(
                cal.error ?: "Loading the calendar…", color = if (cal.error != null) C.down else C.muted, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
            rows.isEmpty() -> Text(if (onlyRestricted) "No restricted releases ahead" else "Nothing at this impact level", color = C.muted, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
            else -> LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
                for (r in rows) when (r) {
                    is CalRow.Day -> stickyHeader(key = "d" + r.date, contentType = 0) { DayHeader(r, today) }
                    is CalRow.Now -> item(key = "now", contentType = 1) { NowLine() }
                    is CalRow.Ev -> item(key = r.e.id, contentType = 2) {
                        val e = r.e
                        EventRow(e, now, open = openId == e.id,
                            mine = if (e.payoutRestricted) held.filter { e.affects(it.first, it.second) }.map { it.first } else emptyList(),
                            market = e.symbol?.let { s -> markets.firstOrNull { it.symbol.equals(s, true) }?.marketId },
                            onOpenMarket = onOpenMarket) { openId = if (openId == e.id) null else e.id }
                    }
                }
                if (cal.truncated) item(key = "more") { Text("MFP cut this list short: later events are missing.", color = C.muted, fontSize = 11.sp, modifier = Modifier.padding(14.dp)) }
            }
        }
    }
}

/** The restriction that is on now, else the next one, with the only per-second clock on the screen. */
@Composable
private fun NextUp(events: List<EconEvent>, held: List<Pair<String, String>>) {
    var now by remember { mutableLongStateOf(ServerClock.now()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = ServerClock.now() } }
    val live = events.filter { it.restrictedAt(now) }.minByOrNull { it.end }
    val e = live ?: events.firstOrNull { it.payoutRestricted && it.start > now }
    if (e == null) {
        if (events.isNotEmpty()) Text("No restricted releases in the calendar.", color = C.muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
        return
    }
    val on = live != null
    val tint = if (on) IMPACT_HIGH else C.accent
    val mine = held.filter { e.affects(it.first, it.second) }.map { it.first }
    Column(
        Modifier.padding(horizontal = 10.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(if (on) IMPACT_HIGH.copy(alpha = 0.12f) else C.panel)
            .border(1.dp, tint.copy(alpha = if (on) 0.6f else 0.25f), RoundedCornerShape(14.dp)).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Lock, null, tint = tint, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
            Text(if (on) "News restriction on" else "Next news restriction", color = tint, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text(if (on) "ends in" else "starts in", color = C.muted, fontSize = 10.sp)
        }
        Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(e.title, color = C.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(end = 10.dp))
            Text(fmtLive((if (on) e.end else e.start) - now), style = num.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold, color = tint))
        }
        // What is blocked right now, or when the release itself is.
        val line = when {
            on && e.exact && now >= e.fullBlockFrom -> "All manual trades blocked until ${hhmm.format(Instant.ofEpochMilli(e.end))}"
            on && e.exact -> "No opening, adding or reversing · all manual trades blocked in ${fmtLive(e.fullBlockFrom - now)}"
            on -> "Restricted until ${whenText(e.end, now)}"
            e.exact -> "Release ${whenText(e.time, now)} · restricted ${hhmm.format(Instant.ofEpochMilli(e.start))}–${hhmm.format(Instant.ofEpochMilli(e.end))}"
            else -> "Restricted ${whenText(e.start, now)}–${hhmm.format(Instant.ofEpochMilli(e.end))}"
        }
        Text(line, color = C.text.copy(alpha = 0.85f), fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
        Text(
            e.covers + if (mine.isNotEmpty()) " · covers your " + mine.joinToString(", ") else "",
            color = if (mine.isNotEmpty()) tint else C.muted, fontSize = 11.sp, fontWeight = if (mine.isNotEmpty()) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/** "14:30" today, "Wed 14:30" on another day. */
private fun whenText(ms: Long, now: Long): String {
    val d = dayOf(ms)
    val t = hhmm.format(Instant.ofEpochMilli(ms))
    return if (d == dayOf(now)) t else DateTimeFormatter.ofPattern("EEE", Locale.US).format(d) + " " + t
}

@Composable
private fun DayHeader(r: CalRow.Day, today: LocalDate) {
    Row(Modifier.fillMaxWidth().background(C.bg).padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val name = when (r.date) { today -> "Today"; today.plusDays(1) -> "Tomorrow"; else -> null }
        Text(name ?: dayFmt.format(r.date), color = C.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        if (name != null) Text("  " + dayFmt.format(r.date), color = C.muted, fontSize = 11.sp)
        Spacer(Modifier.weight(1f))
        if (r.restricted > 0) {
            Icon(Icons.Filled.Lock, null, tint = IMPACT_HIGH, modifier = Modifier.size(11.dp))
            Text(" ${r.restricted} restricted", color = IMPACT_HIGH, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun NowLine() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("now", color = C.accent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        Box(Modifier.padding(start = 6.dp).weight(1f).height(1.dp).background(C.accent.copy(alpha = 0.6f)))
    }
}

/** Three rising bars, filled up to the impact. */
@Composable
private fun ImpactBars(rank: Int) {
    val col = when (rank) { 3 -> IMPACT_HIGH; 2 -> IMPACT_MED; else -> C.muted }
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
        for (i in 1..3) Box(Modifier.width(3.dp).height((3 + i * 3).dp).clip(RoundedCornerShape(1.dp)).background(if (rank >= i) col else C.line))
    }
}

@Composable
private fun EventRow(e: EconEvent, now: Long, open: Boolean, mine: List<String>, market: String?, onOpenMarket: (String) -> Unit, onClick: () -> Unit) {
    val live = e.restrictedAt(now)
    val past = e.time < now && !live
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).background(if (live) IMPACT_HIGH.copy(alpha = 0.08f) else Color.Transparent)
        .padding(horizontal = 14.dp, vertical = 7.dp).alpha(if (past) 0.55f else 1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Time: exact, or the session an earnings report lands in.
            Column(Modifier.width(52.dp)) {
                Text(when (e.precision) { "before_market" -> "Pre-mkt"; "after_market" -> "After"; "date_only" -> "All day"; else -> hhmm.format(Instant.ofEpochMilli(e.time)) },
                    style = num.copy(fontSize = 12.sp, color = C.text), maxLines = 1)
                Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.Bottom) {
                    ImpactBars(e.rank)
                    (e.currency ?: e.symbol)?.let { Text(" " + it.take(5), color = C.muted, fontSize = 9.sp, maxLines = 1) }
                }
            }
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (e.payoutRestricted) Icon(Icons.Filled.Lock, "Restricted", tint = IMPACT_HIGH, modifier = Modifier.padding(end = 4.dp).size(12.dp))
                    Text(e.title, color = C.text, fontSize = 13.sp, fontWeight = if (e.rank == 3 || e.payoutRestricted) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = if (open) 3 else 1, overflow = TextOverflow.Ellipsis)
                }
                if (e.actual != null || e.forecast != null || e.previous != null) Row(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    e.actual?.let { a ->
                        // Above or below forecast, not good or bad: that depends on the release.
                        val diff = leadNum(a)?.let { x -> leadNum(e.forecast)?.let { f -> x.compareTo(f) } } ?: 0
                        Value("Act", a + when { diff > 0 -> " ▲"; diff < 0 -> " ▼"; else -> "" }, C.text, bold = true)
                    }
                    e.forecast?.let { Value("Fcst", it, C.text.copy(alpha = 0.8f)) }
                    e.previous?.let { Value("Prev", it, C.muted) }
                }
                if (mine.isNotEmpty()) Text("Covers your " + mine.joinToString(", "), color = IMPACT_HIGH, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // How far off, for the next day or so; further out the day header says enough.
            val away = e.time - now
            if (live) Text("on", color = IMPACT_HIGH, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            else if (away in 1..36 * 3_600_000L) Text(fmtAway(away), style = num.copy(fontSize = 11.sp, color = if (away < 3_600_000 && e.rank == 3) IMPACT_HIGH else C.muted))
        }
        AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column(Modifier.padding(start = 52.dp, top = 6.dp)) {
                val s = hhmm.format(Instant.ofEpochMilli(e.start)); val end = hhmm.format(Instant.ofEpochMilli(e.end))
                if (e.payoutRestricted) {
                    val full = hhmm.format(Instant.ofEpochMilli(e.fullBlockFrom))
                    Detail("Funded accounts", if (e.exact && e.fullBlockFrom > e.start) "No opening, adding or reversing $s–$full\nAll manual trades blocked $full–$end" else "News restriction $s–$end")
                } else Detail("Funded accounts", "No news restriction")
                Detail("Covers", e.covers)
                Detail("Source", if (e.source == "admin") "Scheduled by MyFundedPerps" else e.source)
                if (market != null) Text("Open ${e.symbol} chart ›", color = C.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 4.dp).clip(RoundedCornerShape(6.dp)).clickable { onOpenMarket(market) }.padding(vertical = 4.dp))
            }
        }
    }
}

@Composable
private fun Value(label: String, value: String, color: Color, bold: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$label ", color = C.muted, fontSize = 10.sp)
        Text(value, style = num.copy(fontSize = 11.sp, color = color, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal), maxLines = 1)
    }
}

@Composable
private fun Detail(label: String, value: String) {
    Row(Modifier.padding(vertical = 1.dp)) {
        Text(label, color = C.muted, fontSize = 11.sp, modifier = Modifier.width(104.dp))
        Text(value, color = C.text, fontSize = 11.sp, lineHeight = 15.sp)
    }
}

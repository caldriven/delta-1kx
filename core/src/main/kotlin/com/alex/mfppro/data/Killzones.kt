package com.alex.mfppro.data

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.IsoFields

/**
 * Trading sessions, ICT killzones and period opens, in each city's own time (so daylight saving is
 * right on both sides of the Atlantic).
 *
 * Colour language shared by both apps: cool colours are TIME (sessions and killzones), warm colours
 * are PRICE (opens and the previous day's range).
 */
object Killzones {
    val NY: ZoneId = ZoneId.of("America/New_York")
    val LONDON: ZoneId = ZoneId.of("Europe/London")
    val TOKYO: ZoneId = ZoneId.of("Asia/Tokyo")

    /** A daily window [startMin, endMin) in [zone] (end may pass midnight). [weekdays]: Mon–Fri only. */
    data class Window(val id: String, val name: String, val short: String, val zone: ZoneId, val startMin: Int, val endMin: Int, val weekdays: Boolean, val rgb: Long,
                      /** Name on the session high/low lines ("Asia H"). */ val tag: String = short) {
        val lengthMin get() = ((endMin - startMin) + 1440) % 1440 + if (endMin == startMin) 1440 else 0
    }

    val KILLZONES = listOf(
        Window("asia", "Asia killzone", "Asia KZ", NY, 20 * 60, 0, weekdays = false, rgb = 0xFF7986CB, tag = "Asia"),
        Window("london", "London killzone", "London KZ", LONDON, 7 * 60, 10 * 60, weekdays = false, rgb = 0xFF4FC3F7, tag = "LDN KZ"),
        Window("nyam", "New York AM killzone", "NY AM KZ", NY, 7 * 60, 10 * 60, weekdays = false, rgb = 0xFF4DB6AC, tag = "NY AM"),
        Window("ldnclose", "London close killzone", "LDN close KZ", NY, 10 * 60, 12 * 60, weekdays = false, rgb = 0xFFAED581, tag = "LDN close"),
    )
    val MARKETS = listOf(
        Window("tokyo", "Tokyo", "Tokyo", TOKYO, 9 * 60, 15 * 60, weekdays = true, rgb = 0xFF7986CB),
        Window("londonmkt", "London", "London", LONDON, 8 * 60, 16 * 60 + 30, weekdays = true, rgb = 0xFF4FC3F7),
        Window("nymkt", "New York", "New York", NY, 9 * 60 + 30, 16 * 60, weekdays = true, rgb = 0xFF4DB6AC, tag = "NY"),
    )

    /**
     * How the session overlays look, shared by both apps. Defaults draw what the chart always drew:
     * every window, as strips, named, and no session highs and lows.
     * - [off]: ids of the windows switched off one by one.
     * - [band]: a faint band down the whole chart instead of the thin strip.
     * - [liqs]: each finished session's high and low, running on until price trades through them.
     *   [liqSource] "kz" (killzones), "mkt" (market hours) or "both"; [liqKeep] sessions back per window;
     *   [liqTaken] keeps lines already taken, faint, ending where they were taken.
     */
    data class Settings(
        val off: Set<String> = emptySet(),
        val band: Boolean = false,
        val labels: Boolean = true,
        val liqs: Boolean = false,
        val liqSource: String = "kz",
        val liqKeep: Int = 2,
        val liqTaken: Boolean = false,
    ) {
        fun on(w: Window) = w.id !in off
        val liqWindows: List<Window>
            get() = when (liqSource) { "mkt" -> MARKETS; "both" -> KILLZONES + MARKETS; else -> KILLZONES }.filter(::on)
    }

    /**
     * A session's high or low: set by the window that ran [start] to [formed], it stands from [formed] until
     * [end], the open of the bar that traded through it ([taken]) or, untaken, the newest bar.
     */
    data class SessionLiq(val window: Window, val high: Boolean, val price: Double, val start: Long, val formed: Long, val end: Long, val taken: Boolean) {
        val label get() = window.tag + if (high) " H" else " L"
    }

    /**
     * Highs and lows of the last [keep] finished occurrences of each of [windows] in [bars] (intraday,
     * oldest first). A window the bars only partly cover (history starting inside it) is skipped, and so
     * is the one still running: its high and low aren't set yet.
     */
    fun sessionLiqs(bars: List<Candle>, windows: List<Window>, keep: Int = 2): List<SessionLiq> {
        if (bars.size < 2 || keep <= 0) return emptyList()
        val step = bars[1].openTime - bars[0].openTime
        if (step <= 0 || step > 3_600_000L) return emptyList()
        val out = ArrayList<SessionLiq>()
        for (w in windows) {
            val len = w.lengthMin * 60_000L
            // Bars of each occurrence, by its start; the middle of the bar decides, as on the chart.
            val occ = LinkedHashMap<Long, IntRange>()
            for (i in bars.indices) {
                val mid = bars[i].openTime + step / 2
                if (progress(w, mid) == null) continue
                val st = startOf(w, mid)
                occ[st] = occ[st]?.let { it.first..i } ?: i..i
            }
            val done = occ.filter { (st, r) ->
                bars[r.first].openTime < st + step &&             // covered from its start
                    bars[r.last].openTime + step >= st + len &&   // and to its end
                    r.last < bars.size - 1                        // with a bar after it: finished
            }.entries.toList().takeLast(keep)
            for ((st, r) in done) {
                val hi = (r).maxOf { bars[it].h }; val lo = (r).minOf { bars[it].l }
                val formed = bars[r.last].openTime + step
                for ((high, px) in listOf(true to hi, false to lo)) {
                    var end = bars.last().openTime; var taken = false
                    for (j in r.last + 1 until bars.size) {
                        if (if (high) bars[j].h > px else bars[j].l < px) { end = bars[j].openTime; taken = true; break }
                    }
                    out += SessionLiq(w, high, px, st, formed, end, taken)
                }
            }
        }
        return out
    }

    /** Start of the occurrence of [w] that contains [t] or began most recently before it. */
    fun startOf(w: Window, t: Long): Long {
        val z = Instant.ofEpochMilli(t).atZone(w.zone)
        var st = z.toLocalDate().atStartOfDay(w.zone).plusMinutes(w.startMin.toLong())
        if (st.toInstant().toEpochMilli() > t) st = st.minusDays(1)
        return st.toInstant().toEpochMilli()
    }

    private fun weekend(t: Long, zone: ZoneId) = Instant.ofEpochMilli(t).atZone(zone).dayOfWeek.let { it == DayOfWeek.SATURDAY || it == DayOfWeek.SUNDAY }

    /** 0..1 through the window at [t], or null outside it. */
    fun progress(w: Window, t: Long): Double? {
        val st = startOf(w, t)
        val len = w.lengthMin * 60_000L
        if (t >= st + len) return null
        if (w.weekdays && weekend(st, w.zone)) return null
        return (t - st).toDouble() / len
    }

    /** The window now running, or the next one: (start, end, running). */
    data class Next(val window: Window, val start: Long, val end: Long, val running: Boolean) {
        fun msToEvent(now: Long) = if (running) end - now else start - now
    }

    fun next(w: Window, now: Long): Next {
        val len = w.lengthMin * 60_000L
        var st = startOf(w, now)
        if (now >= st + len || (w.weekdays && weekend(st, w.zone))) {
            st = Instant.ofEpochMilli(st).atZone(w.zone).plusDays(1).toInstant().toEpochMilli()
            var guard = 0
            while (w.weekdays && weekend(st, w.zone) && guard++ < 7) st = Instant.ofEpochMilli(st).atZone(w.zone).plusDays(1).toInstant().toEpochMilli()
        }
        return Next(w, st, st + len, now in st until st + len)
    }

    // ---- price levels ------------------------------------------------------------------------

    enum class Kind(val short: String, val rgb: Long) {
        DAY("D open", 0xFFFFCA28), WEEK("W open", 0xFFFF8A65), MONTH("M open", 0xFFF06292),
        NY_MIDNIGHT("NY mid", 0xFFBA68C8), PDH("PDH", 0xFF9E9E9E), PDL("PDL", 0xFF9E9E9E),
    }

    /** A level living from [start] to [end] (the end of its period; the current one runs to now). */
    data class Level(val kind: Kind, val price: Double, val start: Long, val end: Long, val current: Boolean)

    /**
     * Daily, weekly and monthly opens (midnight in [tz]), the New York midnight open, and the previous
     * day's high and low, for every period the bars cover. [days] (daily candles) fills in weekly and
     * monthly opens that began before the first intraday bar.
     */
    fun levels(bars: List<Candle>, days: List<Candle> = emptyList(), tz: ZoneId = ZoneOffset.UTC, now: Long = System.currentTimeMillis()): List<Level> {
        if (bars.isEmpty()) return emptyList()
        val out = ArrayList<Level>()
        fun periods(kind: Kind, zone: ZoneId, key: (LocalDate) -> Long) {
            var cur: Long? = null; var open = 0.0; var start = 0L
            for (b in bars) {
                val k = key(Instant.ofEpochMilli(b.openTime).atZone(zone).toLocalDate())
                if (k != cur) {
                    if (cur != null) out += Level(kind, open, start, b.openTime, false)
                    cur = k; open = b.o; start = b.openTime
                }
            }
            if (cur != null) out += Level(kind, open, start, now, true)
        }
        periods(Kind.DAY, tz) { it.toEpochDay() }
        periods(Kind.NY_MIDNIGHT, NY) { it.toEpochDay() }
        periods(Kind.WEEK, tz) { it.get(IsoFields.WEEK_BASED_YEAR) * 100L + it.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) }
        periods(Kind.MONTH, tz) { it.year * 100L + it.monthValue }
        // The first week and month usually began before the bars: take their real open from the dailies.
        for (kind in listOf(Kind.WEEK, Kind.MONTH)) {
            val first = out.firstOrNull { it.kind == kind } ?: continue
            val d0 = Instant.ofEpochMilli(first.start).atZone(tz).toLocalDate()
            val pStart = (if (kind == Kind.WEEK) d0.with(DayOfWeek.MONDAY) else d0.withDayOfMonth(1)).atStartOfDay(tz).toInstant().toEpochMilli()
            val real = days.firstOrNull { it.openTime >= pStart }?.takeIf { it.openTime <= first.start }?.o
            if (real != null) out[out.indexOf(first)] = first.copy(price = real)
        }
        // Previous day high/low, drawn across the day that follows it.
        val byDay = bars.groupBy { Instant.ofEpochMilli(it.openTime).atZone(tz).toLocalDate().toEpochDay() }.toSortedMap()
        val keys = byDay.keys.toList()
        for (i in 1 until keys.size) {
            val prev = byDay.getValue(keys[i - 1]); val day = byDay.getValue(keys[i])
            // A partial first day (history starting mid-day) would give a false range.
            if (i == 1 && prev.first().openTime > LocalDate.ofEpochDay(keys[0]).atStartOfDay(tz).toInstant().toEpochMilli() + 3_600_000) continue
            val start = day.first().openTime
            val end = if (i == keys.size - 1) now else byDay.getValue(keys[i + 1]).first().openTime
            val cur = i == keys.size - 1
            out += Level(Kind.PDH, prev.maxOf { it.h }, start, end, cur)
            out += Level(Kind.PDL, prev.minOf { it.l }, start, end, cur)
        }
        return out
    }

    /** The current level of each kind, nearest to [price] first: the "levels" readout. */
    fun nearest(levels: List<Level>, price: Double): List<Level> =
        levels.filter { it.current }.sortedBy { kotlin.math.abs(it.price - price) }
}

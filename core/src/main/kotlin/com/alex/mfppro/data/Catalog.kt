package com.alex.mfppro.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

private const val ASSETS_URL = "https://docs.myfundedperpetuals.com/guides/tradable-assets.md"

/**
 * Asset classes for each symbol. The API has no category field, so this
 * parses MFP's own "Tradable Assets" page, which groups every market under
 * "## Crypto", "## Stocks", "## Indices" and so on.
 */
object AssetClasses {
    suspend fun load(http: OkHttpClient): Map<String, String> = withContext(Dispatchers.IO) {
        val text = http.newCall(Request.Builder().url(ASSETS_URL).build()).execute().use { it.body?.string().orEmpty() }
        parse(text)
    }

    fun parse(md: String): Map<String, String> {
        val out = HashMap<String, String>()
        var current: String? = null
        for (line in md.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("## ")) { current = t.removePrefix("## ").trim(); continue }
            val cls = current ?: continue
            if (!t.startsWith("|") || t.startsWith("| -") || t.startsWith("| Market")) continue
            val cells = t.trim('|').split('|').map { it.trim() }
            if (cells.size >= 2 && cells[1].isNotEmpty()) out[cells[1].uppercase()] = cls
        }
        return out
    }

    fun encode(m: Map<String, String>) = m.entries.joinToString(";") { "${it.key}=${it.value}" }
    fun decode(s: String) = s.split(';').mapNotNull { it.split('=').takeIf { p -> p.size == 2 }?.let { p -> p[0] to p[1] } }.toMap()

    // Known indices and commodities, whatever section MFP's page lists them under.
    private val fixed = mapOf(
        "NAS100" to "Indices", "XYZ100" to "Indices", "SP500" to "Indices", "US500" to "Indices", "US30" to "Indices",
        "JP225" to "Indices", "GER40" to "Indices", "DE40" to "Indices", "UK100" to "Indices", "HK50" to "Indices", "US2000" to "Indices",
        "XAU" to "Commodities", "XAG" to "Commodities", "XPT" to "Commodities", "XPD" to "Commodities", "PLATINUM" to "Commodities",
        "PALLADIUM" to "Commodities", "COPPER" to "Commodities", "CL" to "Commodities", "BRENTOIL" to "Commodities", "NATGAS" to "Commodities",
    )

    fun classOf(m: Market, classes: Map<String, String>) =
        fixed[m.symbol.uppercase()] ?: classes[m.symbol.uppercase()] ?: if (m.provider == "veranta") "Forex" else "Other"
}

object Logos {
    /** A drawn badge for markets with no logo image: commodities, indices. */
    data class Tile(val text: String, val bg: Long, val fg: Long = 0xFFFFFFFF)

    private val tiles = mapOf(
        "XAU" to Tile("Au", 0xFFD4AF37, 0xFF1A1300), "XAG" to Tile("Ag", 0xFFC9CED6, 0xFF15191E),
        "XPT" to Tile("Pt", 0xFF8FA3B8), "PLATINUM" to Tile("Pt", 0xFF8FA3B8),
        "XPD" to Tile("Pd", 0xFF7E8A99), "PALLADIUM" to Tile("Pd", 0xFF7E8A99),
        "COPPER" to Tile("Cu", 0xFFB87333), "CL" to Tile("WTI", 0xFF2A2F36), "BRENTOIL" to Tile("BRN", 0xFF2A2F36),
        "NATGAS" to Tile("Gas", 0xFF2563EB),
        "NAS100" to Tile("NDX", 0xFF0EA5E9), "XYZ100" to Tile("NDX", 0xFF0EA5E9), "SP500" to Tile("SPX", 0xFFDC2626),
        "US30" to Tile("DJI", 0xFF1D4ED8), "JP225" to Tile("225", 0xFFBE123C),
    )
    private val flags = mapOf("AUD" to "au", "EUR" to "eu", "GBP" to "gb", "JPY" to "jp", "USDCAD" to "ca", "USDCHF" to "ch")
    private val stockAlias = mapOf("SAMSUNG" to "005930.KS", "SKHYNIX" to "000660.KS")

    fun tile(symbol: String): Tile? = tiles[symbol.uppercase()]

    /** Ticker logo: Binance's asset icons for crypto, FMP's for stocks and ETFs, flags for FX; null means draw a letter. */
    fun ticker(symbol: String, cls: String): String? {
        val s = symbol.uppercase().removePrefix("1000").removePrefix("1M")
        flags[s]?.let { return "https://flagcdn.com/w80/$it.png" }
        return when (cls) {
            "Crypto" -> "https://bin.bnbstatic.com/static/assets/logos/$s.png"
            "Stocks", "Indices" -> "https://financialmodelingprep.com/image-stock/${stockAlias[s] ?: s}.png"
            else -> null
        }
    }

    private val domains = mapOf(
        "binance" to "https://www.binance.com",
        "bybit" to "https://www.bybit.com",
        "hyperliquid" to "https://app.hyperliquid.xyz",
        "ostium" to "https://www.ostium.com",
        "okx" to "https://www.okx.com",
    )

    fun exchange(provider: String): String? = domains[provider]?.let {
        "https://t1.gstatic.com/faviconV2?client=SOCIAL&type=FAVICON&fallback_opts=TYPE,SIZE,URL&url=$it&size=64"
    }
}

/**
 * Slower-moving overview numbers: 7-day price change (from a saved reference and the live price, worked
 * out again on every 1h pass), 24h OI change, and today's open.
 */
data class MarketExtra(val week: Double? = null, val oi24h: Double? = null, val dayOpen: Double? = null)

/**
 * What the overview needs to show figures straight after a restart, one compact string in [Prefs.overviewCache]:
 * per market the 7-day reference price, the last 24h OI change, and the last [BARS] hourly bars (open time,
 * open, close: enough for the 1h and 4h change). Header "o1|<save minute>", then one line per market:
 * "id|<min back>:<ref>|<min back>:<oi>|<bars>", bars oldest first as "<hours>:<open>:<close>" joined by ','
 * (hours: back from the save hour for the first, since the bar before for the rest, left out when 1; the
 * open left out when it equals the close before). Prices to 7 significant digits.
 */
object OverviewCache {
    const val BARS = 6
    private const val HOUR = 3_600_000L
    class Entry(val weekRef: Pair<Long, Double>? = null, val oi: Pair<Long, Double>? = null, val bars: List<Candle> = emptyList())

    private fun num(v: Double, sig: Int = 7) =
        java.math.BigDecimal(v).round(java.math.MathContext(sig)).stripTrailingZeros().toPlainString()

    fun encode(entries: Map<String, Entry>, now: Long): String {
        val min = now / 60_000
        val hour = now / HOUR
        val sb = StringBuilder("o1|$min")
        for ((id, e) in entries) {
            val ref = e.weekRef?.takeIf { it.second > 0 && it.second.isFinite() }?.let { "${maxOf(0, min - it.first / 60_000)}:${num(it.second)}" } ?: ""
            val oi = e.oi?.takeIf { it.second.isFinite() }?.let { "${maxOf(0, min - it.first / 60_000)}:${num(it.second, 5)}" } ?: ""
            var prevHour = 0L; var prevC: String? = null
            val bars = e.bars.filter { it.o > 0 && it.c > 0 && it.o.isFinite() && it.c.isFinite() }.joinToString(",") { b ->
                val h = b.openTime / HOUR
                val gap = if (prevC == null) (hour - h).toString() else (h - prevHour).let { if (it == 1L) "" else it.toString() }
                val o = num(b.o); val c = num(b.c)
                prevHour = h
                ("$gap:${if (o == prevC) "" else o}:$c").also { prevC = c }
            }
            if (ref.isEmpty() && oi.isEmpty() && bars.isEmpty()) continue
            sb.append('\n').append(id).append('|').append(ref).append('|').append(oi).append('|').append(bars)
        }
        return sb.toString()
    }

    /** Unreadable lines are skipped; a string in an unknown format gives nothing. */
    fun decode(s: String): Map<String, Entry> {
        val lines = s.split('\n')
        val head = lines.firstOrNull()?.split('|') ?: return emptyMap()
        if (head.size != 2 || head[0] != "o1") return emptyMap()
        val min = head[1].toLongOrNull() ?: return emptyMap()
        val hour = min * 60_000 / HOUR
        fun timed(f: String): Pair<Long, Double>? {
            val p = f.split(':').takeIf { it.size == 2 } ?: return null
            val back = p[0].toLongOrNull() ?: return null
            return (min - back) * 60_000 to (p[1].toDoubleOrNull() ?: return null)
        }
        val out = HashMap<String, Entry>()
        for (l in lines.drop(1)) {
            val p = l.split('|').takeIf { it.size >= 4 } ?: continue
            val id = p.dropLast(3).joinToString("|")
            val (r, o, b) = p.takeLast(3)
            val bars = ArrayList<Candle>()
            var h = 0L; var prevC = 0.0
            val ok = b.isEmpty() || b.split(',').all { t ->
                val q = t.split(':').takeIf { it.size == 3 } ?: return@all false
                h = if (bars.isEmpty()) hour - (q[0].toLongOrNull() ?: return@all false) else h + (if (q[0].isEmpty()) 1L else q[0].toLongOrNull() ?: return@all false)
                val c = q[2].toDoubleOrNull() ?: return@all false
                val op = if (q[1].isEmpty()) prevC else q[1].toDoubleOrNull() ?: return@all false
                bars += Candle(h * HOUR, op, maxOf(op, c), minOf(op, c), c, 0.0)
                prevC = c
                true
            }
            out[id] = Entry(if (r.isEmpty()) null else timed(r), if (o.isEmpty()) null else timed(o), if (ok) bars else emptyList())
        }
        return out
    }

    /**
     * The 7-day reference from hourly bars: the close of the last bar opened at or before [now] - 7 days; bars that
     * don't reach back that far give the first bar's open (only meaningful for a full answer: a young market).
     */
    fun weekRef(bars: List<Candle>, now: Long): Double? {
        val t = now - 7 * 24 * HOUR
        return (bars.lastOrNull { it.openTime <= t }?.c ?: bars.firstOrNull()?.o)?.takeIf { it > 0 }
    }

    /** As [weekRef], but null unless the bars reach back to [now] - 7 days. */
    fun weekRefCovered(bars: List<Candle>, now: Long): Double? =
        if ((bars.firstOrNull()?.openTime ?: Long.MAX_VALUE) <= now - 7 * 24 * HOUR) weekRef(bars, now) else null
}

/**
 * MFP's clock, from the market stream's ping replies, so day boundaries don't depend on the
 * phone's clock. The day-open time zone, if any, is applied in [Opens].
 */
object ServerClock {
    @Volatile var offset = 0L
    fun now() = System.currentTimeMillis() + offset
    /** Milliseconds until the next 00:00 UTC. */
    fun untilUtcMidnight() = 86_400_000L - Math.floorMod(now(), 86_400_000L)
}

/**
 * Session boundaries for the daily / weekly / monthly opens. By default 00:00 UTC (what the
 * venues' daily candles use). [configure] moves the open to an hour in a time zone, e.g. 00:00
 * Europe/Oslo (UTC+1 in winter, UTC+2 in summer) or 17:00 New York, with summer time handled
 * by the zone. Every MFP venue's daily candle opens at 00:00 UTC (checked for Binance, Bybit,
 * Hyperliquid, Veranta and Ostium), so off UTC midnight the opens come from 1h candles.
 * Times follow [ServerClock], not the phone's clock.
 */
object Opens {
    private val UTC: java.time.ZoneId = java.time.ZoneOffset.UTC
    @Volatile private var zone: java.time.ZoneId = UTC
    @Volatile private var hour = 0

    /** Set from Settings; [zoneId] is an IANA zone ("UTC", "Europe/Oslo", "America/New_York"). */
    fun configure(zoneId: String, openHour: Int) {
        zone = runCatching { java.time.ZoneId.of(zoneId) }.getOrDefault(UTC)
        hour = openHour.coerceIn(0, 23)
    }
    /** True when the open isn't 00:00 UTC and needs hourly candles. */
    val custom get() = !(hour == 0 && (zone == UTC || zone.id == "UTC" || zone.id == "Z"))
    /** Changes whenever the setting does; key effects on it. */
    val key get() = "${zone.id}|$hour"

    /** An open at or after noon starts the next day's session (17:00 New York opens Monday on Sunday). */
    private fun lead() = if (hour >= 12) 1L else 0L
    private fun startOf(tradeDate: java.time.LocalDate) =
        tradeDate.minusDays(lead()).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    /** The session (trade date) running now. */
    private fun tradeDate(now: Long = ServerClock.now()): java.time.LocalDate {
        val local = java.time.Instant.ofEpochMilli(now).atZone(zone)
        val d = local.toLocalDate().plusDays(lead())
        return if (now >= startOf(d)) d else d.minusDays(1)
    }
    fun dayStart() = startOf(tradeDate())
    fun weekStart() = startOf(tradeDate().with(java.time.DayOfWeek.MONDAY))
    fun monthStart() = startOf(tradeDate().withDayOfMonth(1))
    /** Milliseconds until the next daily open (00:00 UTC unless set otherwise). */
    fun untilNextDay(): Long = startOf(tradeDate().plusDays(1)) - ServerClock.now()

    /** Open of the first candle at or after [t]; markets closed at the boundary use the next session. */
    fun openAt(days: List<Candle>, t: Long): Double? = days.firstOrNull { it.openTime >= t }?.o

    /**
     * Today's open, or the last close when today's session hasn't printed yet. With a custom
     * open time it comes from [hours] (1h candles); without them it falls back to the UTC day.
     */
    fun dayOpen(days: List<Candle>, hours: List<Candle>? = null): Double? =
        if (custom && !hours.isNullOrEmpty()) openAt(hours, dayStart()) ?: hours.lastOrNull()?.c
        else openAt(days, dayStart()) ?: days.lastOrNull()?.c

    /** Week / month open: from 1h candles when they reach back far enough, else the daily candle. */
    fun openAt(days: List<Candle>, hours: List<Candle>?, t: Long): Double? =
        if (custom && hours != null && (hours.firstOrNull()?.openTime ?: Long.MAX_VALUE) <= t) openAt(hours, t) else openAt(days, t)

    /** Classic floor pivots: P from the last full period's high, low and close, three levels each side. */
    data class Pivots(val p: Double, val r1: Double, val r2: Double, val r3: Double, val s1: Double, val s2: Double, val s3: Double)

    /** Pivots from the last completed day (in the chosen session time, from [hours] when set), or week. Null without data. */
    fun pivots(days: List<Candle>, weekly: Boolean, hours: List<Candle>? = null): Pivots? {
        val end = if (weekly) weekStart() else dayStart()
        // The previous session by the calendar: 23 or 25 hours on a summer-time change in a custom zone.
        val start = if (weekly) startOf(tradeDate().with(java.time.DayOfWeek.MONDAY).minusWeeks(1)) else startOf(tradeDate().minusDays(1))
        if (custom && !weekly && hours != null) {
            val bars = hours.filter { it.openTime in start until end }
            if (bars.isNotEmpty()) {
                val h = bars.maxOf { it.h }; val l = bars.minOf { it.l }; val c = bars.last().c
                val p = (h + l + c) / 3
                return Pivots(p, 2 * p - l, p + (h - l), h + 2 * (p - l), 2 * p - h, p - (h - l), l - 2 * (h - p))
            }
        }
        // Markets shut at the boundary (weekends for stocks): fall back to the latest full period seen.
        val bars = days.filter { it.openTime in start until end }.ifEmpty {
            days.filter { it.openTime < end }.let { if (weekly) it.takeLast(5) else it.takeLast(1) }
        }
        if (bars.isEmpty()) return null
        val h = bars.maxOf { it.h }; val l = bars.minOf { it.l }; val c = bars.last().c
        val p = (h + l + c) / 3
        return Pivots(p, 2 * p - l, p + (h - l), h + 2 * (p - l), 2 * p - h, p - (h - l), l - 2 * (h - p))
    }
}

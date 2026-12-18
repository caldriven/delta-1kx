package com.alex.mfppro.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/** Which venue's open interest to show. Never mixed unless [BOTH] (summed) or [COMPARE] (side by side) is picked. */
enum class OiVenue(val label: String) { BINANCE("Binance"), BYBIT("Bybit"), BOTH("Both"), COMPARE("Compare") }

/** Bar length, in each venue's own spelling. Binance keeps OI history for 30 days, Bybit longer. */
enum class OiTf(val label: String, val ms: Long, val binance: String, val bybitOi: String, val bybitKline: String) {
    M5("5m", 300_000, "5m", "5min", "5"),
    M15("15m", 900_000, "15m", "15min", "15"),
    H1("1h", 3_600_000, "1h", "1h", "60"),
    H4("4h", 14_400_000, "4h", "4h", "240"),
    D1("1d", 86_400_000, "1d", "1d", "D"),
}

/**
 * One bar of one venue: its own price candle and volume (USD), and its open interest (USD) at the bar's close.
 * [oi] is null where the venue's OI history doesn't reach back that far.
 */
data class OiBar(val time: Long, val o: Double, val h: Double, val l: Double, val c: Double, val volUsd: Double, val oi: Double?)

/**
 * Price, volume and open interest bars straight from Binance or Bybit USDT perpetuals, for the OI view.
 * A market from another venue (Hyperliquid BTC) is looked up by its symbol (BTCUSDT); stocks, FX and
 * Hyperliquid-only listings have no twin there and come back empty.
 */
class OiBarsApi(private val http: OkHttpClient) {

    /**
     * Where bars are kept between refreshes and app starts (the platform sets it; null = memory only).
     * Each refresh then asks the venue only for the bars since the last one kept, plus the last two again
     * (the forming bar, and the one before whose OI lands just after it closes).
     */
    @Volatile var dir: java.io.File? = null

    fun pair(symbol: String) = symbol.uppercase().removeSuffix("USDT").removeSuffix("-PERP") + "USDT"

    private val mem = HashMap<String, List<OiBar>>()

    suspend fun load(venue: OiVenue, symbol: String, tf: OiTf, limit: Int = 200): List<OiBar> {
        val v = if (venue == OiVenue.BYBIT) OiVenue.BYBIT else OiVenue.BINANCE
        val p = pair(symbol)
        val key = "${v.name}-$p-${tf.name}"
        val kept = synchronized(mem) { mem[key] } ?: withContext(Dispatchers.IO) { OiBarFile.read(fileOf(key)) }
        val now = System.currentTimeMillis()
        val last = kept.lastOrNull()?.time
        // Bars missing since the last one kept, plus the last two again; everything when nothing usable is kept.
        val n = if (last == null) limit else (((now - last) / tf.ms).toInt() + 2).coerceIn(2, limit)
        val fresh = if (v == OiVenue.BYBIT) bybit(p, tf, n) else binance(p, tf, n)
        // Merged even after a long gap, so older kept bars (up to 14 days of 5m) survive a refetch.
        val byTime = java.util.TreeMap<Long, OiBar>()
        kept.forEach { byTime[it.time] = it }
        // A refetched bar replaces the kept one, but keeps its OI where the venue has none for it this time.
        fresh.forEach { b -> byTime[b.time] = if (b.oi == null) b.copy(oi = byTime[b.time]?.oi) else b }
        val merged = byTime.values.toList()
        // Up to 14 days, and never fewer than [limit] bars (so 4h and 1d still fill the chart).
        val keepFrom = now - maxOf(KEEP_MS, limit * tf.ms)
        val trimmed = merged.filter { it.time >= keepFrom }
        synchronized(mem) { mem[key] = trimmed }
        withContext(Dispatchers.IO) { dir?.let { d -> OiBarFile.write(fileOf(key)!!, trimmed); OiBarFile.prune(d, KEEP_MS) } }
        return trimmed.takeLast(limit)
    }

    private fun fileOf(key: String) = dir?.let { java.io.File(it, "$key.bin") }

    private suspend fun binance(pair: String, tf: OiTf, limit: Int): List<OiBar> = coroutineScope {
        val kl = async { get("https://fapi.binance.com/fapi/v1/klines?symbol=$pair&interval=${tf.binance}&limit=$limit") as JsonArray }
        val oi = async { runCatching { get("https://fapi.binance.com/futures/data/openInterestHist?symbol=$pair&period=${tf.binance}&limit=${minOf(limit, 500)}") as JsonArray }.getOrNull() }
        // Each OI sample is the open interest at its timestamp: the close of the bar that ends there.
        val oiAt = oi.await().orEmpty().associate { val o = it.jsonObject; (o.num("timestamp")?.toLong() ?: 0L) to (o.num("sumOpenInterestValue") ?: 0.0) }
        kl.await().map { row ->
            val b = row.jsonArray
            val t = b.num(0)!!.toLong()
            OiBar(t, b.num(1)!!, b.num(2)!!, b.num(3)!!, b.num(4)!!, b.num(7) ?: 0.0, oiAt[t + tf.ms] ?: oiAt[t])
        }
    }

    private suspend fun bybit(pair: String, tf: OiTf, limit: Int): List<OiBar> = coroutineScope {
        val n = minOf(limit, 200)
        val kl = async { get("https://api.bybit.com/v5/market/kline?category=linear&symbol=$pair&interval=${tf.bybitKline}&limit=$n") as JsonObject }
        val oi = async { runCatching { get("https://api.bybit.com/v5/market/open-interest?category=linear&symbol=$pair&intervalTime=${tf.bybitOi}&limit=$n") as JsonObject }.getOrNull() }
        // Bybit gives OI in coins; value it at that bar's close.
        val coinsAt = oi.await()?.get("result")?.jsonObject?.get("list")?.jsonArray.orEmpty()
            .associate { val o = it.jsonObject; (o.num("timestamp")?.toLong() ?: 0L) to (o.num("openInterest") ?: 0.0) }
        val list = kl.await()["result"]?.jsonObject?.get("list")?.jsonArray.orEmpty()
        // Newest first: turned round so the oldest bar comes first, as everywhere else.
        list.map { it.jsonArray }.sortedBy { it.num(0) }.map { b ->
            val t = b.num(0)!!.toLong()
            val c = b.num(4)!!
            OiBar(t, b.num(1)!!, b.num(2)!!, b.num(3)!!, c, b.num(6) ?: 0.0, (coinsAt[t + tf.ms] ?: coinsAt[t])?.times(c))
        }
    }

    private fun JsonArray.num(i: Int): Double? = getOrNull(i)?.jsonPrimitive?.content?.toDoubleOrNull()
    private fun JsonObject.num(k: String): Double? = get(k)?.jsonPrimitive?.content?.toDoubleOrNull()

    private suspend fun get(url: String): JsonElement = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, "http_${r.code}", "HTTP ${r.code}")
            restJson.parseToJsonElement(r.body?.string().orEmpty())
        }
    }
}

private const val KEEP_MS = 14 * 86_400_000L

/**
 * Bars on disk, 56 bytes each: time, open, high, low, close, volume, OI (NaN where none). About 230 KB for
 * 14 days of 5-minute bars, the largest file there is. A file not opened for 14 days is deleted.
 */
internal object OiBarFile {
    private const val VERSION = 1

    fun read(f: java.io.File?): List<OiBar> {
        if (f == null || !f.exists()) return emptyList()
        return runCatching {
            java.io.DataInputStream(f.inputStream().buffered()).use { s ->
                if (s.readInt() != VERSION) return emptyList()
                List(s.readInt()) {
                    val t = s.readLong()
                    val o = s.readDouble(); val h = s.readDouble(); val l = s.readDouble(); val c = s.readDouble(); val v = s.readDouble()
                    val oi = s.readDouble()
                    OiBar(t, o, h, l, c, v, oi.takeUnless { it.isNaN() })
                }
            }
        }.getOrElse { f.delete(); emptyList() }
    }

    /** Written to a side file and moved over, so a crash mid-write never leaves half a file. */
    fun write(f: java.io.File, bars: List<OiBar>) {
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = java.io.File(f.parentFile, f.name + ".tmp")
            java.io.DataOutputStream(tmp.outputStream().buffered()).use { s ->
                s.writeInt(VERSION); s.writeInt(bars.size)
                for (b in bars) {
                    s.writeLong(b.time); s.writeDouble(b.o); s.writeDouble(b.h); s.writeDouble(b.l); s.writeDouble(b.c); s.writeDouble(b.volUsd)
                    s.writeDouble(b.oi ?: Double.NaN)
                }
            }
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }

    fun prune(dir: java.io.File, olderThanMs: Long) {
        val cut = System.currentTimeMillis() - olderThanMs
        dir.listFiles()?.forEach { if (it.lastModified() < cut) it.delete() }
    }
}

/**
 * Shaleen's general rule, bar by bar: in a healthy trend open interest rises with the move. Price up with OI
 * up is new longs, price up with OI down is shorts covering (a weak rally), price down with OI up is new
 * shorts, price down with OI down is longs liquidating (a weak decline). Changes smaller than [flat] percent
 * count as no change.
 */
enum class OiRegime(val label: String, val note: String) {
    LONGS_IN("New longs", "Price up, OI up: fresh buying behind the move. Healthy uptrend."),
    SHORTS_OUT("Short covering", "Price up, OI down: shorts closing, not new buyers. A weak rally."),
    SHORTS_IN("New shorts", "Price down, OI up: fresh selling behind the move. Healthy downtrend."),
    LONGS_OUT("Long liquidation", "Price down, OI down: longs closing. A weak decline that tends to exhaust."),
    FLAT("No read", "Price or OI barely moved."),
}

fun regimeOf(dPricePct: Double, dOiPct: Double, flat: Double = 0.05): OiRegime = when {
    kotlin.math.abs(dPricePct) < flat || kotlin.math.abs(dOiPct) < flat -> OiRegime.FLAT
    dPricePct > 0 && dOiPct > 0 -> OiRegime.LONGS_IN
    dPricePct > 0 -> OiRegime.SHORTS_OUT
    dOiPct > 0 -> OiRegime.SHORTS_IN
    else -> OiRegime.LONGS_OUT
}

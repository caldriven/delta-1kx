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

    fun pair(symbol: String) = symbol.uppercase().removeSuffix("USDT").removeSuffix("-PERP") + "USDT"

    suspend fun load(venue: OiVenue, symbol: String, tf: OiTf, limit: Int = 200): List<OiBar> = when (venue) {
        OiVenue.BYBIT -> bybit(pair(symbol), tf, limit)
        else -> binance(pair(symbol), tf, limit)
    }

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

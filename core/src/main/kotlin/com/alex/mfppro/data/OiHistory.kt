package com.alex.mfppro.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

// H24 asks for one sample more than a day holds, so a full 24 hours back is always in the list.
enum class OiRange(val label: String, val binance: String, val bybit: String, val bybitKline: String, val limit: Int) {
    H24("24h", "5m", "15min", "15", 289),
    D7("7d", "1h", "1h", "60", 168),
    D30("30d", "4h", "4h", "240", 180),
}

/** usd/coins are open interest; price is the price at that time (Binance: implied mark, Bybit: candle open). */
data class OiSample(val time: Long, val usd: Double, val coins: Double, val price: Double?)

/** [longPct] is the share of accounts long now, [longPctAgo] the same 24 hours earlier. */
data class OiHistory(val samples: List<OiSample>, val longPct: Double?, val longPctAgo: Double? = null)

/**
 * Historical open interest straight from the venue's public futures data,
 * which is where MFP's own Trading Data panel gets it. Hyperliquid and FX
 * venues have no history endpoint; the app samples live OI for those.
 */
class OiHistoryApi(private val http: OkHttpClient) {

    fun supported(provider: String) = provider == "binance" || provider == "bybit"

    suspend fun load(provider: String, coin: String, range: OiRange, mark: Double?): OiHistory? = when (provider) {
        "binance" -> binance(coin, range)
        "bybit" -> bybit(coin, range, mark)
        else -> null
    }

    /** OI change over the last 24 hours in percent, from hourly venue data. */
    suspend fun change24h(provider: String, coin: String): Double? {
        val list: List<Double> = when (provider) {
            "binance" -> (get("https://fapi.binance.com/futures/data/openInterestHist?symbol=$coin&period=1h&limit=25") as JsonArray)
                .mapNotNull { it.jsonObject.dbl("sumOpenInterestValue") }
            "bybit" -> ((get("https://api.bybit.com/v5/market/open-interest?category=linear&symbol=$coin&intervalTime=1h&limit=25") as JsonObject)
                .obj("result")?.arr("list").orEmpty()).mapNotNull { (it as? JsonObject)?.dbl("openInterest") }.reversed()
            else -> return null
        }
        if (list.size < 2 || list.first() <= 0) return null
        return (list.last() / list.first() - 1) * 100
    }

    /**
     * The price at [t] (a session open) from the venue's own candles, or null where the venue has
     * no public ones. Not counted against MFP's history allowance, so a whole list loads in seconds.
     */
    suspend fun openAt(provider: String, coin: String, t: Long): Double? {
        if (provider != "binance") return null
        // 15-minute bars line up with every time zone's midnight.
        val bars = get("https://fapi.binance.com/fapi/v1/klines?symbol=$coin&interval=15m&startTime=$t&limit=1") as? JsonArray
        val bar = bars?.firstOrNull() as? JsonArray ?: return null
        val at = bar.getOrNull(0)?.jsonPrimitive?.content?.toLongOrNull() ?: return null
        // A market that was shut at the open: leave it to the daily candle.
        if (at - t !in 0 until 900_000) return null
        return bar.getOrNull(1)?.jsonPrimitive?.content?.toDoubleOrNull()?.takeIf { it > 0 }
    }

    private suspend fun binance(coin: String, range: OiRange): OiHistory = coroutineScope {
        val base = "https://fapi.binance.com/futures/data"
        val oi = async { get("$base/openInterestHist?symbol=$coin&period=${range.binance}&limit=${minOf(range.limit, 500)}") }
        // 5-minute ratio for the last day: the newest is now, the oldest 24 hours back.
        val ls = async { runCatching { get("$base/globalLongShortAccountRatio?symbol=$coin&period=5m&limit=289") }.getOrNull() }
        val samples = (oi.await() as JsonArray).map {
            val o = it.jsonObject
            val coins = o.dbl("sumOpenInterest") ?: 0.0
            val usd = o.dbl("sumOpenInterestValue") ?: 0.0
            OiSample(o.long("timestamp") ?: 0, usd, coins, if (coins > 0) usd / coins else null)
        }.sortedBy { it.time }
        val ratios = (ls.await() as? JsonArray)?.mapNotNull { it.jsonObject.dbl("longAccount")?.times(100) }.orEmpty()
        OiHistory(samples, ratios.lastOrNull(), ratios.firstOrNull()?.takeIf { ratios.size > 1 })
    }

    private suspend fun bybit(coin: String, range: OiRange, mark: Double?): OiHistory = coroutineScope {
        val base = "https://api.bybit.com/v5/market"
        // Bybit's day is 15-minute samples: 97 of them span 24 hours (7d and 30d already fit).
        val n = if (range == OiRange.H24) 97 else minOf(range.limit, 200)
        val oi = async { get("$base/open-interest?category=linear&symbol=$coin&intervalTime=${range.bybit}&limit=$n") }
        val ls = async { runCatching { get("$base/account-ratio?category=linear&symbol=$coin&period=5min&limit=289") }.getOrNull() }
        // Bybit's OI has no price; its candles on the same grid give one for every sample.
        val kl = async { runCatching { get("$base/kline?category=linear&symbol=$coin&interval=${range.bybitKline}&limit=$n") }.getOrNull() }
        val list = (oi.await() as JsonObject).obj("result")?.arr("list").orEmpty()
        val opens = ((kl.await() as? JsonObject)?.obj("result")?.arr("list").orEmpty()).mapNotNull { bar ->
            val b = bar as? JsonArray ?: return@mapNotNull null
            val t = b.getOrNull(0)?.jsonPrimitive?.content?.toLongOrNull() ?: return@mapNotNull null
            val o = b.getOrNull(1)?.jsonPrimitive?.content?.toDoubleOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            t to o
        }.toMap()
        // Bybit reports contracts only; value them at the price of the time, else the current mark.
        val samples = list.map {
            val o = it.jsonObject
            val coins = o.dbl("openInterest") ?: 0.0
            val t = o.long("timestamp") ?: 0
            val price = opens[t]
            OiSample(t, coins * (price ?: mark ?: 0.0), coins, price)
        }.sortedBy { it.time }
        // Newest first.
        val buys = ((ls.await() as? JsonObject)?.obj("result")?.arr("list").orEmpty()).mapNotNull { (it as? JsonObject)?.dbl("buyRatio")?.times(100) }
        OiHistory(samples, buys.firstOrNull(), buys.lastOrNull()?.takeIf { buys.size > 1 })
    }

    private suspend fun get(url: String): JsonElement = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, "http_${r.code}", "HTTP ${r.code}")
            restJson.parseToJsonElement(r.body?.string().orEmpty())
        }
    }
}

/** Percentage change of price from [ago] ms before the newest sample, where the samples carry one. */
fun List<OiSample>.priceChangeOver(ago: Long): Double? {
    val last = lastOrNull()?.price ?: return null
    val t = last().time
    val ref = lastOrNull { it.time <= t - ago }?.price ?: return null
    return if (ref > 0) (last / ref - 1) * 100 else null
}

/** Percentage change of OI from [ago] ms before the newest sample. */
fun List<OiSample>.changeOver(ago: Long): Double? {
    val last = lastOrNull() ?: return null
    val ref = lastOrNull { it.time <= last.time - ago } ?: return null
    return if (ref.usd > 0) (last.usd / ref.usd - 1) * 100 else null
}

package com.alex.mfppro.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

const val LIVE_REST = "https://developers.myfundedperpetuals.com"
const val SANDBOX_REST = "https://sandbox.myfundedperpetuals.com"

fun restBase(key: String) = if (key.startsWith("fp_test_")) SANDBOX_REST else LIVE_REST

class ApiException(
    val status: Int, val code: String, message: String,
    /** The error's `details` as MFP sent them (array of {field, issue} or an object), if any. */
    val details: kotlinx.serialization.json.JsonElement? = null,
    val requestId: String? = null,
) : IOException(message)

/** Retry-After in seconds: a number, or an HTTP date. */
fun retryAfterSec(h: String?): Long? {
    val v = h?.trim()?.ifBlank { null } ?: return null
    v.toLongOrNull()?.let { return it.coerceAtLeast(0) }
    return runCatching {
        val at = java.time.ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        ((at - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)
    }.getOrNull()
}

/** Who a GET is for; when reads run short the higher ones go first. */
enum class GetPriority(val reserve: Double) { Risk(1.0), Quote(2.0), Fills(3.0), Other(4.0) }

/**
 * MFP counts GETs per API key (60 a minute live, 30 on the sandbox, shared by every device on the
 * key) and answers 429 with a Retry-After once over. Each key gets its own token bucket here, below
 * MFP's limit (45 / 25 a minute) so a second device still fits. Lower priorities leave a few tokens
 * for higher ones and wait for them; a GET that would wait too long is turned down instead.
 * After a 429 (or a 503 with Retry-After) reads on that key — or on every key of that host when MFP
 * names the IP as the scope — are refused until the wait has passed, plus a little jitter so devices
 * sharing the key don't all come back in the same second.
 */
object GetBudget {
    private class Bucket(val host: String, val perMin: Double) {
        val burst = if (perMin >= 40) 8.0 else 5.0
        var tokens = burst
        var at = System.currentTimeMillis()
        var holdUntil = 0L
        var scope: String? = null
    }
    private val buckets = java.util.concurrent.ConcurrentHashMap<String, Bucket>()
    private fun bucket(key: String) = buckets.getOrPut(key) {
        Bucket(restBase(key), if (key.startsWith("fp_test_")) 25.0 else 45.0)
    }

    private fun scopeWord(s: String?) = when (s?.lowercase()) {
        "ip" -> "this network's"; "partner" -> "the partner"; "api_key", null -> "this API key's"; else -> "the $s"
    }

    /** Take one read from [key]'s budget, waiting up to a few seconds for it; throws when it can't be had. */
    suspend fun acquire(key: String, prio: GetPriority = GetPriority.Other) {
        val b = bucket(key)
        val maxWait = when (prio) { GetPriority.Risk, GetPriority.Quote -> 15_000L; else -> 30_000L }
        val started = System.currentTimeMillis()
        while (true) {
            val wait: Long = synchronized(b) {
                val now = System.currentTimeMillis()
                val held = b.holdUntil - now
                if (held > 0) throw ApiException(429, "rate_limited", "MFP rate limit on ${scopeWord(b.scope)} reads: paused for ${held / 1000 + 1}s")
                b.tokens = minOf(b.burst, b.tokens + (now - b.at) * b.perMin / 60_000.0); b.at = now
                // Lower priorities keep a reserve back for risk and quote reads.
                if (b.tokens >= prio.reserve) { b.tokens -= 1.0; return }
                ((prio.reserve - b.tokens) * 60_000.0 / b.perMin).toLong() + 1
            }
            if (System.currentTimeMillis() - started + wait > maxWait)
                throw ApiException(429, "rate_limited", "Read budget busy: try again in ${(wait + 999) / 1000}s")
            kotlinx.coroutines.delay(wait)
        }
    }

    /** MFP said 429 (or 503 with Retry-After) to a GET on [key]. [scope]: X-RateLimit-Scope. */
    fun limited(key: String, retryAfterSec: Long?, scope: String?) {
        val sec = (retryAfterSec ?: 60).coerceIn(1, 120)
        val until = System.currentTimeMillis() + sec * 1000 + kotlin.random.Random.nextLong(250, 3_000)
        val own = bucket(key)
        val hit = if (scope.equals("ip", true)) buckets.values.filter { it.host == own.host } else listOf(own)
        for (b in hit) synchronized(b) {
            b.holdUntil = maxOf(b.holdUntil, until); b.scope = scope
            // Come back slowly: no burst the moment the hold ends.
            b.tokens = 0.0; b.at = until
        }
        Log.w("RestApi", "rate limited on a GET (scope ${scope ?: "?"}): holding reads for ${sec}s")
    }
}

class RestApi(private val http: OkHttpClient) {

    suspend fun accounts(key: String): List<Account> =
        get<DataList<Account>>(key, "/v1/accounts", GetPriority.Risk).data

    suspend fun account(key: String, id: String): Account =
        get<DataOne<Account>>(key, "/v1/accounts/$id", GetPriority.Risk).data

    suspend fun positions(key: String, accountId: String): List<Position> =
        get<DataList<Position>>(key, "/v1/positions?account_id=" + java.net.URLEncoder.encode(accountId, "UTF-8")).data

    /** Every pending and resting order on the account, as MFP holds it. */
    suspend fun workingOrders(key: String, accountId: String): List<Order> =
        get<DataList<Order>>(key, "/v1/orders?status=working&limit=100&account_id=" + java.net.URLEncoder.encode(accountId, "UTF-8")).data

    suspend fun fills(key: String, accountId: String, cursor: String?): FillPage =
        get(key, "/v1/fills?limit=100&account_id=" + java.net.URLEncoder.encode(accountId, "UTF-8") +
            (cursor?.let { "&cursor=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: ""), GetPriority.Fills)

    suspend fun tradingPolicy(key: String, accountId: String): TradingPolicy =
        get<DataOne<TradingPolicy>>(key, "/v1/accounts/" + java.net.URLEncoder.encode(accountId, "UTF-8") + "/trading-policy", GetPriority.Risk).data

    suspend fun closedPositions(key: String, accountId: String, cursor: String?): ClosedPage =
        get(key, "/v1/positions?status=closed&limit=100&account_id=" + java.net.URLEncoder.encode(accountId, "UTF-8") +
            (cursor?.let { "&cursor=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: ""), GetPriority.Fills)

    /** Public catalog; served on the live host without a key. */
    suspend fun markets(): List<Market> =
        get<DataList<Market>>(null, "/v1/markets").data

    /** Every venue that accepts new positions, default and alternates. */
    suspend fun allVenues(): List<Market> =
        get<DataList<Market>>(null, "/v1/markets?venues=all").data

    private suspend inline fun <reified T> get(key: String?, path: String, prio: GetPriority = GetPriority.Other): T {
        if (key != null) GetBudget.acquire(key, prio)
        return withContext(Dispatchers.IO) {
            val base = if (key == null) LIVE_REST else restBase(key)
            val req = Request.Builder().url(base + path).apply {
                if (key != null) header("Authorization", "Bearer $key")
            }.build()
            http.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                val ra = res.header("Retry-After")
                // A 503 with Retry-After means MFP could not check the budget: wait it out like a 429.
                if (key != null && (res.code == 429 || (res.code == 503 && ra != null)))
                    GetBudget.limited(key, retryAfterSec(ra), res.header("X-RateLimit-Scope"))
                if (!res.isSuccessful) throw parseError(res.code, body, res.header("X-Request-Id"))
                restJson.decodeFromString<T>(body)
            }
        }
    }

    private fun parseError(status: Int, body: String, requestId: String?): ApiException = runCatching {
        val err = restJson.parseToJsonElement(body).jsonObject["error"]!!.jsonObject
        val rid = (err["request_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: requestId
        val msg = (err["message"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "HTTP $status"
        if (rid != null) Log.w("RestApi", "HTTP $status ${err["code"]} request_id=$rid")
        ApiException(status, err["code"]!!.jsonPrimitive.content, msg + (rid?.let { " (req ${it.take(8)})" } ?: ""), err["details"], rid)
    }.getOrElse { ApiException(status, "http_$status", "HTTP $status", requestId = requestId) }
}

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

/**
 * Who a GET is for; when reads run short the higher ones go first. [reserve]: minute tokens left for
 * higher ones; [hourReserve]: reads of the hourly allowance left for higher ones.
 */
enum class GetPriority(val reserve: Double, val hourReserve: Int) { Risk(1.0, 0), Quote(2.0, 5), Fills(3.0, 8), Other(4.0, 8) }

/**
 * MFP limits GETs two ways, both per USER (shared by all their keys and devices, per environment):
 * a burst of 60 a minute live / 30 sandbox, and from 10 Dec 2026 a sustained 120 per rolling hour
 * live / 60 sandbox. Over either it answers 429 with a Retry-After (X-RateLimit-Scope api_key); 429s
 * that don't back off push its minimum cooldown from 1 to 5 to 15 min.
 * Each key gets a token bucket here (45 / 25 a minute) plus a rolling-hour count (55 / 27 an hour,
 * just under half of MFP's, so phone and Windows app fit together). Lower priorities leave a few
 * minute tokens and a few hourly reads for higher ones; they wait for minute tokens but never for the
 * hour, and a GET that would wait too long is turned down instead.
 * After a 429 (or a 503 with Retry-After) reads on that key — or on every key of that host when MFP
 * names the IP as the scope — are refused for the whole Retry-After (up to an hour), plus a little
 * jitter so devices don't all come back in the same second.
 * In MFP's warning mode an over-budget GET still succeeds but carries X-RateLimit-Warning: then
 * the user's hour is spent (another device?), so for 10 min only Risk reads go out.
 */
object GetBudget {
    private const val HOUR = 3_600_000L
    private class Bucket(val host: String, val perMin: Double, val perHour: Int) {
        val burst = if (perMin >= 40) 8.0 else 5.0
        var tokens = burst
        var at = System.currentTimeMillis()
        var holdUntil = 0L
        var scope: String? = null
        /** When each GET of the last hour went out, oldest first. */
        val sent = ArrayDeque<Long>()
        var warnedUntil = 0L
        var warnLogged = 0L
        /** Log throttles: last refusal line per reason, refusals since then; last hourly summary. */
        val refusedLogged = HashMap<String, Long>()
        val refusedQuiet = HashMap<String, Int>()
        var refusedSinceSummary = 0
        var summaryAt = 0L
        val env get() = if (host == SANDBOX_REST) "sandbox" else "live"
        fun trim(now: Long) { while (sent.isNotEmpty() && sent.first() <= now - HOUR) sent.removeFirst() }
    }
    private val buckets = java.util.concurrent.ConcurrentHashMap<String, Bucket>()
    private fun bucket(key: String) = buckets.getOrPut(key) {
        val test = key.startsWith("fp_test_")
        Bucket(restBase(key), if (test) 25.0 else 45.0, if (test) 27 else 55)
    }

    private fun scopeWord(s: String?) = when (s?.lowercase()) {
        "ip" -> "this network's"; "partner" -> "the partner"; "api_key", null -> "this API key's"; else -> "the $s"
    }

    /** A wait in minutes when it is long, else seconds. */
    private fun waitWord(ms: Long) = if (ms >= 90_000) "${(ms + 59_999) / 60_000} min" else "${(ms + 999) / 1000}s"

    /** Take one read from [key]'s budget, waiting up to a few seconds for it; throws when it can't be had. */
    suspend fun acquire(key: String, prio: GetPriority = GetPriority.Other) {
        val b = bucket(key)
        val maxWait = when (prio) { GetPriority.Risk, GetPriority.Quote -> 15_000L; else -> 30_000L }
        val started = System.currentTimeMillis()
        // Which check turned the read down, for the log.
        var why = "busy"
        try {
            while (true) {
                var summary: String? = null
                val wait: Long = synchronized(b) {
                    val now = System.currentTimeMillis()
                    val held = b.holdUntil - now
                    if (held > 0) { why = "held"; throw ApiException(429, "rate_limited", "MFP rate limit on ${scopeWord(b.scope)} reads: paused for ${waitWord(held)}") }
                    if (prio != GetPriority.Risk && now < b.warnedUntil) {
                        why = "warned"
                        throw ApiException(429, "rate_limited", "MFP's hourly read limit is used up (another device?): try again in ${waitWord(b.warnedUntil - now)}")
                    }
                    // The hour: never slept out, turned down at once.
                    b.trim(now)
                    val allow = b.perHour - prio.hourReserve
                    if (b.sent.size >= allow) {
                        // Wait until enough old sends age out to leave one read free.
                        val oldest = b.sent[(b.sent.size - allow).coerceIn(0, b.sent.size - 1)]
                        why = "hour"
                        throw ApiException(429, "rate_limited", "Hourly read budget used up: more in ${waitWord(oldest + HOUR - now)}")
                    }
                    b.tokens = minOf(b.burst, b.tokens + (now - b.at) * b.perMin / 60_000.0); b.at = now
                    // Lower priorities keep a reserve back for risk and quote reads.
                    if (b.tokens >= prio.reserve) {
                        b.tokens -= 1.0; b.sent.addLast(now)
                        // At most every 10 min while reads go out: how much of the hour is used.
                        if (now - b.summaryAt >= 10 * 60_000L) {
                            summary = "GETs last hour: ${b.sent.size}/${b.perHour} (${b.env}" +
                                (if (b.refusedSinceSummary > 0) ", ${b.refusedSinceSummary} refused here since last" else "") + ")"
                            b.summaryAt = now; b.refusedSinceSummary = 0
                        }
                        0L
                    } else ((prio.reserve - b.tokens) * 60_000.0 / b.perMin).toLong() + 1
                }
                if (wait == 0L) { summary?.let { Log.i("RestApi", it) }; return }
                if (System.currentTimeMillis() - started + wait > maxWait) {
                    why = "busy"
                    throw ApiException(429, "rate_limited", "Read budget busy: try again in ${(wait + 999) / 1000}s")
                }
                kotlinx.coroutines.delay(wait)
            }
        } catch (e: ApiException) {
            refused(b, why, prio, e.message)
            throw e
        }
    }

    /** One log line per refusal reason per 30 s, with how many were quiet in between. */
    private fun refused(b: Bucket, why: String, prio: GetPriority, msg: String?) {
        val now = System.currentTimeMillis()
        val line = synchronized(b) {
            b.refusedSinceSummary++
            val quiet = b.refusedQuiet[why] ?: 0
            if (now - (b.refusedLogged[why] ?: 0L) < 30_000) { b.refusedQuiet[why] = quiet + 1; null }
            else {
                b.refusedLogged[why] = now; b.refusedQuiet[why] = 0
                b.trim(now)
                "GET refused locally ($why, ${prio.name}, ${b.env}): $msg; ${b.sent.size}/${b.perHour} sent last hour" +
                    (if (quiet > 0) "; $quiet more since the last line" else "")
            }
        }
        line?.let { Log.w("RestApi", it) }
    }

    /** MFP said 429 (or 503 with Retry-After) to a GET on [key]. [scope]: X-RateLimit-Scope. */
    fun limited(key: String, retryAfterSec: Long?, scope: String?) {
        // The whole Retry-After: coming back early only escalates MFP's cooldown.
        val sec = (retryAfterSec ?: 60).coerceIn(1, 3600)
        val until = System.currentTimeMillis() + sec * 1000 + kotlin.random.Random.nextLong(250, 3_000)
        val own = bucket(key)
        val hit = if (scope.equals("ip", true)) buckets.values.filter { it.host == own.host } else listOf(own)
        for (b in hit) synchronized(b) {
            b.holdUntil = maxOf(b.holdUntil, until); b.scope = scope
            // Come back slowly: no burst the moment the hold ends.
            b.tokens = 0.0; b.at = until
        }
        Log.w("RestApi", "rate limited on a GET (scope ${scope ?: "?"}): holding reads for ${waitWord(sec * 1000)}")
    }

    /** A GET on [key] came back 2xx with X-RateLimit-Warning [text]: the user's hour is spent elsewhere too. */
    fun warned(key: String, text: String?) {
        val b = bucket(key)
        val now = System.currentTimeMillis()
        val log = synchronized(b) {
            b.warnedUntil = maxOf(b.warnedUntil, now + 10 * 60_000L)
            b.trim(now)
            if (now - b.warnLogged < 60_000) null else { b.warnLogged = now; b.sent.size }
        }
        if (log != null) Log.w("RestApi", "MFP read limit warning (${text ?: "?"}): $log GETs from this device in the last hour; only risk reads for 10 min")
    }

    /** (GETs sent on [key] in the last hour, this device's hourly allowance). */
    fun hourUse(key: String): Pair<Int, Int> {
        val b = bucket(key)
        return synchronized(b) { b.trim(System.currentTimeMillis()); b.sent.size to b.perHour }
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

    /**
     * Economic calendar (read scope is enough). [earningsSymbol] adds one listed stock's upcoming
     * earnings; a symbol that is no stock market is refused with `invalid_earnings_symbol`.
     */
    suspend fun economicCalendar(key: String, earningsSymbol: String? = null): EconCalendar =
        get<DataOne<EconCalendar>>(key, "/v1/economic-calendar" +
            (earningsSymbol?.let { "?earnings_symbol=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")).data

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
                res.header("X-RateLimit-Warning")?.let { if (key != null) GetBudget.warned(key, it) }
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

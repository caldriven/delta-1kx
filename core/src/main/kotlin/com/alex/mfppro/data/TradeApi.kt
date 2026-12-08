package com.alex.mfppro.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** How long an action whose outcome is unknown keeps its idempotency key for a manual retry. */
private const val UNCERTAIN_KEEP_MS = 10 * 60_000L

@Serializable
data class Quote(
    val bid: Double? = null,
    val ask: Double? = null,
    val mid: Double? = null,
    val fillable: Boolean? = null,
    val unfillableReason: String? = null,
    val estimatedFillPrice: Double? = null,
    val worstPrice: Double? = null,
    val estimatedNotional: Double? = null,
    val estimatedFee: Double? = null,
    val feeBps: Double? = null,
)

/** Result of a write: the order the server returned, or a readable rejection. */
sealed class TradeResult {
    data class Ok(val order: Order?, val queued: Boolean = false) : TradeResult()
    /** [requestId]: MFP's request_id for support (already shortened into [message] when known). */
    data class Rejected(val code: String, val message: String, val rule: String? = null, val requestId: String? = null) : TradeResult()

    /** Accepted by the API and not turned down by the engine afterwards. */
    val accepted: Boolean get() = this is Ok && order?.status?.lowercase() !in setOf("rejected", "canceled", "cancelled", "expired")
}

/**
 * Trading writes. Every create/close carries an Idempotency-Key generated once
 * per user action; network failures retry with the same key so a lost
 * response can never place a duplicate order.
 */
class TradeApi(private val http: OkHttpClient) {
    private val jsonType = "application/json".toMediaType()

    suspend fun quote(key: String, marketId: String, side: String, size: Double): Quote =
        restJson.decodeFromJsonElement(
            DataOne.serializer(Quote.serializer()),
            call(key, "GET", "/v1/markets/${enc(marketId)}/quote?side=$side&size=$size", GetPriority.Quote),
        ).data

    /** One order's current state: the outcome of an order that was still executing when it was placed. */
    suspend fun order(key: String, orderId: String): Order =
        restJson.decodeFromJsonElement(DataOne.serializer(Order.serializer()), call(key, "GET", "/v1/orders/${enc(orderId)}", GetPriority.Risk)).data

    /** A GET's whole JSON as MFP sent it, for detail views that show every field (one GET against the key's budget). */
    suspend fun getRaw(key: String, path: String): JsonElement = call(key, "GET", path, GetPriority.Other)

    suspend fun placeOrder(key: String, body: JsonObject) = write(key, "POST", "/v1/orders", body, idempotent = true)

    /** Limit ladder from start to end price (2–10 rungs); each rung is an ordinary limit order. */
    suspend fun placeScaled(key: String, body: JsonObject) = write(key, "POST", "/v1/scaled-orders", body, idempotent = true)

    /** [accountId]: lets a known trader lockout turn the close down here, before it is sent. */
    suspend fun closePosition(key: String, positionId: String, body: JsonObject, accountId: String? = null) =
        write(key, "POST", "/v1/positions/${enc(positionId)}/close", body, idempotent = true, accountId = accountId)

    /** Reprice a working order (and optionally resize it) in place. */
    suspend fun modifyOrder(key: String, orderId: String, price: Double, size: Double? = null, accountId: String? = null) =
        write(key, "PATCH", "/v1/orders/${enc(orderId)}", buildJsonObject {
            put("price", price); size?.let { put("size", it) }
        }, idempotent = false, accountId = accountId)

    suspend fun cancelOrder(key: String, orderId: String, accountId: String? = null) =
        write(key, "DELETE", "/v1/orders/${enc(orderId)}", null, idempotent = false, accountId = accountId)

    /** When a trader lockout on [accountId] ends (unix ms), if MFP reported one that is still on. */
    fun lockedUntil(accountId: String): Long? = lockouts[accountId]?.takeIf { it > System.currentTimeMillis() }

    /** Atomic TP/SL batch, guarded by the position size and exit orders we observed. */
    /** [armPrice]: describe limit exits by their trigger instead of their limit (fallback for a stale snapshot). */
    suspend fun replaceExits(key: String, position: Position, current: List<Order>, ops: List<JsonObject>, armPrice: Boolean = false) =
        write(key, "PUT", "/v1/positions/${enc(position.id)}/exit-orders", buildJsonObject {
            put("expected_position_size", position.size)
            put("expected_orders", buildJsonArray {
                current.forEach { o ->
                    add(buildJsonObject {
                        put("order_id", o.id); put("execution_type", o.exitExecution)
                        put("price", (if (armPrice) o.triggerPrice ?: o.exitPrice else o.exitPrice) ?: 0.0); put("size", o.size)
                    })
                }
            })
            put("operations", buildJsonArray { ops.forEach { add(it) } })
        }, idempotent = false, accountId = position.accountId)

    /** Account-wide close. The server advances it in steps; repeat with the same key until done. */
    suspend fun closeAll(key: String, accountId: String): TradeResult =
        resumable(key, "/v1/accounts/${enc(accountId)}/close-all-positions")

    suspend fun cancelAll(key: String, accountId: String): TradeResult =
        resumable(key, "/v1/accounts/${enc(accountId)}/cancel-all-orders")

    private suspend fun resumable(key: String, path: String): TradeResult {
        val accountId = accountOf(path)
        lockoutRejection(accountId)?.let { return it }
        val idem = UUID.randomUUID().toString()
        var fails = 0
        repeat(120) {
            val res = try {
                raw(key, "POST", path, buildJsonObject { }, idem)
            } catch (e: IOException) {
                delay(backoff(fails++)); return@repeat
            }
            when (res.status) {
                200, 201 -> return TradeResult.Ok(null)
                // Still advancing, or over a bulk budget (MFP: resume with the same key): wait as told, then resume.
                202, 429 -> delay(waitMs(res.retryAfter ?: 1))
                503 -> delay(waitMs(res.retryAfter ?: 2))
                // The same key answers with the same operation: a server error is safe to resume after a pause.
                500, 502, 504 -> delay(backoff(fails++))
                // Only a key still being worked on is worth waiting for; any other conflict is final.
                409 -> if (inProgress(res)) delay(waitMs(res.retryAfter ?: 1)) else return rejection(res, accountId)
                else -> return rejection(res, accountId)
            }
        }
        return TradeResult.Rejected("timeout", "Still in progress; check positions")
    }

    private suspend fun write(
        key: String, method: String, path: String, body: JsonObject?, idempotent: Boolean, accountId: String? = null,
    ): TradeResult {
        val acc = accountId ?: body?.str("account_id") ?: accountOf(path)
        lockoutRejection(acc)?.let { return it }
        // An earlier try of this same action ended without an answer: send it again exactly as it went, under
        // the same key, so MFP replies with the first one's outcome instead of placing a second order.
        val hash = if (idempotent) actionHash(key, method, path, body) else null
        val prior = hash?.let(::uncertainOf)
        val idem = prior?.idem ?: if (idempotent) UUID.randomUUID().toString() else null
        val send = prior?.body ?: body
        if (prior != null) Log.i("TradeApi", "resending an uncertain $method $path under its first idempotency key")
        var lastError: String? = null
        val tries = if (idempotent) 3 else 1
        var attempt = 0
        var waits = 0
        while (attempt < tries) {
            val res = try {
                raw(key, method, path, send, idem)
            } catch (e: IOException) {
                lastError = e.message ?: e.javaClass.simpleName
                if (++attempt < tries) delay(backoff(attempt - 1))
                continue
            }
            if (res.status in 200..299) {
                hash?.let { uncertain.remove(it) }
                val root = res.json as? JsonObject
                val data = root?.get("data") as? JsonObject
                // Only an order is read as one: exit batches answer with the position and ladders with
                // a ladder, which used to decode as a made-up "open long" order in the result banner.
                val order = data?.let { d -> d["order"] as? JsonObject ?: d.takeIf { "type" in it && "side" in it && "status" in it } }
                    ?.let { runCatching { restJson.decodeFromJsonElement(Order.serializer(), it) }.getOrNull() }
                // "queued" sits beside "data" on every write but cancel, where it is inside.
                return TradeResult.Ok(order, queued = root?.str("queued") == "true" || data?.str("queued") == "true")
            }
            // Over a budget (429) or MFP too busy to tell (503): a short wait is retried under the same key; a long
            // one is not slept through, since the order would go out late at an old price.
            if (res.status == 429 || res.status == 503) {
                val sec = res.retryAfter ?: if (res.status == 429) 1L else 2L
                if (res.status == 503) lastError = "MFP busy (HTTP 503)"
                if (sec > 3 || waits >= 2) {
                    // A 503 may have reached the engine: keep the key for a manual retry. A 429 was not taken on,
                    // but an earlier uncertain try under this key still may have been: that key stays too.
                    if ((res.status == 503 || prior != null) && hash != null && idem != null) remember(hash, idem, send) else hash?.let { uncertain.remove(it) }
                    val rid = res.requestId
                    if (rid != null) Log.w("TradeApi", "HTTP ${res.status} on $method $path request_id=$rid")
                    return TradeResult.Rejected("rate_limited", "Rate limited: try again in ${sec}s" + (rid?.let { " (req ${it.take(8)})" } ?: ""), requestId = rid)
                }
                waits++
                delay(sec * 1000L + Random.nextLong(100, 600))
                continue
            }
            // Server error: the action may or may not have gone through. Retry under the same key, never a new one.
            if (res.status >= 500) {
                lastError = "HTTP ${res.status}" + (res.requestId?.let { " (req ${it.take(8)})" } ?: "")
                res.requestId?.let { Log.w("TradeApi", "HTTP ${res.status} on $method $path request_id=$it") }
                if (++attempt < tries) delay(backoff(attempt - 1))
                continue
            }
            // A definite answer: the action is settled one way or the other. Except a 409 on a resent key: the first
            // try may still be in progress at MFP, so the key is kept for the next retry.
            if (res.status == 409 && prior != null && hash != null && idem != null) remember(hash, idem, send)
            else hash?.let { uncertain.remove(it) }
            return rejection(res, acc)
        }
        // Still no definite answer: keep the key so the user's retry of the same action reuses it.
        if (hash != null && idem != null) remember(hash, idem, send)
        return TradeResult.Rejected("network", (lastError ?: "Network error") + ": check open orders and positions before retrying")
    }

    // ---- uncertain actions: key kept ~10 min so a manual retry can't duplicate -------------------

    private class Pending(val idem: String, val body: JsonObject?, val at: Long)
    private val uncertain = ConcurrentHashMap<String, Pending>()

    private fun remember(hash: String, idem: String, body: JsonObject?) {
        uncertain[hash] = Pending(idem, body, System.currentTimeMillis())
    }

    private fun uncertainOf(hash: String): Pending? {
        val now = System.currentTimeMillis()
        uncertain.entries.removeIf { now - it.value.at > UNCERTAIN_KEEP_MS }
        return uncertain[hash]
    }

    /**
     * The same action, whatever moves between taps: the expected price follows the mark, and order tickets
     * mint a new client order id per tap (smart market pieces keep theirs: each piece is its own action).
     */
    private fun actionHash(key: String, method: String, path: String, body: JsonObject?): String {
        val stable = body?.let { b ->
            JsonObject(b.filterKeys { k -> k != "expected_price" && (k != "client_order_id" || b.str(k)?.startsWith(SmartMarket.PREFIX) == true) })
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("$key\n$method\n$path\n${stable ?: ""}".toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun backoff(n: Int): Long = minOf(8_000L, 500L shl n.coerceIn(0, 4)) + Random.nextLong(0, 400)
    private fun waitMs(sec: Long): Long = sec.coerceIn(1, 60) * 1000L + Random.nextLong(0, 400)

    private fun inProgress(res: Raw): Boolean {
        val c = ((res.json as? JsonObject)?.get("error") as? JsonObject)?.str("code")?.lowercase() ?: return false
        return "progress" in c || "in_use" in c || "processing" in c || "running" in c
    }

    private fun accountOf(path: String): String? =
        Regex("/v1/accounts/([^/?]+)").find(path)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }

    // ---- trader lockout: MFP refuses every send until it ends, so the app does too ----------------

    private val lockouts = ConcurrentHashMap<String, Long>() // account id -> unlock time (unix ms)

    private fun lockoutRejection(accountId: String?): TradeResult.Rejected? {
        val until = accountId?.let(::lockedUntil) ?: return null
        return TradeResult.Rejected("account_trader_lockout_active", lockoutText(until))
    }

    private fun lockoutText(until: Long?) =
        "Trader lockout" + (until?.let { " until ${clock(it)}" } ?: "") +
            ": MFP refuses new orders, edits, cancels and manual closes until then. Existing TP/SL still work."

    private fun clock(ms: Long): String {
        val z = java.time.ZoneId.systemDefault()
        val t = java.time.Instant.ofEpochMilli(ms).atZone(z)
        val today = t.toLocalDate() == java.time.LocalDate.now(z)
        return t.format(java.time.format.DateTimeFormatter.ofPattern(if (today) "HH:mm" else "d MMM HH:mm", java.util.Locale.US))
    }

    /** rate_limit_hour in plain words: what still fits and when there is room again. */
    private fun hourly(rule: String?, d: JsonObject?): String {
        val at = d?.long("retryAt") ?: d?.long("retry_at")
        val room = d?.dbl("availableUsd") ?: d?.dbl("available_usd")
        val retry = at?.let { "retry at ${clock(it)}" }
        return when {
            rule == "hourly-open-fills" -> "Hourly limit on opening fills in this market: " + (retry ?: "no room this hour")
            rule == null && room == null -> "Hourly order limit reached" + (retry?.let { ": $it" } ?: "")
            else -> "Hourly limit: " + (room?.let { "${com.alex.mfppro.ui.fmtUsd(it)} still fits in this market" } ?: "nothing more fits in this market") +
                (retry?.let { ", $it" } ?: "")
        }
    }

    private fun rejection(res: Raw, accountId: String? = null): TradeResult.Rejected {
        val err = (res.json as? JsonObject)?.get("error") as? JsonObject
        val code = err?.str("code") ?: "http_${res.status}"
        // Trading rejections name the rule (e.g. exit-allocation) and may carry details as an object.
        val rule = err?.str("rule_id")
        val rid = err?.str("request_id") ?: res.requestId
        if (rid != null) Log.w("TradeApi", "HTTP ${res.status} $code${rule?.let { " ($it)" } ?: ""} request_id=$rid")
        val details = err?.get("details")
        // details[] entries are {field, issue}; anything else is shown as it came instead of failing the whole rejection.
        val detail = (details as? JsonArray).orEmpty().joinToString("; ") { d ->
            if (d is JsonObject) listOfNotNull(d.str("field"), d.str("issue")).joinToString(": ") else (d as? JsonPrimitive)?.content ?: d.toString()
        }
        val obj = details as? JsonObject
        val facts = obj?.entries?.joinToString(", ") { (k, v) ->
            "${k.replace('_', ' ')}: ${(v as? JsonPrimitive)?.content ?: v}"
        }.orEmpty()
        val plain = when (code) {
            "rate_limit_hour" -> hourly(rule, obj)
            "account_trader_lockout_active" -> {
                val until = obj?.long("expires_at")
                if (until != null && accountId != null) lockouts[accountId] = until
                lockoutText(until)
            }
            "competition_finalization_pending" -> "Competition closing: try again in a minute"
            else -> null
        }
        val text = plain ?: listOfNotNull(err?.str("message"), rule?.let { "rule $it" }, detail.ifBlank { null }, facts.ifBlank { null })
            .joinToString(" — ").ifBlank { code }
        return TradeResult.Rejected(code, text + (rid?.let { " (req ${it.take(8)})" } ?: ""), rule, rid)
    }

    private class Raw(val status: Int, val json: JsonElement?, val retryAfter: Long?, val requestId: String?, val scope: String?, val warning: String?)

    private suspend fun call(key: String, method: String, path: String, prio: GetPriority): JsonElement {
        GetBudget.acquire(key, prio)
        val res = raw(key, method, path, null, null)
        // A 503 with Retry-After means MFP could not check the budget: wait it out like a 429.
        if (res.status == 429 || (res.status == 503 && res.retryAfter != null)) GetBudget.limited(key, res.retryAfter, res.scope)
        if (res.status !in 200..299) {
            val r = rejection(res)
            throw ApiException(res.status, r.code, r.message, ((res.json as? JsonObject)?.get("error") as? JsonObject)?.get("details"), r.requestId)
        }
        // Over the user's hour but let through (warning mode): hold back all but risk reads.
        if (method == "GET" && res.warning != null) GetBudget.warned(key, res.warning)
        return res.json ?: throw IOException("empty response")
    }

    private suspend fun raw(key: String, method: String, path: String, body: JsonObject?, idem: String?): Raw = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(restBase(key) + path)
            .header("Authorization", "Bearer $key")
            .apply { if (idem != null) header("Idempotency-Key", idem) }
            .method(method, body?.toString()?.toRequestBody(jsonType))
            .build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            Raw(
                r.code, runCatching { restJson.parseToJsonElement(text) }.getOrNull(), retryAfterSec(r.header("Retry-After")),
                r.header("X-Request-Id"), r.header("X-RateLimit-Scope"), r.header("X-RateLimit-Warning"),
            )
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}

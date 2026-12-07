package com.alex.mfppro.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Everything MFP knows about one fill and its order, as sent: shared by the phone's fill sheet and the
 * desktop's fill window. [fill] is null for a fill older than its account's newest 100 (then [model]
 * stands in); [order] is null when the fill names none or it couldn't be loaded; [note] says which.
 */
class FillDetails(val fill: JsonObject?, val order: JsonObject?, val note: String, val model: JsonObject) {
    /** Fill fields: MFP's own when loaded, else the app's copy. */
    val fillRows get() = flattenJson(fill ?: model)
    val orderRows get() = order?.let(::flattenJson).orEmpty()
    /** Ids, hashes and signatures from both, prefixed fill./order., for the block shown first. */
    val ids get() = (fillRows.map { "fill." + it.first to it.second } + orderRows.map { "order." + it.first to it.second })
        .filter { (k, v) -> v.isNotBlank() && v != "—" && isIdField(k) }
    /** Both as one JSON object, for "copy all". */
    val json get() = JsonObject(mapOf("fill" to (fill ?: model), "order" to (order ?: JsonNull))).toString()
}

/**
 * Load a fill's full details: two GETs against the key's budget. There is no single-fill endpoint, so the
 * fill is looked up on its account's newest page of 100; the order comes from GET /v1/orders/{order_id}.
 */
suspend fun Repo.fillDetails(f: Fill): FillDetails {
    val model = fillModelJson(f)
    val key = apiKey.value ?: return FillDetails(null, null, "No API key", model)
    val raw = runCatching {
        val page = trade.getRaw(key, "/v1/fills?limit=100&account_id=" + java.net.URLEncoder.encode(f.accountId, "UTF-8"))
        ((page as? JsonObject)?.get("data") as? JsonArray)?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { (it["id"] as? JsonPrimitive)?.contentOrNull == f.id }
    }
    val fill = raw.getOrNull()
    val orderId = (fill?.get("order_id") as? JsonPrimitive)?.contentOrNull
    var note = when {
        raw.isFailure -> "Fill: ${raw.exceptionOrNull()?.message ?: "couldn't load"}; showing the app's copy"
        fill == null -> "Older fill: not on the newest page of 100, so this is the app's copy and no order"
        orderId == null -> "This fill names no order"
        else -> ""
    }
    val order = orderId?.let { id ->
        runCatching { trade.getRaw(key, "/v1/orders/" + java.net.URLEncoder.encode(id, "UTF-8")) }
            .onFailure { note = "Order: ${it.message ?: "couldn't load"}" }
            .getOrNull()?.let { (it as? JsonObject)?.get("data") as? JsonObject ?: it as? JsonObject }
    }
    return FillDetails(fill, order, note, model)
}

/** The app's own copy of a fill, as JSON (snake_case like MFP's). */
fun fillModelJson(f: Fill) = JsonObject(buildMap {
    put("id", JsonPrimitive(f.id)); put("account_id", JsonPrimitive(f.accountId)); put("market_id", JsonPrimitive(f.marketId))
    put("symbol", JsonPrimitive(f.symbol)); put("provider", JsonPrimitive(f.provider)); put("side", JsonPrimitive(f.side))
    put("type", JsonPrimitive(f.type)); put("reduce_only", JsonPrimitive(f.reduceOnly)); f.liquidityRole?.let { put("liquidity_role", JsonPrimitive(it)) }
    put("size", JsonPrimitive(f.size)); put("fill_price", JsonPrimitive(f.fillPrice)); put("notional", JsonPrimitive(f.notional))
    put("fee", JsonPrimitive(f.fee)); put("realized_pnl", JsonPrimitive(f.realizedPnl))
    put("requested_at", JsonPrimitive(f.requestedAt)); f.settledAt?.let { put("settled_at", JsonPrimitive(it)) }
})

/** Nested objects as dotted keys, arrays as [i]; null as "—" so a field MFP sent empty still shows. */
fun flattenJson(o: JsonObject, prefix: String = ""): List<Pair<String, String>> = o.entries.flatMap { (k, v) ->
    val key = if (prefix.isEmpty()) k else "$prefix.$k"
    when (v) {
        is JsonObject -> if (v.isEmpty()) listOf(key to "{}") else flattenJson(v, key)
        is JsonArray -> if (v.isEmpty()) listOf(key to "[]") else v.flatMapIndexed { i, e ->
            if (e is JsonObject) flattenJson(e, "$key[$i]") else listOf("$key[$i]" to jsonText(e))
        }
        else -> listOf(key to jsonText(v))
    }
}

private fun jsonText(e: JsonElement) = when (e) { is JsonNull -> "—"; is JsonPrimitive -> e.content; else -> e.toString() }

/** Keys that identify something: ids, hashes, signatures, tx, request ids. */
fun isIdField(k: String): Boolean {
    val last = k.substringAfterLast('.').substringBefore('[').lowercase()
    return last == "id" || last.endsWith("_id") || "hash" in last || last == "tx" || last.startsWith("tx_") ||
        "signature" in last || last == "request_id"
}

private val LONG_FMT = DateTimeFormatter.ofPattern("EEE d MMM yyyy HH:mm:ss.SSS", Locale.US)
private val UTC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS 'UTC'", Locale.US)

/** "Wed 25 Nov 2026 18:20:14.532 <zone> · 2026-11-25 17:20:14.532 UTC". */
fun fullStamp(ms: Long, zone: ZoneId, zoneName: String): String =
    Instant.ofEpochMilli(ms).let { it.atZone(zone).format(LONG_FMT) + " $zoneName · " + it.atZone(ZoneOffset.UTC).format(UTC_FMT) }

/**
 * A timestamp field (name ends in _at, or time/timestamp/…_time/expires…) as epoch ms, epoch seconds or
 * ISO-8601: (local time to the millisecond, "UTC … · raw"). Null when the field isn't a time.
 */
fun timeField(key: String, v: String, zone: ZoneId): Pair<String, String>? {
    val k = key.substringAfterLast('.').lowercase()
    if (!(k.endsWith("_at") || k == "time" || k == "timestamp" || k.endsWith("_time") || k.startsWith("expire"))) return null
    val inst = v.toLongOrNull()?.let { n -> if (n > 100_000_000_000L) Instant.ofEpochMilli(n) else if (n > 1_000_000_000L) Instant.ofEpochSecond(n) else null }
        ?: runCatching { Instant.parse(v) }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(v).toInstant() }.getOrNull()
        ?: return null
    return inst.atZone(zone).format(LONG_FMT) to (inst.atZone(ZoneOffset.UTC).format(UTC_FMT) + " · " + v)
}

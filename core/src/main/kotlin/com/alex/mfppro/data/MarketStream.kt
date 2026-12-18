package com.alex.mfppro.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.TreeMap
import kotlin.math.abs
import kotlin.random.Random

private const val TAG = "MarketStream"
private const val URL = "wss://api-stream.myfundedperpetuals.com/v1/market-data"
// Publish at ~20 fps: chart and PnL feel live without flooding recomposition.
private const val FLUSH_MS = 100L
private const val MAX_TRADES = 80
private const val MAX_CANDLES = 1500
private const val MAX_OI = 5000
// candles.history: MFP allows 30 a minute per API key, shared across all of that key's connections. A key
// may be used on a second device (or by a bot) too, so this device keeps to about half: all requests / the
// share bulk loads may use, the rest kept back for the charts on screen. Past that, MFP's retryAfterMs holds it.
private const val HISTORY_PER_MIN = 14
private const val HISTORY_BULK_PER_MIN = 10
/** An empty or failed one-off answer is not asked again for this long. */
private const val HISTORY_MISS_MS = 15 * 60_000L
/** A provider that failed a history request (HistoryFetchFailed, not transport) is left alone this long. */
private const val PROVIDER_FAIL_MS = 10 * 60_000L
/** marketStats symbols per subscription (MFP: 1..32). */
private const val STATS_BATCH = 32
/** Providers MFP has retired: no data, so never subscribed or asked for history. */
val RETIRED_PROVIDERS = setOf("fpx", "lighter")
/** Completes a history request the server turned down for rate: wait and ask again. */
private val RATE_LIMITED: JsonElement = kotlinx.serialization.json.JsonPrimitive("rate_limited")
/** Completes a history request that failed on the way (socket drop, upstream transport): retry with backoff. */
private val TRANSPORT: JsonElement = kotlinx.serialization.json.JsonPrimitive("transport")
/** Completes a history request the provider itself failed: mark it failed for a while. */
private val PROVIDER_FAILED: JsonElement = kotlinx.serialization.json.JsonPrimitive("provider_failed")
/** Completes a history request turned down because too many were in flight (no retryAfterMs): ask again shortly. */
private val BUSY: JsonElement = kotlinx.serialization.json.JsonPrimitive("busy")

/** Retry-After as seconds or as an HTTP date, in milliseconds from now. */
internal fun streamRetryAfterMs(h: String?): Long? {
    val v = h?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    v.toLongOrNull()?.let { return it * 1000 }
    return runCatching {
        java.time.ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis()
    }.getOrNull()?.coerceAtLeast(0)
}

data class Sub(val channel: String, val provider: String, val coin: String, val interval: String? = null) {
    val feed get() = feedKey(provider, coin)
}

fun candleKey(provider: String, coin: String, interval: String) = "$provider|$coin|$interval"

/** Length of one candle, or null for calendar intervals ("1M") whose length varies. */
fun intervalMs(iv: String): Long? {
    if (iv.length < 2 || iv.endsWith("M")) return null
    val n = iv.dropLast(1).toLongOrNull() ?: return null
    return n * when (iv.last()) { 's' -> 1_000L; 'm' -> 60_000L; 'h' -> 3_600_000L; 'd' -> 86_400_000L; 'w' -> 7 * 86_400_000L; else -> return null }
}

/**
 * Public market socket. Subscriptions are reference counted so screens can
 * acquire/release freely; everything is re-subscribed after a reconnect.
 * Incoming data is buffered and published at most every [FLUSH_MS].
 */
class MarketStream(private val http: OkHttpClient, private val scope: CoroutineScope) {
    private val serial = Dispatchers.IO.limitedParallelism(1)

    private val _marks = MutableStateFlow<Map<String, Double>>(emptyMap())
    val marks = _marks.asStateFlow()
    /** The venue's own mark price, kept apart from [marks] (which follows the live book when real-time is on). */
    private val _venueMarks = MutableStateFlow<Map<String, Double>>(emptyMap())
    val venueMarks = _venueMarks.asStateFlow()
    private val venueBuf = HashMap<String, Double>()
    private val _stats = MutableStateFlow<Map<String, Stats>>(emptyMap())
    val stats = _stats.asStateFlow()
    private val _books = MutableStateFlow<Map<String, Book>>(emptyMap())
    val books = _books.asStateFlow()
    private val _trades = MutableStateFlow<Map<String, List<Trade>>>(emptyMap())
    val trades = _trades.asStateFlow()
    private val _candles = MutableStateFlow<Map<String, List<Candle>>>(emptyMap())
    val candles = _candles.asStateFlow()
    private val _oi = MutableStateFlow<Map<String, List<OiPoint>>>(emptyMap())
    val oi = _oi.asStateFlow()
    private val _live = MutableStateFlow(false)
    val live = _live.asStateFlow()

    /**
     * Real-time valuation: price positions off the order book mid (pushed every
     * ≤150 ms) instead of the venue's mark ticks, which arrive less often.
     */
    @Volatile var realtime = false
    private val bookMidAt = HashMap<String, Long>()

    private val marksBuf = HashMap<String, Double>()
    private val statsBuf = HashMap<String, Stats>()
    private val booksBuf = HashMap<String, Book>()
    private val tradesBuf = HashMap<String, ArrayDeque<Trade>>()
    private val candlesBuf = HashMap<String, TreeMap<Long, Candle>>()
    private val oiBuf = HashMap<String, ArrayList<OiPoint>>()
    private val dirty = HashSet<String>()
    // Candle and OI series are long: only the keys that changed are copied on a flush.
    private val dirtyCandles = HashSet<String>()
    private val dirtyOi = HashSet<String>()
    // Data-flow watchdog state (see checkStale).
    private var staleCheckAt = 0L
    private var lastAnyEventAt = 0L
    private val feedEventAt = HashMap<String, Long>()
    private val subSentAt = HashMap<Sub, Long>()
    private var connectedAt = 0L
    private var staleLoggedAt = 0L
    /** The socket was replaced once for this quiet spell; not again until data flows (see checkStale). */
    private var quietProbed = false
    /** Feeds resubscribed once for their current quiet spell (see checkStale). */
    private val quietResubs = HashSet<Sub>()

    private val refs = HashMap<Sub, Int>()
    private val activeIds = HashMap<Sub, Int>()
    private val idToSub = HashMap<Int, Sub>()
    private var nextId = 1

    // Chart history per candle key: the running load, when the key may next be checked, and since
    // when its forming candle has disagreed with the live price.
    private val historyJobs = HashMap<String, Job>()
    private val auditAt = HashMap<String, Long>()
    private val mismatchSince = HashMap<String, Long>()
    /** Series whose history has landed with bars. Until then the chart holds only the live feed's bars. */
    private val historyHeld = HashSet<String>()
    private var lastAudit = 0L

    private var ws: WebSocket? = null
    private var gen = 0
    /** Read off the stream thread too (bulk history loads stop while paused). */
    @Volatile private var paused = false
    val isPaused get() = paused
    private var attempt = 0
    private var reconnectJob: Job? = null

    // ---- developer-feed rules: API key, compression, 5 sockets per key, 30 admissions a minute ----
    /** Live API key sent as Bearer on the upgrade; MFP refuses the feed without one once enforced. */
    private var key: String? = null
    /**
     * Why the feed is refused until something changes (bad or missing key, no compression).
     * No reconnect loop while set; a new key clears it.
     */
    private val _blocked = MutableStateFlow<String?>(null)
    val blocked = _blocked.asStateFlow()
    /** X-Developer-Feed-Auth from the last upgrade: "authenticated" when this client meets every rule. */
    private val _feedAuth = MutableStateFlow<String?>(null)
    val feedAuth = _feedAuth.asStateFlow()
    /** Subscriptions the server turned down (bad filter, over a limit): not re-sent until released or reconnected. */
    private val rejected = HashMap<Sub, String>()
    /** One-line notices for the user (a refused subscription), each reason once per session. */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices = _notices.asSharedFlow()
    private val noticed = HashSet<String>()
    /**
     * marketStats goes out in batches: per provider, up to [STATS_BATCH] symbols a subscription,
     * instead of one each (the overview alone held ~110 of the socket's 256). Callers still
     * acquire/release one (provider, coin) each; events map back by provider + symbol.
     */
    private val statsBatches = HashMap<Int, Pair<String, List<String>>>()
    private var rebatchJob: Job? = null
    /** Per subscription key: `end` frames in a row and when the last came, for the resubscribe backoff. */
    private val endCount = HashMap<String, Int>()
    private val endAt = HashMap<String, Long>()
    /** Replacement-socket subscriptions still owing a sub_ok, and those whose snapshot hasn't ended. */
    private val drainAwaitOk = HashSet<Int>()
    private val drainAwaitEnd = HashSet<Int>()
    /** X-Developer-Feed-Auth "unverified" upgrades in a row (reconnects back off). */
    private var unverifiedStreak = 0
    /** too_many_connections refusals in a row: each doubles the wait, up to 15 minutes. */
    private var tooManyStreak = 0
    /** The socket the server is draining: still read for prices until its replacement has its snapshot. */
    private var draining: WebSocket? = null
    private var drainJob: Job? = null
    /** Upgrade times in the last minute, to stay under MFP's 30 a minute (burst 10). */
    private val admissions = ArrayDeque<Long>()
    /** Last ping reply's upstreamReadAgeMs: negative = MFP's own feed is down, null = unknown. */
    private var upstreamAgeMs: Long? = null

    /** Set or clear the API key; reconnects with it when the feed is in use. */
    fun setKey(k: String?) = scope.launch(serial) {
        if (k == key) return@launch
        key = k
        _blocked.value = null
        tooManyStreak = 0
        if (!paused && refs.isNotEmpty()) { attempt = 0; connect() }
    }

    private var lastFrameAt = 0L
    private var lastPingAt = 0L
    private var probeAt = 0L

    init {
        scope.launch(serial) {
            while (isActive) {
                // Paused (app in the background, no monitor): no socket, nothing to publish, so tick
                // once a second, not ten times, and let the CPU sleep.
                delay(if (paused) 1_000 else FLUSH_MS)
                if (paused) continue
                flush()
                watchdog()
                val now = System.currentTimeMillis()
                if (_live.value && now - lastAudit >= 5_000) { lastAudit = now; audit(now) }
            }
        }
    }

    // Same liveness policy as the account stream: ping every 3s, dead after 8s silence.
    private fun watchdog() {
        val socket = ws ?: return
        val now = System.currentTimeMillis()
        if (_live.value && now - staleCheckAt >= 1_000) { staleCheckAt = now; if (checkStale(now)) return }
        val probeFailed = probeAt > 0 && lastFrameAt < probeAt && now - probeAt > 2_500
        if (probeFailed || now - lastFrameAt > 8_000) {
            Log.w(TAG, "socket silent, reconnecting")
            probeAt = 0
            _live.value = false
            connect()
        } else if (_live.value && now - lastPingAt >= 3_000) {
            lastPingAt = now
            val id = nextId++
            pingSent[id] = now
            if (pingSent.size > 20) pingSent.keys.minOrNull()?.let { pingSent.remove(it) }
            socket.send("""{"op":"req","id":$id,"method":"ping"}""")
        }
    }

    /**
     * Pongs prove the socket is up, not that data still flows. A price feed (ticks/books) quiet for 20 s
     * is resubscribed once, and when every feed is quiet the socket is replaced once; then nothing more
     * until data flows again. A quiet feed is mostly a closed market (stocks at night and at the weekend),
     * which no resubscribe or new socket changes, and MFP's upstreamReadAgeMs says when its own feed is
     * down. Returns true when it reconnected.
     */
    private fun checkStale(now: Long): Boolean {
        val price = activeIds.keys.filter { it.channel == "ticks" || it.channel == "books" }
        if (price.isEmpty()) return false
        // Data since the last subscribe ends that feed's quiet spell.
        quietResubs.removeAll { (feedEventAt[it.feed] ?: 0) > (subSentAt[it] ?: 0) }
        val quiet = price.filter { now - maxOf(feedEventAt[it.feed] ?: 0, subSentAt[it] ?: now) > 20_000 }
        if (quiet.isEmpty()) return false
        // MFP's own upstream is down: a resubscribe or a new socket gets the same silence, and burns admissions.
        val up = upstreamAgeMs
        if (up != null && (up < 0 || up > 30_000)) {
            if (now - lastAnyEventAt > 30_000 && now - staleLoggedAt > 60_000) { staleLoggedAt = now; Log.w(TAG, "no market data: MFP upstream unavailable (${up}ms)") }
            return false
        }
        if (quiet.size == price.size && now - maxOf(lastAnyEventAt, connectedAt) > 30_000) {
            if (quietProbed) return false
            quietProbed = true
            Log.w(TAG, "no market data for 30s, replacing the socket once")
            _live.value = false
            connect()
            return true
        }
        for (sub in quiet) {
            if (!quietResubs.add(sub)) continue
            Log.w(TAG, "feed ${sub.feed} ${sub.channel} quiet, resubscribing once")
            activeIds.remove(sub)?.let { id -> idToSub.remove(id); ws?.send("""{"op":"unsub","id":$id}""") }
            send(sub)
        }
        return false
    }
    fun probe() = scope.launch(serial) {
        val socket = ws ?: return@launch
        // A socket still connecting has nothing to answer with yet; the silence check covers it.
        if (!_live.value) return@launch
        probeAt = System.currentTimeMillis(); lastPingAt = probeAt
        val id = nextId++
        // Recorded like the regular pings, so the answer refreshes the clock and isn't taken for a history reply.
        pingSent[id] = probeAt
        if (pingSent.size > 20) pingSent.keys.minOrNull()?.let { pingSent.remove(it) }
        socket.send("""{"op":"req","id":$id,"method":"ping"}""")
    }

    private val oneShots = HashMap<Int, CompletableDeferred<JsonElement?>>()
    private val pingSent = HashMap<Int, Long>()
    // The server answers at most 4 history requests at once and turns the rest down. Every request
    // takes one of [allSlots]; one-offs (overview stats, scanners) also need one of [bulkSlots], so the
    // charts on screen always have a slot even while the overview loads a hundred markets.
    private val allSlots = Semaphore(4)
    private val bulkSlots = Semaphore(3)

    // candles.history is also limited to 30 requests a minute per API key (burst 30), counted across
    // every socket on the key. Stay at about half of it (the key may be in use elsewhere) and keep
    // part of the minute back for the charts on screen, which bulk loads may not use.
    private val historySent = ArrayDeque<Long>()
    /** The server named a wait (retryAfterMs): nothing goes out before this. */
    private var historyHoldUntil = 0L
    private var rateLoggedAt = 0L

    /** Wait for room in the per-minute budget, then take it. Returns the token, for [refundHistory]. */
    private suspend fun awaitHistoryBudget(bulk: Boolean): Long {
        val limit = if (bulk) HISTORY_BULK_PER_MIN else HISTORY_PER_MIN
        while (true) {
            val (wait, token) = withContext(serial) {
                val now = System.currentTimeMillis()
                while (historySent.isNotEmpty() && now - historySent.first() >= 60_000) historySent.removeFirst()
                val budgetWait = if (historySent.size < limit) 0L else historySent[historySent.size - limit] + 60_000 - now
                val w = maxOf(budgetWait, historyHoldUntil - now)
                if (w <= 0) historySent.addLast(now)
                w to now
            }
            if (wait <= 0) return token
            delay(wait + 20)
        }
    }

    /** A token taken for a request that never went out (the socket dropped): give it back. Stream thread. */
    private fun refundHistory(token: Long) { historySent.remove(token) }

    /** A live, unpaused socket to send history on; waits up to 10 s for one. False when paused or still down. */
    private suspend fun awaitLive(): Boolean {
        for (i in 0 until 20) {
            if (paused) return false
            if (withContext(serial) { ws != null && _live.value }) return true
            delay(500)
        }
        return false
    }

    /** [limit]: bars asked for; a cached answer to a bigger request serves a smaller one. */
    private class Cached(val at: Long, val candles: List<Candle>, val limit: Int)
    /** Keyed provider|coin|interval: one entry per series, whatever the bar count. */
    private val historyCache = java.util.concurrent.ConcurrentHashMap<String, Cached>()
    private val historyInFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<List<Candle>?>>()
    /** provider|coin|interval -> until when an empty or failed answer is reused instead of asking again. */
    private val historyMiss = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** provider|coin|interval -> until when the provider is taken as failing it (HistoryFetchFailed). */
    private val providerFailedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * A cached answer is good for [cacheMs], but never across the start of a new bar, and only a
     * minute when its last bar is not the running one. Otherwise the reload right after 00:00 UTC
     * got the candles fetched before midnight back, and "today" kept measuring from the old day.
     */
    private fun current(c: Cached, interval: String): Boolean {
        val ms = intervalMs(interval) ?: 86_400_000L
        val now = ServerClock.now()
        val at = c.at + ServerClock.offset
        val bar = Math.floorDiv(now, ms)
        if (Math.floorDiv(at, ms) != bar) return false
        val hasRunningBar = (c.candles.lastOrNull()?.openTime ?: 0L) >= bar * ms
        // Daily and longer bars are kept until the day rolls (the UTC bar above, or the app's own
        // daily open): what they are read for (opens, the week's change) doesn't move within the day.
        if (ms >= 86_400_000L) {
            if (at < Opens.dayStart()) return false
            return hasRunningBar || now - at < if (now - bar * ms < 10 * 60_000L) 60_000L else cacheMs(interval)
        }
        return now - at < if (hasRunningBar) cacheMs(interval) else 60_000L
    }

    /** When each market's stats last carried a price, for [freshMark]. */
    private val statsPxAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The stats price for [feedKey] if it arrived within [maxAgeMs]; null when it may be stale. */
    fun freshMark(feedKey: String, maxAgeMs: Long): Double? {
        if (!_live.value || System.currentTimeMillis() - (statsPxAt[feedKey] ?: 0L) > maxAgeMs) return null
        return _stats.value[feedKey]?.markPx?.takeIf { it > 0 }
    }

    /** How long a one-off history answer is reused: about a fifth of a bar, between 1 and 15 minutes. */
    private fun cacheMs(interval: String) = ((intervalMs(interval) ?: 86_400_000L) / 5).coerceIn(60_000L, 900_000L)

    /**
     * One-off candle history (overview stats, scanners), or empty if unavailable. Answers are
     * reused for a while and identical requests share one call: the overview, the picker and a
     * manual refresh all ask for the same bars, and the server allows 30 requests a minute.
     */
    suspend fun candleHistory(provider: String, coin: String, interval: String, limit: Int): List<Candle> {
        if (provider in RETIRED_PROVIDERS) return emptyList()
        val series = candleKey(provider, coin, interval)
        val now = System.currentTimeMillis()
        // A bigger answer still current serves a smaller request (the last [limit] bars of it).
        historyCache[series]?.let { if (it.limit >= limit && current(it, interval)) return it.candles.takeLast(limit) }
        // Empty or failed lately (closed or delisted market, failing provider): don't spend the allowance again.
        if (now < (historyMiss[series] ?: 0L) || now < (providerFailedUntil[series] ?: 0L)) return emptyList()
        // Paused (app in the background): bulk loads wait for the foreground rather than queue up.
        if (paused) return emptyList()
        val key = "$series|$limit"
        val fresh = scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val busy = BusyFlag()
                val list = bulkSlots.withPermit { requestHistory(provider, coin, interval, limit, bulk = true, busy = busy) }
                val at = System.currentTimeMillis()
                if (!list.isNullOrEmpty()) {
                    historyMiss.remove(series)
                    // A smaller answer doesn't push out a bigger one that is still good.
                    val old = historyCache[series]
                    if (old == null || old.limit <= limit || !current(old, interval)) historyCache[series] = Cached(at, list, limit)
                } else if (list != null || (!busy.set && !paused && withContext(serial) { _live.value })) {
                    // Empty, or failed on a working socket: not asked again for a while. Failing because
                    // the socket was down, the app paused or too many requests were in flight says nothing
                    // about the market, so isn't cached.
                    historyMiss[series] = at + HISTORY_MISS_MS
                }
                list
            } finally { historyInFlight.remove(key) }
        }
        val running = historyInFlight.putIfAbsent(key, fresh)
        if (running != null) fresh.cancel()
        return (running ?: fresh).await().orEmpty()
    }

    /**
     * One history request over the socket; null when it failed or timed out (empty = no candles).
     * Waits for the per-minute budget first, and when the server still says "rate limit" waits
     * the time it names and asks again instead of giving up.
     */
    private suspend fun requestHistory(provider: String, coin: String, interval: String, limit: Int, bulk: Boolean = false, startTime: Long? = null, busy: BusyFlag? = null): List<Candle>? {
        if (provider in RETIRED_PROVIDERS) return null
        val series = candleKey(provider, coin, interval)
        var transportFails = 0
        for (round in 0 until 6) {
            busy?.set = false
            if (System.currentTimeMillis() < (providerFailedUntil[series] ?: 0L)) return null
            // No budget is spent on a socket that is down: wait for it first (and give the token back
            // if it drops between taking one and sending).
            if (!awaitLive()) return null
            val token = awaitHistoryBudget(bulk)
            val d = CompletableDeferred<JsonElement?>()
            val sent = allSlots.withPermit {
                var id = 0
                val ok = withContext(serial) {
                    val socket = ws?.takeIf { _live.value && !paused } ?: run { refundHistory(token); return@withContext false }
                    id = nextId++
                    oneShots[id] = d
                    socket.send(buildJsonObject {
                        put("op", "req"); put("id", id); put("method", "candles.history")
                        put("payload", buildJsonObject { put("provider", provider); put("symbol", coin); put("interval", interval); put("limit", limit); startTime?.let { put("startTime", it) } })
                    }.toString())
                    true
                }
                // The slot is held until the answer is in: the server runs 4 at a time.
                if (ok && withTimeoutOrNull(10_000) { d.await(); true } == null) {
                    // No answer: forget the id, so a late one isn't matched to nothing forever, and cancel
                    // the request, or the server keeps working on it and it holds one of its 4 history slots.
                    withContext(serial) {
                        if (oneShots.remove(id) != null) ws?.send("""{"op":"unsub","id":$id}""")
                    }
                    d.complete(null)
                }
                ok
            }
            if (!sent) continue
            val res = d.await()
            if (res === RATE_LIMITED) continue
            if (res === BUSY) {
                // Too many in flight on this socket (another request's slot not yet freed): a moment, then again.
                busy?.set = true
                delay(1_000L + Random.nextLong(0, 1_000))
                continue
            }
            if (res === TRANSPORT) {
                // Failed on the way (socket dropped, venue connection hiccup): try again, waiting longer each time.
                delay(minOf(16_000L, 1_000L shl transportFails++) + Random.nextLong(0, 500))
                continue
            }
            if (res === PROVIDER_FAILED) {
                providerFailedUntil[series] = System.currentTimeMillis() + PROVIDER_FAIL_MS
                return null
            }
            val arr = res as? JsonArray ?: return null
            return arr.mapNotNull { e ->
                val c = e as? JsonObject ?: return@mapNotNull null
                Candle(c.long("openTime") ?: return@mapNotNull null, c.dbl("open") ?: 0.0, c.dbl("high") ?: 0.0, c.dbl("low") ?: 0.0, c.dbl("close") ?: 0.0, c.dbl("volume") ?: 0.0)
            }.sortedBy { it.openTime }
        }
        return null
    }

    /** Set when a history request last failed only because too many requests were in flight. */
    private class BusyFlag { @Volatile var set = false }

    /** An error that says too many requests are in flight (MFP names no code for it, so read code and message). */
    private fun overConcurrency(err: JsonObject?): Boolean {
        val words = listOfNotNull(err?.str("code"), err?.str("reason"), err?.str("message")).joinToString(" ").lowercase()
        return listOf("concurren", "in flight", "in-flight", "inflight", "too many", "too_many", "busy").any { it in words }
    }

    /** A history request was turned down: remember the wait the server names, if any. */
    private fun historyRefused(f: JsonObject, text: String) {
        val err = f.obj("error")
        val code = err?.str("code")
        // HistoryFetchFailed names where it broke: "transport" is worth retrying, anything else is the provider's own failure.
        val source = err?.str("source") ?: err?.obj("details")?.str("source")
        // retryAfterMs at the error, in its details, or on the frame itself, depending on the server version.
        val wait = err?.long("retryAfterMs") ?: err?.obj("details")?.long("retryAfterMs") ?: err?.obj("data")?.long("retryAfterMs") ?: f.long("retryAfterMs")
        val now = System.currentTimeMillis()
        val outcome = when {
            wait != null -> {
                // Over the per-minute limit (other sockets on the key count too): hold every history
                // request for that long; the asker then tries again.
                historyHoldUntil = maxOf(historyHoldUntil, now + wait.coerceIn(0, 60_000) + 50)
                if (now - rateLoggedAt > 10_000) { rateLoggedAt = now; Log.w(TAG, "history rate limited, waiting ${wait}ms") }
                RATE_LIMITED
            }
            code == "HistoryFetchFailed" && source == "transport" -> { Log.w(TAG, "history transport failure, retrying: $text"); TRANSPORT }
            code == "HistoryFetchFailed" -> { Log.w(TAG, "history provider failure (${err?.str("provider") ?: "?"}/${source ?: "?"}): $text"); PROVIDER_FAILED }
            // Over the concurrent-request limit (16, of which 4 history): no wait is named, the next free slot will do.
            overConcurrency(err) -> { Log.w(TAG, "history refused, too many in flight: $text"); BUSY }
            else -> { Log.w(TAG, "request failed: $text"); null }
        }
        f.long("id")?.toInt()?.let { oneShots.remove(it)?.complete(outcome) }
    }

    fun reconnect() = scope.launch(serial) { if (!paused && refs.isNotEmpty()) { attempt = 0; connect() } }

    fun acquire(sub: Sub) = scope.launch(serial) {
        // Retired venues carry no data: skipped quietly (release then finds nothing to drop).
        if (sub.provider in RETIRED_PROVIDERS) return@launch
        val n = (refs[sub] ?: 0) + 1
        refs[sub] = n
        if (n == 1) {
            // While connecting, onOpen subscribes everything in refs; sending now would double up.
            if (ws == null) { if (!paused) connect() } else if (_live.value) send(sub)
        }
    }

    fun release(sub: Sub) = scope.launch(serial) {
        val n = (refs[sub] ?: return@launch) - 1
        if (n > 0) { refs[sub] = n; return@launch }
        refs.remove(sub)
        rejected.remove(sub)
        if (sub.channel == "marketStats") { scheduleRebatch(); return@launch }
        activeIds.remove(sub)?.let { id ->
            idToSub.remove(id)
            ws?.send("""{"op":"unsub","id":$id}""")
        }
        // Without a feed the bars go stale at once; drop them so a later chart starts from fresh history.
        if (sub.channel == "candles" && sub.interval != null) {
            val key = candleKey(sub.provider, sub.coin, sub.interval)
            historyJobs.remove(key)?.cancel()
            auditAt.remove(key); mismatchSince.remove(key); historyHeld.remove(key)
            val bars = candlesBuf.remove(key)
            if (bars != null) {
                dirtyCandles += key
                // Kept for a while: coming back to this chart shows them at once and loads only what is missing.
                if (bars.size >= 100) {
                    saveBars(key, bars.values)
                    parked.remove(key); parked[key] = bars
                    while (parked.size > 16) parked.remove(parked.keys.first())
                }
            }
        }
    }

    /** Bars of charts that were closed, newest last, for an instant return (see [loadChartHistory]). */
    private val parked = LinkedHashMap<String, TreeMap<Long, Candle>>()

    /** Where chart bars are kept between launches (null: memory only). Set by [Repo] before any chart opens. */
    @Volatile var dir: java.io.File? = null

    /** Writes a series to disk off the stream thread; the list is a copy, so later bars don't race it. */
    private fun saveBars(key: String, bars: Collection<Candle>?) {
        val d = dir ?: return
        if (bars == null || bars.size < 100) return
        val copy = bars.toList()
        scope.launch(Dispatchers.IO) { CandleFile.write(CandleFile.fileOf(d, key), copy) }
    }

    /**
     * Kept bars for [key] good enough to draw while the tail loads: 100 or more, the last under 400 bars
     * behind (the same rule as a parked series). Older ones would draw a wrong chart, so none instead.
     */
    private fun barsFromDisk(key: String, ms: Long?): TreeMap<Long, Candle>? {
        if (ms == null) return null
        val list = CandleFile.read(CandleFile.fileOf(dir, key))
        val last = list.lastOrNull() ?: return null
        if (list.size < 100 || System.currentTimeMillis() - last.openTime >= 400 * ms) return null
        return TreeMap<Long, Candle>().apply { list.forEach { put(it.openTime, it) } }
    }

    /**
     * Bring one series up to date on disk without opening a chart (markets held lately, see Repo): only the
     * bars since the last one kept, from the bulk share of MFP's history budget. Nothing when a chart has it
     * open (the chart keeps it current) or when the kept bars are already current.
     */
    suspend fun prefetch(provider: String, coin: String, iv: String) {
        val d = dir ?: return
        val ms = intervalMs(iv) ?: return
        if (provider in RETIRED_PROVIDERS) return
        val key = candleKey(provider, coin, iv)
        if (withContext(serial) { key in candlesBuf || key in parked }) return
        val f = CandleFile.fileOf(d, key)
        val kept = withContext(Dispatchers.IO) { CandleFile.read(f) }
        val now = System.currentTimeMillis()
        val last = kept.lastOrNull()
        if (last != null && now - last.openTime < 2 * ms) return
        val from = if (last != null && kept.size >= 100 && now - last.openTime < 400 * ms) last.openTime - 2 * ms else null
        val list = requestHistory(provider, coin, iv, 500, bulk = true, startTime = from) ?: return
        if (list.isEmpty()) return
        val map = TreeMap<Long, Candle>()
        if (from != null) kept.forEach { map[it.openTime] = it }
        list.forEach { map[it.openTime] = it }
        while (map.size > MAX_CANDLES) map.pollFirstEntry()
        withContext(Dispatchers.IO) { CandleFile.write(f, map.values.toList()); LocalStore.prune(d) }
    }

    /** [still] is checked on the stream thread: a pause that lost a race with resume does nothing. */
    fun pause(still: () -> Boolean = { true }) = scope.launch(serial) {
        if (!still()) return@launch
        paused = true
        // Going to the background: the charts on screen are kept for the next launch.
        for ((k, b) in candlesBuf) if (k in historyHeld) saveBars(k, b.values)
        reconnectJob?.cancel()
        gen++
        ws?.close(1000, "background"); ws = null
        closeDraining()
        _live.value = false
    }

    /** Back in the foreground. [fresh] replaces the socket: after a while away its data is stale or backed up. */
    fun resume(fresh: Boolean = false, keepHealthy: Boolean = false) = scope.launch(serial) {
        paused = false
        // A refusal may have been passing (a revoked-then-restored key, a CDN hiccup): try once more on return.
        _blocked.value = null
        // A socket that went quiet while the app was frozen is reconnected now rather than
        // after the probe times out, so the screen isn't showing old prices for seconds.
        val stale = System.currentTimeMillis() - lastFrameAt > 8_000
        val healthy = ws != null && _live.value && !stale
        if (refs.isNotEmpty() && (ws == null || stale || (fresh && !(keepHealthy && healthy)))) { attempt = 0; connect() } else if (ws != null) probe()
    }

    /**
     * Manual refresh. MFP asks clients not to reconnect just to get a fresh snapshot, so a
     * healthy socket stays open and only the chart history is backfilled; a dead or quiet one
     * is replaced.
     */
    fun refresh() = scope.launch(serial) {
        paused = false
        _blocked.value = null
        if (refs.isEmpty()) return@launch
        val socket = ws
        if (socket == null || !_live.value || System.currentTimeMillis() - lastFrameAt > 4_000) { attempt = 0; connect(); return@launch }
        // Through the shared limiter, with retries, replacing any bars from before a gap.
        for (sub in refs.keys.toList()) if (sub.channel == "candles" && sub.interval != null) loadChartHistory(sub)
    }

    /**
     * Open a socket and subscribe everything in [refs]. [keepOld]: the server is draining the
     * current one, so it stays open (and is read for prices) until the replacement has its snapshot.
     */
    private fun connect(keepOld: Boolean = false) {
        reconnectJob?.cancel()
        if (_blocked.value != null) { ws?.cancel(); ws = null; closeDraining(); _live.value = false; return }
        // Every caller reconnects for a reason, but a flapping feed must not burn MFP's
        // 30 admissions a minute (burst 10): past 8 in a minute, wait for the oldest to age out.
        val now = System.currentTimeMillis()
        while (admissions.isNotEmpty() && now - admissions.first() > 60_000) admissions.removeFirst()
        // A server drain is MFP's own request and always gets its replacement.
        if (!keepOld && admissions.size >= 8) {
            val wait = admissions.first() + 60_000 - now + Random.nextLong(0, 3_000)
            Log.w(TAG, "reconnecting too often, next try in ${wait / 1000}s")
            // A socket that still works keeps running meanwhile; only a dead one is dropped.
            if (ws == null || !_live.value) { gen++; ws?.cancel(); ws = null; _live.value = false }
            reconnectJob = scope.launch(serial) { delay(wait); connect() }
            return
        }
        admissions.addLast(now)
        gen++
        if (keepOld) draining = ws
        // A socket still being drained stays open (and read) until a replacement is live and has
        // its snapshots, also when an earlier replacement failed: it is the only data meanwhile.
        else { ws?.cancel(); drainJob?.cancel() }
        val myGen = gen
        lastFrameAt = now
        probeAt = 0
        // The old socket's books are a picture of the past: nothing is priced off them while the new one loads.
        if (!keepOld && booksBuf.isNotEmpty()) { booksBuf.clear(); bookMidAt.clear(); dirty += "books" }
        // Same for the tape: it has a gap now, and the new socket's replay would land among the old trades.
        if (!keepOld && tradesBuf.isNotEmpty()) { tradesBuf.clear(); dirty += "trades" }
        // IDs and sub mappings belong to one connection. On a drain the old socket still answers the
        // requests it was sent (ids keep counting up, so they never clash with the new socket's).
        activeIds.clear(); idToSub.clear(); rejected.clear(); statsBatches.clear(); rebatchJob?.cancel()
        drainAwaitOk.clear(); drainAwaitEnd.clear()
        // History asked on the old socket was lost on the way: the askers retry it on the new one.
        if (!keepOld) { pingSent.clear(); oneShots.values.forEach { it.complete(TRANSPORT) }; oneShots.clear() }
        upstreamAgeMs = null
        // OkHttp offers permessage-deflate on every upgrade by itself, which MFP requires.
        val req = Request.Builder().url(URL).apply { key?.let { header("Authorization", "Bearer $it") } }.build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val auth = response.header("X-Developer-Feed-Auth")
                val enforceAt = response.header("X-Developer-Feed-Enforce-At")
                val ext = response.header("Sec-WebSocket-Extensions")
                scope.launch(serial) {
                    if (myGen != gen) return@launch
                    attempt = 0
                    connectedAt = System.currentTimeMillis()
                    _feedAuth.value = auth
                    // Anything but "authenticated" is the error this socket will get once MFP enforces the rules.
                    if (auth != null && auth != "authenticated") Log.w(TAG, "feed auth: $auth (enforced from ${enforceAt ?: "a later date"}), extensions: $ext")
                    else Log.i(TAG, "connected, feed auth: ${auth ?: "n/a"}, extensions: ${ext ?: "none"}")
                    _live.value = true
                    refs.keys.forEach { if (it.channel != "marketStats") send(it) }
                    rebatch()
                    // The replacement's snapshots are arriving now: the draining socket is closed once every
                    // subscription that announces a snapshot boundary has ended it, or after 5 s at most.
                    if (draining != null) {
                        drainAwaitOk.clear(); drainAwaitOk += activeIds.values; drainAwaitOk += statsBatches.keys
                        drainAwaitEnd.clear()
                        drainJob?.cancel()
                        drainJob = scope.launch(serial) { delay(5_000); closeDraining() }
                        if (drainAwaitOk.isEmpty()) closeDraining()
                    }
                    // "unverified": MFP couldn't check the key this time; docs say reconnect after a few seconds.
                    // Once per connection, through connect() so it counts against the admissions cap, and
                    // backing off if it keeps happening.
                    if (auth == "unverified") {
                        val wait = minOf(300_000L, Random.nextLong(3_000, 5_000) shl minOf(unverifiedStreak, 6)) + Random.nextLong(0, 1_000)
                        unverifiedStreak++
                        Log.w(TAG, "feed auth unverified, reconnecting in ${wait / 1000}s")
                        reconnectJob?.cancel()
                        reconnectJob = scope.launch(serial) { delay(wait); if (myGen == gen && !paused) connect() }
                    } else if (auth == "authenticated") unverifiedStreak = 0
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch(serial) {
                    if (myGen == gen) handle(text)
                    else if (webSocket === draining) handleDraining(text)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Complete the close handshake; onClosed follows with the same code.
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch(serial) {
                    if (webSocket === draining) draining = null
                    else if (myGen == gen) onDrop(null, code, reason)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // A refused upgrade carries {"error":{"code","message"}} like the REST API.
                val err = response?.let { r -> runCatching { r.body?.string() }.getOrNull() }
                    ?.let { runCatching { restJson.parseToJsonElement(it).jsonObject.obj("error")?.str("code") }.getOrNull() }
                scope.launch(serial) {
                    if (webSocket === draining) draining = null
                    else if (myGen == gen) {
                        Log.w(TAG, "failure ${response?.code ?: ""} ${err ?: ""}: ${t.message}")
                        onDrop(response, null, err)
                    }
                }
            }
        })
    }

    private fun closeDraining() {
        drainJob?.cancel()
        draining?.close(1000, "replaced")
        draining = null
        drainAwaitOk.clear(); drainAwaitEnd.clear()
    }

    /** A replacement subscription finished its snapshot (or ended, or was refused): nothing more to wait for from it. */
    private fun drainEnded(id: Int) {
        if (draining == null) return
        drainAwaitOk.remove(id); drainAwaitEnd.remove(id)
        maybeCloseDraining()
    }

    /** Every replacement subscription answered and every snapshot boundary passed: the old socket can go. */
    private fun maybeCloseDraining() {
        if (draining != null && drainJob?.isActive == true && drainAwaitOk.isEmpty() && drainAwaitEnd.isEmpty()) closeDraining()
    }

    /**
     * Frames from a socket being drained: market events to bridge the gap until the replacement is
     * live, and answers to history requests it was already sent.
     */
    private fun handleDraining(text: String) {
        val f = runCatching { restJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when (f.str("op")) {
            "events" -> f.arr("events").forEach { (it as? JsonObject)?.let(::onEvent) }
            "res" -> f.long("id")?.toInt()?.let { id -> pingSent.remove(id); oneShots.remove(id)?.complete(f["result"]) }
            "err" -> historyRefused(f, text)
        }
    }

    /**
     * The socket went away. [upgrade] is set when the upgrade itself was refused, [closeCode] when an
     * open socket was closed; [reason] is MFP's error code for either. Key, compression and bad-request
     * errors are permanent until the key changes, so they stop here instead of looping.
     */
    private fun onDrop(upgrade: Response?, closeCode: Int?, reason: String?) {
        ws = null
        _live.value = false
        // The replacement died: the socket being drained (if any) stays the source until another one is live.
        drainJob?.cancel(); drainAwaitOk.clear(); drainAwaitEnd.clear()
        val status = upgrade?.code
        val permanent = when {
            status == 400 || closeCode == 4003 -> "MFP refused the feed: ${reason ?: "compression_required"} (permessage-deflate)"
            status == 401 || status == 403 || closeCode == 4001 || closeCode == 4002 ->
                if (key == null || reason == "api_key_required") "Market data needs an API key: add a live key (fp_live_…) in Settings"
                else "Market data refused the API key (${reason ?: "invalid_api_key"}): use a live read-only or trading key"
            else -> null
        }
        if (permanent != null) {
            Log.e(TAG, permanent)
            _blocked.value = permanent
            reconnectJob?.cancel()
            closeDraining()
            return
        }
        if (paused || refs.isEmpty()) return
        // Seconds or an HTTP date.
        val retryAfter = streamRetryAfterMs(upgrade?.header("Retry-After"))
        // 5 sockets per key: another device or window holds them. Wait a while rather than hammer.
        // MFP: don't reconnect in a loop on it. 1, 2, 4, 8 minutes, then every 15, and say so once.
        val tooMany = closeCode == 4029 || reason == "too_many_connections"
        if (tooMany) tooManyStreak++ else tooManyStreak = 0
        val base = minOf(30_000L, 500L shl minOf(attempt, 6))
        val crowded = minOf(15 * 60_000L, 60_000L shl minOf(tooManyStreak - 1, 4))
        val backoff = maxOf(retryAfter ?: 0L, if (tooMany) crowded else base) + Random.nextLong(0, 3_000)
        if (tooMany) {
            Log.w(TAG, "too many market sockets on this key (max 5), try $tooManyStreak, retrying in ${backoff / 1000}s")
            if (tooManyStreak == 3 && noticed.add("too_many_connections"))
                _notices.tryEmit("Market data: this API key already has 5 sockets open (another device or app). Retrying every few minutes; close one or use another key")
        }
        attempt++
        reconnectJob = scope.launch(serial) { delay(backoff); connect() }
    }

    private fun send(sub: Sub) {
        val socket = ws ?: return
        if (sub in rejected) return
        // Batched per provider; several acquires in a row go out as one change.
        if (sub.channel == "marketStats") { scheduleRebatch(); return }
        val id = nextId++
        activeIds[sub] = id
        idToSub[id] = sub
        subSentAt[sub] = System.currentTimeMillis()
        val payload = buildJsonObject {
            put("symbols", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(sub.coin)) })
            put("providers", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(sub.provider)) })
            if (sub.interval != null) {
                put("intervals", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(sub.interval)) })
                put("historyLimit", 0)
            }
        }
        socket.send(buildJsonObject {
            put("op", "sub"); put("id", id); put("channel", sub.channel); put("payload", payload)
        }.toString())
        if (sub.channel == "candles" && sub.interval != null) loadChartHistory(sub)
    }

    /** Re-batch marketStats shortly: a screen acquiring a hundred markets makes one change, not a hundred. */
    private fun scheduleRebatch(delayMs: Long = 300) {
        val due = System.currentTimeMillis() + delayMs
        // One already set to run sooner covers this change too.
        if (rebatchJob?.isActive == true && rebatchDue <= due) return
        rebatchJob?.cancel()
        rebatchDue = due
        rebatchJob = scope.launch(serial) { delay(delayMs); rebatch() }
    }
    private var rebatchDue = 0L
    // Log throttle for stats values blanked by null patches (see onEvent).
    private var statsCleared = 0
    private var statsClearLoggedAt = 0L

    /**
     * Bring the marketStats subscriptions in line with [refs]: per provider, batches of up to
     * [STATS_BATCH] symbols. Batches whose symbols are all still wanted and that are full stay as
     * they are; the rest are dropped and their symbols, with any new ones, go out in fresh batches.
     * Stream thread.
     */
    private fun rebatch() {
        rebatchJob?.cancel()
        val socket = ws?.takeIf { _live.value } ?: return
        val want = refs.keys.filter { it.channel == "marketStats" && it !in rejected }
            .groupBy({ it.provider }, { it.coin }).mapValues { it.value.toSortedSet() }
        val byProvider = statsBatches.entries.groupBy({ it.value.first }, { it.key to it.value.second })
        var dropped = 0; var sent = 0; var symbols = 0
        for (provider in want.keys + byProvider.keys) {
            val wanted = want[provider].orEmpty()
            val batches = byProvider[provider].orEmpty()
            val covered = batches.flatMap { it.second }.toSet()
            if (covered == wanted) continue
            val pending = wanted.toMutableSet()
            // Kept: full batches with nothing released. New symbols then don't reshuffle the rest.
            val keep = batches.filter { (_, coins) -> coins.size >= STATS_BATCH && wanted.containsAll(coins) }
            keep.forEach { pending -= it.second.toSet() }
            for ((id, _) in batches) if (keep.none { it.first == id }) {
                statsBatches.remove(id)
                drainAwaitOk.remove(id); drainAwaitEnd.remove(id)
                socket.send("""{"op":"unsub","id":$id}""")
                dropped++
            }
            for (chunk in pending.sorted().chunked(STATS_BATCH)) {
                val id = nextId++
                statsBatches[id] = provider to chunk
                sent++; symbols += chunk.size
                if (draining != null && drainJob?.isActive == true) drainAwaitOk += id
                socket.send(buildJsonObject {
                    put("op", "sub"); put("id", id); put("channel", "marketStats")
                    put("payload", buildJsonObject {
                        put("symbols", buildJsonArray { chunk.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                        put("providers", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(provider)) })
                    })
                }.toString())
            }
        }
        if (dropped + sent > 0) Log.i(TAG, "marketStats rebatch: $dropped batches dropped, $sent sent ($symbols symbols), ${statsBatches.size} open")
    }

    /** Tell the user once per reason that a subscription was refused (Repo shows it as a message). */
    private fun notice(why: String, what: String) {
        if (!noticed.add(why)) return
        _notices.tryEmit("Market data: $what refused ($why)")
    }

    /** An `end` frame: resubscribe after 2 s, doubling while they keep coming, up to 60 s. */
    private fun endBackoff(key: String): Long {
        val now = System.currentTimeMillis()
        if (now - (endAt[key] ?: 0L) > 120_000) endCount.remove(key)
        val n = endCount[key] ?: 0
        endCount[key] = n + 1; endAt[key] = now
        return minOf(60_000L, 2_000L shl minOf(n, 5)) + Random.nextLong(0, 500)
    }

    /**
     * Fetch 500 bars for a chart's candle feed and lay them under the live bars. Retries until it
     * lands: a turned-down request used to leave the chart on old bars until the app restarted.
     */
    private fun loadChartHistory(sub: Sub) {
        val iv = sub.interval ?: return
        val key = candleKey(sub.provider, sub.coin, iv)
        // Bars from before a pause would draw a wrong chart until the history lands: show none instead.
        val ms = intervalMs(iv)
        // Published at once, not on the next 100 ms tick: the chart is on screen waiting for them.
        // A closed chart's bars from this run, else the ones kept on disk from an earlier one.
        if (key !in candlesBuf) (parked.remove(key) ?: barsFromDisk(key, ms))?.let { candlesBuf[key] = it; dirtyCandles += key; flush() }
        val have = candlesBuf[key]
        val last = have?.lastEntry()?.value
        // Plenty of bars in hand and under 400 behind: keep them on screen and ask only for the bars
        // since the last one (MFP: "backfill only the candles you are missing"). The answer is small
        // and quick, where a fresh 500 bars every time left the chart blank while it loaded.
        val from = if (have != null && last != null && ms != null && have.size >= 100 && System.currentTimeMillis() - last.openTime < 400 * ms) last.openTime - 2 * ms else null
        if (from == null && last != null && ms != null && System.currentTimeMillis() - last.openTime > 2 * ms) {
            candlesBuf.remove(key); dirtyCandles += key; historyHeld.remove(key)
        }
        historyJobs[key]?.cancel()
        historyJobs[key] = scope.launch {
            var landed = false
            for (attempt in 0 until 6) {
                val list = requestHistory(sub.provider, sub.coin, iv, 500, startTime = from)
                if (list != null) {
                    withContext(serial) {
                        if (sub in refs) {
                            if (from != null) mergeTail(key, list) else mergeHistory(key, list)
                            if (list.isNotEmpty()) { historyHeld += key; saveBars(key, candlesBuf[key]?.values) }
                        }
                    }
                    landed = true
                    break
                }
                // The provider itself failed it (or the app paused): asking again now changes nothing.
                if (System.currentTimeMillis() < (providerFailedUntil[key] ?: 0L) || paused) break
                delay(1_000L * (attempt + 1))
            }
            withContext(serial) {
                // The gap could not be filled: bars with a hole in them are worse than none. The audit loads the lot.
                if (!landed && from != null && sub in refs) { candlesBuf.remove(key); dirtyCandles += key; historyHeld.remove(key) }
                val now = System.currentTimeMillis()
                // Still behind after a fresh load: the market is quiet or shut, so look again much later.
                val l = candlesBuf[key]?.lastEntry()?.value
                val quiet = key !in historyHeld || (ms != null && (l == null || behind(l, ms, now)))
                auditAt[key] = maxOf(providerFailedUntil[key] ?: 0L, now + if (quiet) 300_000 else 60_000)
            }
        }
    }

    /** History is the truth for its span: bars older than it are from before a gap and go. */
    private fun mergeHistory(key: String, list: List<Candle>) {
        if (list.isEmpty()) return
        val map = candlesBuf.getOrPut(key) { TreeMap() }
        map.headMap(list.first().openTime).clear()
        val lastT = list.last().openTime
        // The forming bar may already have newer live updates than the snapshot; keep those.
        for (c in list) if (c.openTime < lastT || c.openTime !in map) map[c.openTime] = c
        dirtyCandles += key
    }

    /** Bars since the last one held: laid over the end of the series, older bars untouched. */
    private fun mergeTail(key: String, list: List<Candle>) {
        if (list.isEmpty()) return
        val map = candlesBuf.getOrPut(key) { TreeMap() }
        val lastT = list.last().openTime
        for (c in list) if (c.openTime < lastT || c.openTime !in map) map[c.openTime] = c
        while (map.size > MAX_CANDLES) map.pollFirstEntry()
        dirtyCandles += key
    }

    /** The last bar ended over 30 s ago, so at least one candle is missing. */
    private fun behind(last: Candle, ms: Long, now: Long) = now - (last.openTime + ms) > 30_000

    /**
     * Every 5 s: reload a chart's history when its bars fall behind the clock (a stalled feed or a gap
     * after a reconnect), or when the forming candle sits over 1.5% from the venue's mark for 20 s.
     * The venue's own mark, not the book mid that real-time mode puts in [marks]: on mid-priced
     * venues the mid can sit apart from the traded candle without anything being wrong.
     */
    private fun audit(now: Long) {
        for (sub in activeIds.keys.toList()) {
            val iv = sub.interval ?: continue
            if (sub.channel != "candles") continue
            val ms = intervalMs(iv) ?: continue
            val key = candleKey(sub.provider, sub.coin, iv)
            if (historyJobs[key]?.isActive == true || now < (auditAt[key] ?: 0)) continue
            // A provider that failed this series isn't "behind": it is left alone until the mark runs out.
            if (now < (providerFailedUntil[key] ?: 0L)) continue
            val last = candlesBuf[key]?.lastEntry()?.value
            val mark = venueBuf[sub.feed] ?: marksBuf[sub.feed]
            val drift = last != null && mark != null && mark > 0 && last.openTime + ms > now && abs(last.c / mark - 1) > 0.005
            if (drift) mismatchSince.getOrPut(key) { now } else mismatchSince.remove(key)
            val stale = last == null || behind(last, ms, now)
            // History failed or came back empty: the live feed keeps the last bar current, so it never
            // looks behind, and the chart sat on one or two candles until the market was reopened.
            val missing = key !in historyHeld
            if (stale || missing || (drift && now - (mismatchSince[key] ?: now) >= 10_000)) {
                Log.i(TAG, "reloading candles $key: " + if (stale) "behind" else if (missing) "no history yet" else "off the live price")
                mismatchSince.remove(key)
                auditAt[key] = now + 60_000
                loadChartHistory(sub)
            }
        }
    }

    private fun handle(text: String) {
        lastFrameAt = System.currentTimeMillis()
        val f =runCatching { restJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when (f.str("op")) {
            "events" -> f.arr("events").forEach { (it as? JsonObject)?.let(::onEvent) }
            "res" -> {
                val id = f.long("id")?.toInt() ?: return
                // Ping replies carry the server's time: keep the clock offset for UTC day boundaries.
                pingSent.remove(id)?.let { sent ->
                    // How long since MFP's own upstream heard anything; absent = unknown.
                    upstreamAgeMs = f.long("upstreamReadAgeMs")
                    val server = f.long("result") ?: return
                    val now = System.currentTimeMillis()
                    ServerClock.offset = server - (sent + now) / 2
                    return
                }
                oneShots.remove(id)?.complete(f["result"])
            }
            "end" -> {
                val id = f.long("id")?.toInt() ?: return
                drainEnded(id)
                // A stats batch ended: drop it and let the re-batch send its symbols again, after the backoff.
                statsBatches.remove(id)?.let { (provider, _) ->
                    scheduleRebatch(endBackoff("marketStats|$provider"))
                    return
                }
                val sub = idToSub.remove(id) ?: return
                activeIds.remove(sub)
                // Resubscribed after a backoff (2 s, doubling while it keeps ending, 60 s at most), not in a tight loop.
                val wait = endBackoff("${sub.channel}|${sub.feed}|${sub.interval ?: ""}")
                val myGen = gen
                scope.launch(serial) {
                    delay(wait)
                    if (myGen == gen && _live.value && refs.containsKey(sub) && sub !in activeIds) send(sub)
                }
            }
            "sub_ok" -> {
                val id = f.long("id")?.toInt() ?: return
                if (drainAwaitOk.remove(id)) {
                    // Only subscriptions that announce a snapshot boundary are waited for.
                    val boundary = f["snapshotBoundary"]
                    val has = boundary != null && boundary !is JsonNull && (boundary as? kotlinx.serialization.json.JsonPrimitive)?.content != "false"
                    if (has) drainAwaitEnd += id
                    maybeCloseDraining()
                }
            }
            "snapshot_end" -> f.long("id")?.toInt()?.let { drainEnded(it) }
            // Server is replacing this socket: open the replacement first, then let this one go.
            "draining" -> if (draining == null) { Log.i(TAG, "server draining, opening a replacement"); connect(keepOld = true) }
            "sub_err" -> {
                // A rejected filter or a full connection (256 subs, 64 leases): don't re-send it on every
                // stale check. It is tried again after a release or on the next connection.
                val id = f.long("id")?.toInt()
                id?.let { drainEnded(it) }
                val sub = id?.let { idToSub.remove(it) }
                val err = f.obj("error")
                val why = err?.str("reason") ?: err?.str("code") ?: err?.str("message") ?: "rejected"
                if (sub != null) { activeIds.remove(sub); rejected[sub] = why }
                // A refused stats batch: its symbols are held back like a single refused subscription.
                val batch = id?.let { statsBatches.remove(it) }
                batch?.let { (provider, coins) -> coins.forEach { rejected[Sub("marketStats", provider, it)] = why } }
                val what = sub?.let { "${it.channel} ${it.feed}" } ?: batch?.let { "marketStats ${it.first} (${it.second.size} markets)" } ?: "a subscription"
                Log.w(TAG, "subscription refused $what: $why")
                notice(why, what)
            }
            "err" -> historyRefused(f, text)
        }
    }

    private fun onEvent(e: JsonObject) {
        val provider = e.str("provider") ?: return
        val coin = e.str("symbol") ?: return
        val key = feedKey(provider, coin)
        val now = System.currentTimeMillis()
        lastAnyEventAt = now
        if (e.str("type") == "tick" || e.str("type") == "book") { feedEventAt[key] = now; quietProbed = false }
        when (e.str("type")) {
            "tick" -> if (e.str("kind") == "mark" && e.dbl("price")?.also { venueBuf[key] = it; dirty += "vmarks" } != null &&
                realtime && System.currentTimeMillis() - (bookMidAt[key] ?: 0) < 3_000) {
                // The book is fresher; ignore mark ticks while it keeps flowing.
            } else if (e.str("kind") == "mark") {
                // A zero is "no price yet" (closed or idle market), never a price to mark a position at.
                marksBuf[key] = e.dbl("price")?.takeIf { it > 0 } ?: return; dirty += "marks"
            } else if (key !in marksBuf && e.str("kind") == "mid") {
                marksBuf[key] = e.dbl("price")?.takeIf { it > 0 } ?: return; dirty += "marks"
            }
            "book" -> {
                val b = Book(levels(e, "bids"), levels(e, "asks"), e.long("time") ?: 0)
                booksBuf[key] = b
                dirty += "books"
                val bid = b.bids.firstOrNull()?.px
                val ask = b.asks.firstOrNull()?.px
                if (realtime && bid != null && ask != null && bid > 0 && ask > 0) {
                    marksBuf[key] = (bid + ask) / 2; dirty += "marks"
                    bookMidAt[key] = System.currentTimeMillis()
                }
            }
            "trade" -> {
                // Newest first, in trade time: a resubscribe replays recent trades, which may be older than
                // ones already shown. Ids are unique per provider and symbol (one buffer each).
                val q = tradesBuf.getOrPut(key) { ArrayDeque() }
                val id = e.str("tradeId") ?: return
                if (q.any { it.id == id }) return
                val t = e.long("time") ?: 0
                // Full and older than everything kept: it was shown and dropped already, or would be dropped at once.
                if (t > 0 && q.size >= MAX_TRADES && t < q.last().time) return
                val at = if (t <= 0) 0 else q.indexOfFirst { it.time < t }.let { if (it < 0) q.size else it }
                q.add(at, Trade(id, e.str("side") == "buy", e.dbl("price") ?: 0.0, e.dbl("size") ?: 0.0, t))
                while (q.size > MAX_TRADES) q.removeLast()
                dirty += "trades"
            }
            "candle" -> {
                val iv = e.str("interval") ?: return
                // Events still in flight after a release would bring back a few stale bars that nothing clears.
                if (Sub("candles", provider, coin, iv) !in refs) return
                putCandle(candleKey(provider, coin, iv), e)
            }
            "marketStats" -> {
                val old = statsBuf[key] ?: Stats()
                if (e.dbl("markPx") != null) statsPxAt[key] = System.currentTimeMillis()
                fun d(k: String, prev: Double?) = if (!e.containsKey(k)) prev else if (e[k] is JsonNull) null else e.dbl(k)
                val s = Stats(
                    markPx = d("markPx", old.markPx),
                    change24hPct = d("change24hPct", old.change24hPct),
                    fundingRate = d("fundingRate", old.fundingRate),
                    fundingIntervalHours = d("fundingIntervalHours", old.fundingIntervalHours),
                    nextFundingTime = d("nextFundingTime", old.nextFundingTime?.toDouble())?.toLong(),
                    openInterestUsd = d("openInterestUsd", old.openInterestUsd),
                    dayNtlVlm = d("dayNtlVlm", old.dayNtlVlm),
                    fundingHourly = d("fundingHourly", old.fundingHourly),
                    fundingSnapshot = when (val fs = e["fundingSnapshot"]) {
                        null -> old.fundingSnapshot
                        is JsonObject -> {
                            // A patch of the snapshot follows the same rules: omitted keeps, null clears.
                            val o = old.fundingSnapshot ?: Stats.FundingSnapshot()
                            fun sd(k: String, prev: Double?) = if (!fs.containsKey(k)) prev else if (fs[k] is JsonNull) null else fs.dbl(k)
                            fun sl(k: String, prev: Long?) = if (!fs.containsKey(k)) prev else if (fs[k] is JsonNull) null else fs.long(k)
                            Stats.FundingSnapshot(
                                fundingRate = sd("fundingRate", o.fundingRate),
                                fundingPrice = sd("fundingPrice", o.fundingPrice),
                                fundingIntervalHours = sd("fundingIntervalHours", o.fundingIntervalHours),
                                nextFundingTime = sl("nextFundingTime", o.nextFundingTime),
                                observedAt = sl("observedAt", o.observedAt),
                                fundingPriceKind = if (!fs.containsKey("fundingPriceKind")) o.fundingPriceKind else fs.str("fundingPriceKind"),
                            )
                        }
                        else -> null
                    },
                )
                statsBuf[key] = s
                dirty += "stats"
                // For the log: a value the list was showing that a null patch has just blanked.
                val gone = listOfNotNull("markPx".takeIf { old.markPx != null && s.markPx == null }, "change24hPct".takeIf { old.change24hPct != null && s.change24hPct == null },
                    "dayNtlVlm".takeIf { old.dayNtlVlm != null && s.dayNtlVlm == null }, "openInterestUsd".takeIf { old.openInterestUsd != null && s.openInterestUsd == null })
                if (gone.isNotEmpty()) {
                    statsCleared += gone.size
                    if (now - statsClearLoggedAt > 60_000) {
                        Log.w(TAG, "marketStats: $statsCleared values cleared by null patches since the last line (latest $key: ${gone.joinToString()})")
                        statsClearLoggedAt = now; statsCleared = 0
                    }
                }
                val oi = s.openInterestUsd
                if (oi != null && e.containsKey("openInterestUsd")) {
                    val list = oiBuf.getOrPut(key) { ArrayList() }
                    val t = e.long("time") ?: System.currentTimeMillis()
                    if (list.isEmpty() || list.last().time < t) {
                        list += OiPoint(t, oi)
                        if (list.size > MAX_OI) list.subList(0, list.size - MAX_OI).clear()
                        dirtyOi += key
                    }
                }
            }
        }
    }

    private fun putCandle(key: String, c: JsonObject) {
        val t = c.long("openTime") ?: return
        val map = candlesBuf.getOrPut(key) { TreeMap() }
        map[t] = Candle(t, c.dbl("open") ?: 0.0, c.dbl("high") ?: 0.0, c.dbl("low") ?: 0.0, c.dbl("close") ?: 0.0, c.dbl("volume") ?: 0.0)
        while (map.size > MAX_CANDLES) map.pollFirstEntry()
        dirtyCandles += key
    }

    private fun levels(e: JsonObject, side: String) = e.arr(side).mapNotNull {
        val o = it as? JsonObject ?: return@mapNotNull null
        Level(o.dbl("px") ?: return@mapNotNull null, o.dbl("sz") ?: 0.0)
    }

    private fun flush() {
        if (dirtyCandles.isNotEmpty()) {
            // Copying every chart's 1,500 bars ten times a second was most of the app's garbage.
            _candles.value = HashMap(_candles.value).apply {
                for (k in dirtyCandles) { val b = candlesBuf[k]; if (b != null) put(k, b.values.toList()) else remove(k) }
            }
            dirtyCandles.clear()
        }
        if (dirtyOi.isNotEmpty()) {
            _oi.value = HashMap(_oi.value).apply { for (k in dirtyOi) { val b = oiBuf[k]; if (b != null) put(k, b.toList()) } }
            dirtyOi.clear()
        }
        if (dirty.isEmpty()) return
        if ("marks" in dirty) _marks.value = HashMap(marksBuf)
        if ("vmarks" in dirty) _venueMarks.value = HashMap(venueBuf)
        if ("stats" in dirty) _stats.value = HashMap(statsBuf)
        if ("books" in dirty) _books.value = HashMap(booksBuf)
        if ("trades" in dirty) _trades.value = tradesBuf.mapValues { it.value.toList() }
        dirty.clear()
    }
}

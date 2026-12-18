package com.alex.mfppro.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlin.random.Random

private const val TAG = "AccountStream"
private const val LIVE_STREAM = "wss://account-stream.myfundedperpetuals.com/v1/stream"
private const val SANDBOX_STREAM = "wss://account-stream.myfundedperpetuals.com/v1/sandbox/stream"
// MFP heartbeats every 15 s and drops a client silent for 45 s: ping well inside that, give up after 30 s.
private const val PING_MS = 10_000L
private const val SILENCE_MS = 30_000L
private const val PROBE_MS = 2_500L
/** Pages of GET /v1/fills (100 each) read back when catching up fills missed while disconnected. */
private const val CATCHUP_PAGES = 3

/** A position MFP closed, with its close_reason ("liquidation", ...); [replay] when resent after a reconnect. */
data class PositionClosed(val position: Position, val reason: String?, val replay: Boolean)

data class AccountState(
    val account: Account,
    val positions: Map<String, Position> = emptyMap(),
    val orders: Map<String, Order> = emptyMap(),
    val lockedOut: Boolean = false,
)

enum class Conn { Off, Connecting, Live, Reconnecting, AuthFailed }

/**
 * One authenticated socket for every account the key reaches. Keeps the
 * stream id, last seq and last time so a reconnect resumes without a gap.
 * All state changes run on a single-threaded dispatcher.
 */
class AccountStream(
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    /** Where the last processed fill id per account is kept across restarts (null: catch-up off). */
    private val prefs: Prefs? = null,
    /** GET /v1/fills, newest first: (key, accountId, cursor) -> page. Used to catch up missed fills. */
    private val fillPage: (suspend (key: String, accountId: String, cursor: String?) -> FillPage)? = null,
) {
    private val serial = Dispatchers.IO.limitedParallelism(1)

    private val _accounts = MutableStateFlow<Map<String, AccountState>>(emptyMap())
    val accounts = _accounts.asStateFlow()
    private val _conn = MutableStateFlow(Conn.Off)
    val conn = _conn.asStateFlow()
    /**
     * Fills in GET /v1/fills shape. Ones resent after a reconnect carry "_replay": true, ones read back
     * from REST after a gap "_catchup": true: both happened while away and must not alert as new.
     */
    private val _fills = MutableSharedFlow<JsonObject>(extraBufferCapacity = 256)
    val fills = _fills.asSharedFlow()

    /** Positions MFP closed, with the reason (a liquidation alerts from here too). */
    private val _closed = MutableSharedFlow<PositionClosed>(extraBufferCapacity = 16)
    val positionClosed = _closed.asSharedFlow()

    /** Last raw account JSON per account: partial `account` events merge over it instead of wiping fields. */
    private val rawAccounts = HashMap<String, JsonObject>()
    /** Last fill id processed per account (persisted), and latest_fill ids seen in this connection's snapshots. */
    private val lastFillIds: MutableMap<String, String> = HashMap(prefs?.lastFillIds ?: emptyMap())
    private val snapLatest = HashMap<String, String>()
    private val catchingUp = HashSet<String>()
    /**
     * Fills replayed before snapshot_end, newest per account: held back from [lastFillIds] until the
     * snapshot's latest_fill has been checked, or the check would see the replay's last fill as already
     * processed and never read back older ones the ~100 s replay missed. Null outside a fresh snapshot.
     */
    private var heldFills: HashMap<String, String>? = null
    /** This connection asked to resume with since=, so MFP replays what was missed (and says if it could). */
    private var connHadSince = false
    /** Code of an error frame on this connection, shown if the server then closes it. */
    private var lastErrorCode: String? = null
    /** Until when a server Retry-After holds reconnects back. */
    private var holdUntil = 0L

    private var key: String? = null
    private var ws: WebSocket? = null
    private var gen = 0
    private var streamId: String? = null
    private var lastSeq = 0L
    private var lastTime = 0L
    private var lastFrameAt = 0L
    private var lastPingAt = 0L
    private var pingSentAt = 0L
    private var frameAt = 0L
    private var probeAt = 0L
    private var pingId = 1
    private var attempt = 0
    private var reconnectJob: Job? = null
    private var building: MutableMap<String, AccountState>? = null

    private val _rtt = MutableStateFlow<Long?>(null)
    val rtt = _rtt.asStateFlow()

    /** False while MFP's heartbeat says it lost its own data source: events may be delayed. */
    private val _upstream = MutableStateFlow(true)
    val upstream = _upstream.asStateFlow()

    // Fill ids already passed on: a reconnect replays recent fills, which must not alert twice.
    private val seenFills = object : LinkedHashMap<String, Unit>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > 500
    }

    /** MFP price alerts as they fire (the event's "alert" object), once per fire_id. */
    private val _priceAlerts = MutableSharedFlow<JsonObject>(extraBufferCapacity = 16)
    val priceAlerts = _priceAlerts.asSharedFlow()
    // A fresh connection can repeat a fire from up to 10 s earlier, and resume replays them.
    private val seenAlerts = object : LinkedHashMap<String, Unit>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > 200
    }

    /** Server notices and refusals worth showing once (accounts_truncated, an upgrade error code). */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices = _notices.asSharedFlow()

    // Ping every 10s; no frame for 30s (or 2.5s after a probe) means the socket is dead.
    init {
        scope.launch(serial) {
            while (isActive) {
                delay(500)
                val socket = ws ?: continue
                val now = System.currentTimeMillis()
                val probeFailed = probeAt > 0 && lastFrameAt < probeAt && now - probeAt > PROBE_MS
                if (probeFailed || now - lastFrameAt > SILENCE_MS) {
                    Log.w(TAG, "socket silent, reconnecting")
                    probeAt = 0
                    reconnectNow()
                } else if (_conn.value == Conn.Live && now - lastPingAt >= PING_MS) {
                    lastPingAt = now; pingSentAt = now
                    socket.send("""{"op":"ping","id":${pingId++}}""")
                }
            }
        }
    }

    /** Check right now whether the socket still answers (foreground, network change). */
    fun probe() = scope.launch(serial) {
        val socket = ws ?: return@launch
        // A socket still connecting has nothing to answer with yet; the silence check covers it.
        if (_conn.value != Conn.Live) return@launch
        val now = System.currentTimeMillis()
        probeAt = now; lastPingAt = now; pingSentAt = now
        socket.send("""{"op":"ping","id":${pingId++}}""")
    }

    /** Drop the socket and reconnect with the resume cursor (network switched). */
    fun reconnect() = scope.launch(serial) {
        // A server Retry-After still running: asking again early only extends it.
        if (reconnectJob?.isActive == true && System.currentTimeMillis() < holdUntil) return@launch
        if (key != null && _conn.value != Conn.AuthFailed) { attempt = 0; reconnectNow() }
    }

    /**
     * Drop the resume cursor and take a fresh snapshot of every account (manual refresh,
     * or back from a long stay in the background). Also retries after an auth failure.
     */
    fun resync() = scope.launch(serial) {
        if (key == null) return@launch
        streamId = null; lastSeq = 0; lastTime = 0
        building = null
        attempt = 0
        reconnectNow()
    }

    /** The accounts as last seen with this key, shown until the first snapshot replaces them (null: none kept). */
    @Volatile var restore: ((apiKey: String) -> Map<String, AccountState>)? = null
    private val _restored = MutableStateFlow(false)
    /**
     * True while [accounts] still holds the picture kept from the last run: shown at once, but nothing
     * should act or alert on it until the stream's snapshot has replaced it.
     */
    val restored = _restored.asStateFlow()

    fun start(apiKey: String) = scope.launch(serial) {
        if (key != apiKey) {
            key = apiKey
            streamId = null; lastSeq = 0; lastTime = 0
            val kept = runCatching { restore?.invoke(apiKey) }.getOrNull().orEmpty()
            _accounts.value = kept
            _restored.value = kept.isNotEmpty()
            rawAccounts.clear()
        }
        reconnectNow()
    }

    fun stop() = scope.launch(serial) {
        key = null
        reconnectJob?.cancel()
        gen++
        ws?.close(1000, null); ws = null
        _upstream.value = true
        _conn.value = Conn.Off
        _accounts.value = emptyMap()
        _restored.value = false
        rawAccounts.clear()
    }

    /**
     * Close the socket but keep the resume cursor (app went to background).
     * [still] is checked on the stream's own thread, so a pause that races a
     * later resume (process thawed with both pending) does nothing.
     */
    fun pause(still: () -> Boolean = { true }) = scope.launch(serial) {
        if (!still()) return@launch
        reconnectJob?.cancel()
        gen++
        ws?.close(1000, "background"); ws = null
        if (key != null) _conn.value = Conn.Reconnecting
    }

    /** Called when the app returns to the foreground; [fresh] forces a new socket (been away a while). */
    fun resume(fresh: Boolean = false, keepHealthy: Boolean = false) = scope.launch(serial) {
        if (key == null || _conn.value == Conn.AuthFailed) return@launch
        // A reconnect is already scheduled: leave it, unless back after a long absence and it is only our own
        // backoff (a server Retry-After is always waited out).
        if (reconnectJob?.isActive == true && (!fresh || System.currentTimeMillis() < holdUntil)) return@launch
        val healthy = ws != null && _conn.value == Conn.Live && System.currentTimeMillis() - lastFrameAt <= SILENCE_MS
        if ((fresh && !(keepHealthy && healthy)) || !healthy && (ws == null || System.currentTimeMillis() - lastFrameAt > SILENCE_MS)) {
            attempt = 0
            reconnectNow()
        } else probe()
    }

    private fun reconnectNow() {
        val k = key ?: return
        reconnectJob?.cancel()
        gen++
        ws?.cancel(); ws = null
        probeAt = 0
        // Cut off mid-snapshot: a resume would never finish it and nothing would publish again
        // (state frozen while the badge says Live). Start over with a fresh snapshot.
        if (building != null) { building = null; streamId = null }
        val myGen = gen
        val base = if (k.startsWith("fp_test_")) SANDBOX_STREAM else LIVE_STREAM
        val url = streamId?.let { "$base?resume=$it&last_seq=$lastSeq&since=$lastTime" } ?: base
        connHadSince = streamId != null
        snapLatest.clear()
        heldFills = null
        lastErrorCode = null
        _conn.value = if (_accounts.value.isEmpty()) Conn.Connecting else Conn.Reconnecting
        lastFrameAt = System.currentTimeMillis()
        val req = Request.Builder().url(url).header("Authorization", "Bearer $k").build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                // Stamped on arrival: the round trip shown should not include the wait behind other frames.
                val at = System.currentTimeMillis()
                scope.launch(serial) { if (myGen == gen) { frameAt = at; handle(text) } }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Answer the server's close so onClosed follows with its code (1012, 4001, 4008, 4013...).
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch(serial) { if (myGen == gen) onDrop(code, null, reason) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // A refused upgrade carries {"error":{"code","message"}} like the REST API.
                val err = response?.let { r -> runCatching { r.body?.string() }.getOrNull() }
                    ?.let { runCatching { restJson.parseToJsonElement(it).jsonObject.obj("error")?.str("code") }.getOrNull() }
                // A socket this client replaced itself fails with "Socket closed": not worth a warning.
                scope.launch(serial) {
                    if (myGen != gen) return@launch
                    Log.w(TAG, "failure ${response?.code ?: ""} ${err ?: ""}: ${t.message}")
                    onDrop(null, response, err)
                }
            }
        })
    }

    private fun onDrop(closeCode: Int?, upgrade: Response?, reason: String? = null) {
        ws = null
        val status = upgrade?.code
        // 401: bad, revoked or other-environment key; 403: sandbox access lapsed; 4001: revoked mid-stream.
        // None of these heal by retrying the same key.
        if (closeCode == 4001 || status == 401 || status == 403) {
            _conn.value = Conn.AuthFailed
            // The close reason, and the code of an error frame that came just before the close.
            val why = listOfNotNull(reason?.ifBlank { null }, lastErrorCode).distinct().joinToString(", ").ifBlank { null }
            _notices.tryEmit(when {
                why?.contains("sandbox_access_expired") == true -> "Sandbox access expired: it needs a challenge purchase in the last 90 days"
                key?.startsWith("fp_test_") == true -> "Account stream refused the sandbox key${why?.let { " ($it)" } ?: ""}"
                else -> "Account stream refused the API key${why?.let { " ($it)" } ?: ""}: check it in Settings"
            })
            return
        }
        if (closeCode == 4008) streamId = null // too slow: take a fresh snapshot
        // Dropped mid-snapshot: a resume would never finish it, so start over with a fresh one.
        if (building != null) { building = null; streamId = null }
        // Seconds or an HTTP date.
        val retryAfter = streamRetryAfterMs(upgrade?.header("Retry-After"))
        val base = minOf(30_000L, 500L shl minOf(attempt, 6))
        // 429/503 name a wait; add jitter so a restart doesn't bring every client back at once.
        val backoff = (retryAfter ?: base) + Random.nextLong(0, 1_000)
        holdUntil = if (retryAfter != null) System.currentTimeMillis() + backoff else 0L
        attempt++
        _conn.value = Conn.Reconnecting
        // A restart's reconnect frame may already have one waiting: this replaces it, not adds a second.
        reconnectJob?.cancel()
        reconnectJob = scope.launch(serial) {
            delay(if (closeCode == 1012) Random.nextLong(0, 1000) else backoff)
            reconnectNow()
        }
    }

    private fun handle(text: String) {
        lastFrameAt = System.currentTimeMillis()
        val f = runCatching { restJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        f.long("seq")?.let { lastSeq = it }
        f.long("time")?.let { lastTime = it }
        when (f.str("type")) {
            "hello" -> {
                val resumed = f["resumed"]?.jsonPrimitive?.booleanOrNull == true
                streamId = f.str("stream_id") ?: streamId
                attempt = 0
                if (!resumed) building = mutableMapOf()
                heldFills = if (resumed) null else HashMap()
                _upstream.value = true
                _conn.value = Conn.Live
            }
            "snapshot" -> applySnapshot(f)
            "snapshot_end" -> {
                building?.let { _accounts.value = it.toMap(); building = null }
                _restored.value = false
                // Fills missed while away: MFP says whether its replay covered them all.
                val replay = f.obj("replay")
                val complete = (replay?.get("complete") as? JsonPrimitive)?.booleanOrNull
                val incomplete = (f.arr("incomplete_accounts") + (replay?.arr("incomplete_accounts") ?: emptyList()))
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull ?: (it as? JsonObject)?.str("account_id") }.toSet()
                val held = heldFills; heldFills = null
                for ((acc, latest) in snapLatest) checkLatest(acc, latest, !connHadSince || complete != true || acc in incomplete)
                snapLatest.clear()
                // Replayed fills move the marker only now; an account being caught up moves it when that ends.
                held?.forEach { (acc, id) -> if (acc !in catchingUp) rememberFill(acc, id) }
            }
            "pong" -> _rtt.value = (frameAt - pingSentAt).coerceAtLeast(0)
            "heartbeat" -> _upstream.value = f["upstream_connected"]?.jsonPrimitive?.booleanOrNull ?: true
            // MFP restarting (a 1012 close follows): back within a second, at a random point so every
            // client doesn't return at once.
            "reconnect" -> {
                reconnectJob?.cancel()
                _conn.value = Conn.Reconnecting
                reconnectJob = scope.launch(serial) { delay(Random.nextLong(0, 1_000)); reconnectNow() }
            }
            "error" -> {
                Log.w(TAG, "error frame: $text")
                lastErrorCode = f.str("code") ?: f.obj("error")?.str("code") ?: lastErrorCode
            }
            "notice" -> {
                Log.w(TAG, "notice: $text")
                if (f.str("code") == "accounts_truncated")
                    _notices.tryEmit("This API key reaches more accounts than one stream follows: use a key limited to the accounts you trade")
            }
            "price_alert" -> {
                val a = f.obj("alert") ?: return
                val id = f.str("alert_id") ?: a.str("alert_id") ?: a.str("id")
                val fire = f.str("fire_id") ?: id?.let { "$it|${a.str("triggered_at") ?: f.str("time")}" }
                // Nothing to dedupe on: pass it on rather than risk dropping every later one.
                if (fire == null || seenAlerts.put(fire, Unit) == null) _priceAlerts.tryEmit(
                    // Resent after a reconnect: it fired while away, so it shows quietly with its own time.
                    if (f.flag("replay")) JsonObject(a + ("_replay" to JsonPrimitive(true)) +
                        (if (a.str("triggered_at") == null) f["time"]?.let { mapOf("triggered_at" to it) } ?: emptyMap() else emptyMap()))
                    else a
                )
            }
            "order" -> mutate(f) { s ->
                val o = f.obj("order")?.let { decode<Order>(it) } ?: return@mutate s
                // A modify can come back as a new order that replaces the old one: drop the old id too.
                val replaced = listOfNotNull(f.str("replaced_order_id"), f.obj("order")?.str("replaced_order_id"), f.obj("order")?.str("replaces_order_id"))
                val kept = s.orders - replaced.toSet()
                if (f.str("event") in TERMINAL || o.status in TERMINAL) s.copy(orders = kept - o.id)
                else s.copy(orders = kept + (o.id to o))
            }
            "position" -> {
                val pj = f.obj("position") ?: return
                val p = decode<Position>(pj) ?: return
                mutate(f) { s ->
                    if (f.str("event") == "closed") s.copy(positions = s.positions - p.id)
                    else s.copy(positions = s.positions + (p.id to p))
                }
                if (f.str("event") == "closed") _closed.tryEmit(PositionClosed(
                    p.copy(accountId = p.accountId.ifBlank { f.str("account_id") ?: "" }),
                    f.str("close_reason") ?: pj.str("close_reason"),
                    f.flag("replay"),
                ))
            }
            "account" -> {
                val id = f.str("account_id") ?: return
                if (f.str("event") == "removed") {
                    rawAccounts.remove(id)
                    target().remove(id); publish()
                } else mutate(f) { s ->
                    val ev = f.obj("account")
                    val locked = (f["locked_out"] as? JsonPrimitive)?.booleanOrNull ?: (ev?.get("locked_out") as? JsonPrimitive)?.booleanOrNull
                    if (ev == null) return@mutate s.copy(lockedOut = locked ?: s.lockedOut)
                    // An event may carry only what changed: merge it over the last full picture, or a decode
                    // would reset everything it leaves out (margin, balance, name, stage) to defaults.
                    val base = rawAccounts[id] ?: runCatching { restJson.encodeToJsonElement(Account.serializer(), s.account).jsonObject }.getOrNull()
                    val merged = mergeJson(base, ev)
                    val a = decode<Account>(merged) ?: return@mutate s
                    rawAccounts[id] = merged
                    s.copy(
                        account = a.copy(risk = withStreamRisk(keepFloors(a.risk, s.account.risk), ev, f)),
                        lockedOut = locked ?: s.lockedOut,
                    )
                }
            }
            "fill" -> f.obj("fill")?.let { raw ->
                val id = raw.str("id")
                if (id == null || seenFills.put(id, Unit) == null) {
                    val shaped = restShaped(raw, f)
                    // Resent after a reconnect: it happened while away and must not alert as new.
                    _fills.tryEmit(if (f.flag("replay") || raw.flag("replay")) JsonObject(shaped + ("_replay" to JsonPrimitive(true))) else shaped)
                }
                val acc = raw.str("account_id") ?: f.str("account_id")
                if (id != null && acc != null) {
                    val held = heldFills
                    if (held != null) held[acc] = id else rememberFill(acc, id)
                }
            }
        }
    }

    /**
     * A stream fill names things differently from GET /v1/fills (price / order_type / time, and the
     * account on the frame, not in the fill). Fill in the REST names so one model reads both; without
     * this every stream fill decoded with no price, type or account, and stop and liquidation alerts
     * never fired.
     */
    private fun restShaped(fill: JsonObject, frame: JsonObject): JsonObject {
        val accountId = fill.str("account_id") ?: frame.str("account_id")
        val state = accountId?.let { _accounts.value[it] }
        val order = fill.str("order_id")?.let { id -> state?.orders?.get(id) }
        val marketId = fill.str("market_id") ?: order?.marketId?.ifBlank { null }
        val add = LinkedHashMap<String, JsonElement>()
        fun put(k: String, v: JsonElement?) { if (v != null && k !in fill) add[k] = v }
        fun s(v: String?) = v?.let { JsonPrimitive(it) }
        put("account_id", s(accountId))
        put("fill_price", fill["price"])
        put("type", fill["order_type"] ?: s(order?.type))
        // Epoch ms whatever the stream sent (ISO text, seconds): the Fill model reads a number.
        val at = epochMsOf(fill["settled_at"]) ?: epochMsOf(fill["time"]) ?: epochMsOf(frame["time"])
        at?.let { add["settled_at"] = JsonPrimitive(it) }
        (epochMsOf(fill["requested_at"]) ?: at)?.let { add["requested_at"] = JsonPrimitive(it) }
        // The venue: from the open position in that market (this account first, then any), else the market id's prefix.
        fun providerIn(st: AccountState?) = st?.positions?.values?.firstOrNull { it.marketId == marketId }?.provider?.ifBlank { null }
        val provider = marketId?.let { providerIn(state) ?: _accounts.value.values.firstNotNullOfOrNull(::providerIn) }
            ?: marketId?.substringBefore('|', "")?.ifBlank { null }
        put("provider", s(provider))
        // Not on the stream as such: the position it left behind says, else the order if still known,
        // else a fill that banked PnL reduced a position.
        put("reduce_only", JsonPrimitive(reducedBy(fill) ?: order?.reduceOnly ?: ((fill.dbl("realized_pnl") ?: 0.0) != 0.0)))
        return if (add.isEmpty()) fill else JsonObject(fill + add)
    }

    /**
     * Whether a fill moved its position toward flat, from position_side_after / position_size_after:
     * flat afterwards, or a sell that leaves a long (a buy that leaves a short) still open. A fill on the
     * position's own side added to it, or flipped it (closed one side and opened the other, which no
     * reduce-only order can do): false. Null when the fill doesn't say.
     */
    private fun reducedBy(fill: JsonObject): Boolean? {
        val after = fill.dbl("position_size_after")
        val sideAfter = fill.str("position_side_after")?.lowercase()
        if (after == null && sideAfter == null) return null
        if (after != null && kotlin.math.abs(after) < 1e-12) return true
        if (sideAfter == "flat" || sideAfter == "none" || sideAfter == "") return true
        val buy = when (fill.str("side")?.lowercase()) { "buy", "long", "bid" -> true; "sell", "short", "ask" -> false; else -> return null }
        return when (sideAfter) {
            "long" -> !buy
            "short" -> buy
            else -> null
        }
    }

    /** A frame or object marked "replay": true (resent after a reconnect). */
    private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull == true

    /** [new] over [old], nested objects merged the same way; a key [new] sets (even to null) wins. */
    private fun mergeJson(old: JsonObject?, new: JsonObject): JsonObject {
        if (old == null) return new
        val out = LinkedHashMap<String, JsonElement>(old)
        for ((k, v) in new) {
            val o = out[k]
            out[k] = if (o is JsonObject && v is JsonObject) mergeJson(o, v) else v
        }
        return JsonObject(out)
    }

    /** Record [fillId] as the last fill processed on [accountId], here and across restarts. */
    private fun rememberFill(accountId: String, fillId: String) {
        if (lastFillIds[accountId] == fillId) return
        lastFillIds[accountId] = fillId
        prefs?.lastFillIds = lastFillIds.toMap()
    }

    /**
     * A snapshot named [latest] as the account's newest fill. First time ever: just remember it (no
     * history alerts). Otherwise, when it moved on and the replay did not cover the gap ([need]), read the
     * missed fills back from REST.
     */
    private fun checkLatest(accountId: String, latest: String, need: Boolean) {
        val stored = lastFillIds[accountId]
        when {
            stored == null -> rememberFill(accountId, latest)
            stored == latest -> {}
            need -> catchUp(accountId, stored, latest)
        }
    }

    /** Page GET /v1/fills newest first down to [stop] (at most [CATCHUP_PAGES] pages) and pass them on as catch-up. */
    private fun catchUp(accountId: String, stop: String, latest: String) {
        val pager = fillPage ?: return
        val k = key ?: return
        if (!catchingUp.add(accountId)) return
        scope.launch {
            val got = ArrayList<Fill>()
            val ok = runCatching {
                var cursor: String? = null
                for (i in 0 until CATCHUP_PAGES) {
                    val page = pager(k, accountId, cursor)
                    val at = page.data.indexOfFirst { it.id == stop }
                    got += if (at >= 0) page.data.subList(0, at) else page.data
                    cursor = page.nextCursor
                    if (at >= 0 || !page.hasMore || cursor == null) break
                }
            }.onFailure { Log.w(TAG, "fill catch-up for $accountId: ${it.message}") }.isSuccess
            scope.launch(serial) {
                catchingUp -= accountId
                if (key != k) return@launch
                // Oldest first, as they happened; anything the stream already passed on is skipped.
                for (fl in got.asReversed()) {
                    if (seenFills.put(fl.id, Unit) != null) continue
                    val o = runCatching { restJson.encodeToJsonElement(Fill.serializer(), fl).jsonObject }.getOrNull() ?: continue
                    _fills.tryEmit(JsonObject(o + ("_catchup" to JsonPrimitive(true))))
                }
                if (got.isNotEmpty()) Log.i(TAG, "caught up ${got.size} missed fills on $accountId")
                // Only if no newer live fill moved the marker meanwhile; a failed read keeps it for next time.
                if (ok && lastFillIds[accountId] == stop) rememberFill(accountId, latest)
            }
        }
    }

    private fun applySnapshot(frame: JsonObject) {
        // Tolerate the payload sitting at the top level or under "data"/"snapshot".
        val f = frame.obj("data") ?: frame.obj("snapshot") ?: frame
        val aJson = f.obj("account") ?: frame.obj("account") ?: return
        val acc = decode<Account>(aJson) ?: return
        fun list(vararg keys: String) = keys.firstNotNullOfOrNull { k -> (f[k] ?: frame[k]) as? JsonArray } ?: emptyList()
        val positions = list("positions", "open_positions").mapNotNull { decode<Position>(it.jsonObject) }.associateBy { it.id }
        val orders = list("orders", "working_orders").mapNotNull { decode<Order>(it.jsonObject) }.associateBy { it.id }
        changedAt[acc.id] = System.currentTimeMillis()
        // A snapshot is the full picture: later account events merge over this.
        rawAccounts[acc.id] = aJson
        target()[acc.id] = AccountState(
            // Floors and rules come in the snapshot's risk_limits; the last ones we had fill any it leaves out.
            account = acc.copy(risk = withStreamRisk(keepFloors(acc.risk, _accounts.value[acc.id]?.account?.risk), aJson, f, frame)),
            positions = positions,
            orders = orders,
            lockedOut = listOf(aJson["locked_out"], f["locked_out"], frame["locked_out"])
                .firstNotNullOfOrNull { (it as? JsonPrimitive)?.booleanOrNull } ?: false,
        )
        publish()
        // The account's newest fill: checked against the last one processed once snapshot_end says
        // whether the replay covered the gap; a lone snapshot (account added, resync) is checked now.
        (f.obj("latest_fill") ?: frame.obj("latest_fill") ?: aJson.obj("latest_fill"))?.str("id")?.let { latest ->
            if (building != null) snapLatest[acc.id] = latest else checkLatest(acc.id, latest, true)
        }
    }

    /** When the stream last changed each account, so an older REST cross-check doesn't undo it. */
    private val changedAt = HashMap<String, Long>()

    /** Snapshots after a non-resumed hello build a fresh map that replaces the old one at snapshot_end. */
    private fun target(): MutableMap<String, AccountState> = building ?: _accounts.value.toMutableMap().also { pending = it }
    private var pending: MutableMap<String, AccountState>? = null
    private fun publish() {
        if (building != null) return
        pending?.let { _accounts.value = it.toMap(); pending = null }
    }

    private inline fun mutate(f: JsonObject, block: (AccountState) -> AccountState) {
        val id = f.str("account_id") ?: return
        val map = target()
        val cur = map[id] ?: return
        changedAt[id] = System.currentTimeMillis()
        map[id] = block(cur)
        publish()
    }

    /**
     * REST cross-check: if the open positions REST reports differ from what the
     * stream gave us, trust REST. Guards against a missed or unparsed event.
     */
    fun reconcilePositions(accountId: String, rest: List<Position>, askedAt: Long) = scope.launch(serial) {
        // The stream changed this account after the REST call went out: REST may be the older picture.
        if (building != null || (changedAt[accountId] ?: 0) >= askedAt) return@launch
        val map = target()
        val cur = map[accountId] ?: return@launch
        val fresh = rest.associateBy { it.id }
        if (fresh.keys != cur.positions.keys) {
            Log.w(TAG, "positions out of sync for $accountId, using REST")
            map[accountId] = cur.copy(positions = fresh)
        }
        publish()
    }

    /**
     * REST cross-check for working orders: if MFP's set, prices or sizes differ from what the
     * stream gave us (an edit that was accepted but not applied, a missed event), trust REST.
     */
    fun reconcileOrders(accountId: String, rest: List<Order>, askedAt: Long) = scope.launch(serial) {
        if (building != null || (changedAt[accountId] ?: 0) >= askedAt) return@launch
        val map = target()
        val cur = map[accountId] ?: return@launch
        val fresh = rest.associateBy { it.id }
        fun sig(o: Order) = Triple(o.limitPrice, o.triggerPrice, o.size)
        val differs = fresh.keys != cur.orders.keys || fresh.any { (id, o) -> cur.orders[id]?.let(::sig) != sig(o) }
        if (differs) {
            Log.w(TAG, "orders out of sync for $accountId, using REST")
            map[accountId] = cur.copy(orders = fresh)
        }
        publish()
    }

    /** REST risk snapshot: the slow cross-check of the stream's floors. One without a risk block wipes nothing. */
    fun mergeRisk(acc: Account) = scope.launch(serial) {
        val map = target()
        map[acc.id]?.let { map[acc.id] = it.copy(account = it.account.copy(risk = acc.risk ?: it.account.risk)) }
        publish()
    }

    /**
     * The stream's floors and rules: MFP sends them nested as risk_limits (daily_loss_floor, max_drawdown_floor,
     * requirements), not under "risk", so a plain decode never saw them. A floor sent as null is a rule the
     * account doesn't have (Elite with no DLL) and clears it; one left out keeps what [risk] had.
     */
    private fun withStreamRisk(risk: AccountRisk?, vararg src: JsonObject?): AccountRisk? {
        val rl = src.firstNotNullOfOrNull { it?.obj("risk_limits") } ?: return risk
        val base = risk ?: AccountRisk()
        fun floor(k: String, old: Double?) = if (rl.containsKey(k)) rl.dbl(k) else old
        fun num(k: String) = src.firstNotNullOfOrNull { it?.dbl(k) }
        return base.copy(
            marginUsed = num("margin_used") ?: base.marginUsed,
            availableBalance = num("available_balance") ?: base.availableBalance,
            dailyLossFloor = floor("daily_loss_floor", base.dailyLossFloor),
            maxDrawdownFloor = floor("max_drawdown_floor", base.maxDrawdownFloor),
            requirements = rl.obj("requirements")?.let { decode<Requirements>(it) } ?: base.requirements,
        )
    }

    private inline fun <reified T> decode(o: JsonObject): T? =
        runCatching { restJson.decodeFromJsonElement(kotlinx.serialization.serializer<T>(), o) }
            .onFailure { Log.w(TAG, "decode ${T::class.simpleName}: ${it.message}") }
            .getOrNull()
}

private val TERMINAL = setOf("filled", "canceled", "cancelled", "rejected", "expired", "replaced", "closed", "done")

internal fun JsonObject.str(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
internal fun JsonObject.long(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull
    ?: (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong()
internal fun JsonObject.dbl(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
internal fun JsonObject.obj(k: String) = this[k] as? JsonObject
internal fun JsonObject.arr(k: String): List<JsonElement> = (this[k] as? JsonArray) ?: emptyList()

/** A time as MFP may send it (epoch ms, seconds or micros, or ISO-8601 text) in epoch ms; null if unreadable. */
fun epochMsOf(e: JsonElement?): Long? {
    val p = e as? JsonPrimitive ?: return null
    if (p is kotlinx.serialization.json.JsonNull) return null
    p.content.toDoubleOrNull()?.let { v ->
        return when {
            v <= 0 -> null
            v < 1e11 -> (v * 1000).toLong()
            v > 1e14 -> (v / 1000).toLong()
            else -> v.toLong()
        }
    }
    return runCatching { java.time.Instant.parse(p.content).toEpochMilli() }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(p.content).toInstant().toEpochMilli() }.getOrNull()
}

/** Newer risk block, with floors and rules filled from the older one where the newer has none. */
private fun keepFloors(new: AccountRisk?, old: AccountRisk?): AccountRisk? {
    if (new == null || old == null) return new ?: old
    return new.copy(
        dailyLossFloor = new.dailyLossFloor ?: old.dailyLossFloor,
        maxDrawdownFloor = new.maxDrawdownFloor ?: old.maxDrawdownFloor,
        // Rules don't change mid-account, and only REST fills them in.
        requirements = old.requirements ?: new.requirements,
    )
}

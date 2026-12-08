package com.alex.mfppro.data

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Every [Log] line also lands in a file: one per local day (delta1kx-2026-12-08.log) in the folder the
 * platform gives [start], kept [KEEP_DAYS] days, at most [MAX_DAY_BYTES] a day.
 * Callers only queue the line; one background thread formats, redacts keys and writes, in order, and
 * flushes whenever the queue runs dry (and after every E line). Nothing here throws into a caller;
 * a full queue drops lines and says so later.
 */
object FileLog {
    private const val PREFIX = "delta1kx-"
    private const val CRASH = "Crash"
    const val KEEP_DAYS = 7L
    const val MAX_DAY_BYTES = 5L * 1024 * 1024

    private class Line(val at: Long, val level: Char, val tag: String, val msg: String)
    /** Writer work other than a line: flush, or [clear] every file. [done] counts down when finished. */
    private class Cmd(val clear: Boolean) { val done = CountDownLatch(1) }

    private val queue = LinkedBlockingQueue<Any>(20_000)
    private val dropped = AtomicInteger()
    private val started = AtomicBoolean()
    private val crashHooked = AtomicBoolean()
    @Volatile private var writer: Thread? = null
    @Volatile private var version = "?"
    @Volatile private var platform = "?"

    /** The log folder, once started. */
    @Volatile var dir: File? = null
        private set

    // API keys (and anything sent as a bearer token) never reach the file.
    private val secrets = Regex("""(mfp_partner_|fp_live_|fp_test_)[^\s"'<>&,;()\[\]{}]+""")
    private val bearer = Regex("""(?i)\b(Bearer\s+)[^\s"'<>&,;()\[\]{}]+""")
    fun redact(s: String): String =
        if (!s.contains("fp_") && !s.contains("earer")) s
        else bearer.replace(secrets.replace(s, "$1[redacted]"), "$1[redacted]")

    /** Starts writing to [dir]; later calls are ignored. [version]/[platform] head an export. */
    fun start(dir: File, version: String?, platform: String) {
        if (!started.compareAndSet(false, true)) return
        this.dir = dir; this.version = version ?: "?"; this.platform = platform
        writer = Thread(::run, "FileLog").apply { isDaemon = true; start() }
    }

    /** Queue one line; a no-op until [start]. */
    fun add(level: Char, tag: String, msg: String) {
        if (!started.get()) return
        try { if (!queue.offer(Line(System.currentTimeMillis(), level, tag, msg))) dropped.incrementAndGet() } catch (_: Throwable) {}
    }

    /** Waits (up to [timeoutMs]) until everything queued so far is on disk. */
    fun flush(timeoutMs: Long = 2_000): Boolean = command(false, timeoutMs)

    /** Deletes every log file, today's too. Blocks: call off the UI thread. */
    fun clear(): Boolean = command(true, 5_000)

    private fun command(clear: Boolean, timeoutMs: Long): Boolean {
        if (!started.get() || Thread.currentThread() === writer) return false
        val c = Cmd(clear)
        return try {
            queue.offer(c, timeoutMs, TimeUnit.MILLISECONDS) && c.done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) { false }
    }

    /** Bytes in the kept files. */
    fun size(): Long = files().sumOf { it.second.length() }

    /**
     * The kept days, oldest first, as one text under a short header, into [to] (not closed).
     * Blocks and throws on I/O errors: call off the UI thread and report the failure.
     */
    fun export(to: OutputStream) {
        flush()
        val fs = files().map { (d, f) -> Triple(d, f, f.length()) }
        val w = BufferedOutputStream(to, 64 * 1024)
        val head = buildString {
            append("Delta 1kx log export\n")
            append("Version: ").append(version).append('\n')
            append("Platform: ").append(platform).append('\n')
            append("Exported: ").append(ZonedDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).append('\n')
            append("Days: ").append(fs.joinToString { it.first.toString() }.ifEmpty { "none" }).append("\n")
        }
        w.write(redact(head).toByteArray())
        val buf = ByteArray(64 * 1024)
        for ((_, f, len) in fs) {
            w.write("\n===== ${f.name} =====\n".toByteArray())
            // Up to the length seen after the flush: today's file may still be growing.
            runCatching {
                f.inputStream().use { inp ->
                    var left = len
                    while (left > 0) {
                        val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) break
                        w.write(buf, 0, n); left -= n
                    }
                }
            }.onFailure { w.write("(unreadable: ${it.message})\n".toByteArray()) }
        }
        w.flush()
    }

    /**
     * Uncaught exceptions: the stack trace goes to the file (flushed), then to the handler that was
     * there before (Android's crash handling; the JVM's stderr print when there was none).
     */
    fun catchCrashes() {
        if (!crashHooked.compareAndSet(false, true)) return
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // Waits a moment for room in the queue: in a log storm the crash must not be the line dropped.
            try {
                if (started.get()) queue.offer(Line(System.currentTimeMillis(), 'E', CRASH, "uncaught on thread ${t.name}: ${e.stackTraceToString().trimEnd()}"), 1, TimeUnit.SECONDS)
                flush()
            } catch (_: Throwable) {}
            if (prev != null) prev.uncaughtException(t, e)
            else { System.err.print("Exception in thread \"${t.name}\" "); e.printStackTrace() }
        }
    }

    // ---- writer thread only ------------------------------------------------

    private val time = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private var day: LocalDate? = null
    private var out: OutputStream? = null
    private var size = 0L
    private var full = false

    private fun run() {
        runCatching { prune(LocalDate.now()) }
        while (true) {
            try {
                var item: Any? = queue.take()
                while (item != null) { handle(item); item = queue.poll() }
                // Caught up: say what a full queue cost since the last time.
                dropped.getAndSet(0).takeIf { it > 0 }?.let {
                    put(ZonedDateTime.now().format(time) + " W/FileLog: $it lines dropped before this one (queue full)")
                }
                out?.flush()
            } catch (_: InterruptedException) {
                return
            } catch (_: Throwable) {
                // Disk full, folder gone: keep going, the next day may do better.
            }
        }
    }

    private fun handle(item: Any) {
        when (item) {
            is Line -> write(item)
            is Cmd -> try {
                if (item.clear) {
                    runCatching { out?.close() }
                    out = null; day = null
                    files().forEach { it.second.delete() }
                } else out?.flush()
            } finally { item.done.countDown() }
        }
    }

    private fun write(l: Line) {
        val at = Instant.ofEpochMilli(l.at).atZone(ZoneId.systemDefault())
        val d = at.toLocalDate()
        if (d != day) open(d)
        put("${at.format(time)} ${l.level}/${l.tag}: ${l.msg}", crash = l.tag == CRASH)
        if (l.level == 'E') out?.flush()
    }

    /** [crash]: a stack trace still goes in after the day is full, into a small reserve past the cap. */
    private fun put(line: String, crash: Boolean = false) {
        val o = out ?: return
        val b = (redact(line) + "\n").toByteArray()
        if (crash) {
            if (size + b.size <= MAX_DAY_BYTES + 256 * 1024) { o.write(b); size += b.size }
            return
        }
        if (full) return
        if (size + b.size > MAX_DAY_BYTES) {
            full = true
            val note = "${line.take(12)} W/FileLog: log full for today (${MAX_DAY_BYTES / 1_048_576} MB), dropping the rest until midnight\n".toByteArray()
            o.write(note); size += note.size; o.flush()
            return
        }
        o.write(b); size += b.size
    }

    private fun open(d: LocalDate) {
        runCatching { out?.close() }
        out = null; day = d
        val dir = dir ?: return
        dir.mkdirs()
        val f = File(dir, "$PREFIX$d.log")
        size = f.length(); full = size >= MAX_DAY_BYTES
        out = BufferedOutputStream(FileOutputStream(f, true), 16 * 1024)
        runCatching { prune(d) }
    }

    /** Deletes days older than the kept ones. */
    private fun prune(today: LocalDate) {
        val oldest = today.minusDays(KEEP_DAYS - 1)
        files().forEach { (d, f) -> if (d < oldest) f.delete() }
    }

    /** The day files in [dir], oldest first. */
    private fun files(): List<Pair<LocalDate, File>> = dir?.listFiles().orEmpty().mapNotNull { f ->
        val n = f.name
        if (!f.isFile || !n.startsWith(PREFIX) || !n.endsWith(".log")) null
        else runCatching { LocalDate.parse(n.removePrefix(PREFIX).removeSuffix(".log")) }.getOrNull()?.let { it to f }
    }.sortedBy { it.first }
}

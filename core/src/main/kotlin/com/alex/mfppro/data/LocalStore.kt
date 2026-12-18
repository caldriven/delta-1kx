package com.alex.mfppro.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.security.MessageDigest

/**
 * What the phone keeps between launches so the first screen has something true to show before the
 * network answers: the accounts as last seen, and chart bars. Each write goes to a side file first
 * and is moved over, so a crash mid-write never leaves half a file. A file unread for 14 days goes.
 */
internal object LocalStore {
    const val KEEP_MS = 14 * 86_400_000L

    fun writeAtomic(f: File, write: (File) -> Unit) {
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            write(tmp)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }.onFailure { Log.w("LocalStore", "write ${f.name}: ${it.message}") }
    }

    fun prune(dir: File?, olderThanMs: Long = KEEP_MS) {
        val cut = System.currentTimeMillis() - olderThanMs
        dir?.listFiles()?.forEach { if (it.lastModified() < cut) it.delete() }
    }
}

/** One account as the stream last gave it. */
@Serializable
internal data class SavedAccount(
    val account: Account,
    val positions: List<Position> = emptyList(),
    val orders: List<Order> = emptyList(),
    val lockedOut: Boolean = false,
)

/**
 * The accounts an API key reaches, as last seen, so equity, room to the loss limits and open positions
 * show at launch instead of after the stream's snapshot. Filed under a hash of the key, never the key.
 */
internal object AccountStore {
    private val ser = ListSerializer(SavedAccount.serializer())

    private fun fileOf(dir: File, apiKey: String): File {
        val h = MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        return File(dir, "accounts-$h.json")
    }

    fun load(dir: File?, apiKey: String): Map<String, AccountState> {
        val f = dir?.let { fileOf(it, apiKey) }?.takeIf { it.exists() } ?: return emptyMap()
        // Older than the keep window: the picture is too old to be worth showing even for a moment.
        if (System.currentTimeMillis() - f.lastModified() > LocalStore.KEEP_MS) return emptyMap()
        return runCatching {
            restJson.decodeFromString(ser, f.readText()).associate { s ->
                s.account.id to AccountState(s.account, s.positions.associateBy { it.id }, s.orders.associateBy { it.id }, s.lockedOut)
            }
        }.getOrElse { f.delete(); emptyMap() }
    }

    fun save(dir: File?, apiKey: String, accounts: Map<String, AccountState>) {
        val d = dir ?: return
        val list = accounts.values.map { SavedAccount(it.account, it.positions.values.toList(), it.orders.values.toList(), it.lockedOut) }
        LocalStore.writeAtomic(fileOf(d, apiKey)) { it.writeText(restJson.encodeToString(ser, list)) }
    }
}

/** Chart bars on disk, 48 bytes each (time, open, high, low, close, volume): 1,500 bars is 72 KB. */
internal object CandleFile {
    private const val VERSION = 1

    fun fileOf(dir: File?, key: String) = dir?.let { File(it, key.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".bars") }

    fun read(f: File?): List<Candle> {
        if (f == null || !f.exists()) return emptyList()
        return runCatching {
            java.io.DataInputStream(f.inputStream().buffered()).use { s ->
                if (s.readInt() != VERSION) return emptyList()
                List(s.readInt()) { Candle(s.readLong(), s.readDouble(), s.readDouble(), s.readDouble(), s.readDouble(), s.readDouble()) }
            }
        }.getOrElse { f.delete(); emptyList() }
    }

    fun write(f: File?, bars: List<Candle>) {
        if (f == null || bars.isEmpty()) return
        LocalStore.writeAtomic(f) { tmp ->
            java.io.DataOutputStream(tmp.outputStream().buffered()).use { s ->
                s.writeInt(VERSION); s.writeInt(bars.size)
                for (c in bars) { s.writeLong(c.openTime); s.writeDouble(c.o); s.writeDouble(c.h); s.writeDouble(c.l); s.writeDouble(c.c); s.writeDouble(c.v) }
            }
        }
    }
}

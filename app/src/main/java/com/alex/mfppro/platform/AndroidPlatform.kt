package com.alex.mfppro.platform

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.alex.mfppro.data.FileLog
import com.alex.mfppro.data.KvStore
import com.alex.mfppro.data.Log
import com.alex.mfppro.data.Nicknames
import com.alex.mfppro.data.Prefs
import com.alex.mfppro.data.Repo

/** Builds the shared [Repo] on Android: logcat, (encrypted) SharedPreferences, process lifecycle, network changes. */
fun androidRepo(ctx: Context): Repo {
    Log.sink = { level, tag, msg ->
        when (level) {
            'E' -> android.util.Log.e(tag, msg)
            'W' -> android.util.Log.w(tag, msg)
            'I' -> android.util.Log.i(tag, msg)
            else -> android.util.Log.d(tag, msg)
        }
    }
    // Lines also go to files/logs, a file a day (Settings > Logs exports them); crashes too.
    val version = com.alex.mfppro.BuildConfig.VERSION_NAME + if (com.alex.mfppro.BuildConfig.DEBUG) " debug" else ""
    val platform = "Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT}), ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
    FileLog.start(logDir(ctx), version, platform)
    FileLog.catchCrashes()
    Log.i("App", "start $version on $platform")
    Nicknames.factory = { mutableStateMapOf() }

    val secure = EncryptedSharedPreferences.create(
        ctx,
        "secure",
        MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
    val plain = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
    // Accounts and chart bars kept between launches, in the cache folder (Android may clear it when short of space).
    val repo = Repo(Prefs(SharedPrefsStore(secure), SharedPrefsStore(plain)), java.io.File(ctx.cacheDir, "store"))
    // OI bars kept between refreshes (14 days at most); the cache folder, so Android may clear it when short of space.
    repo.oiBars.dir = java.io.File(ctx.cacheDir, "oi")

    ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) = repo.setVisible(true)
        override fun onStop(owner: LifecycleOwner) = repo.setVisible(false)
    })
    var first = true
    ctx.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (first) { first = false; return }
            repo.networkChanged()
        }
    })
    return repo
}

/** Where [FileLog] keeps its day files: app-private, no permission needed. */
fun logDir(ctx: Context) = java.io.File(ctx.filesDir, "logs")

/** [KvStore] over SharedPreferences. */
class SharedPrefsStore(private val p: SharedPreferences) : KvStore {
    override fun getString(key: String, default: String?) = p.getString(key, default)
    override fun getInt(key: String, default: Int) = p.getInt(key, default)
    override fun getLong(key: String, default: Long) = p.getLong(key, default)
    override fun getFloat(key: String, default: Float) = p.getFloat(key, default)
    override fun contains(key: String) = p.contains(key)
    override fun getBoolean(key: String, default: Boolean) = p.getBoolean(key, default)
    override fun getStringSet(key: String, default: Set<String>?): Set<String>? = p.getStringSet(key, default)
    override val all: Map<String, *> get() = p.all
    override fun edit(): KvStore.Editor = Ed(p.edit())

    private class Ed(private val e: SharedPreferences.Editor) : KvStore.Editor {
        override fun putString(key: String, value: String?) = apply { e.putString(key, value) }
        override fun putInt(key: String, value: Int) = apply { e.putInt(key, value) }
        override fun putLong(key: String, value: Long) = apply { e.putLong(key, value) }
        override fun putFloat(key: String, value: Float) = apply { e.putFloat(key, value) }
        override fun putBoolean(key: String, value: Boolean) = apply { e.putBoolean(key, value) }
        override fun putStringSet(key: String, value: Set<String>?) = apply { e.putStringSet(key, value) }
        override fun remove(key: String) = apply { e.remove(key) }
        override fun apply() = e.apply()
        override fun commit() = e.commit()
    }
}

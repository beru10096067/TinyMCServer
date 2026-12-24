package dev.tinymcserver.app.core.tunnel

import android.content.Context
import android.system.Os
import dev.tinymcserver.app.core.util.writeTextAtomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.tukaani.xz.XZInputStream
import java.io.File

/** アプリ全体で1つの [FriendTunnel]。App の起動時に [attach] する */
object Friends {
    lateinit var tunnel: FriendTunnel
        private set

    fun attach(ctx: Context) {
        val app = ctx.applicationContext
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName
        // 鍵は端末ごとのものなので、クラウドバックアップに入らない場所へ置く
        val dir = File(app.noBackupFilesDir, "playit")
        tunnel = FriendTunnel(
            api = PlayitApi(version = "TinyMC-Personal $version"),
            store = Store(app, dir),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ) { onState ->
            val command = PlayitAgent.command(binary(app), File(dir, SECRET), File(dir, "certs"))
            PlayitAgent(command, dir, app.cacheDir, onState)
        }
    }

    private const val SECRET = "playit.toml"

    /** 同梱の playitd を取り出す。アプリを更新したら入れ替える */
    private fun binary(ctx: Context): File {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val dir = File(ctx.filesDir, "playit").apply { mkdirs() }
        val bin = File(dir, "playitd-${info.lastUpdateTime}")
        if (!bin.isFile) {
            // 1つ前のものは実行中かもしれないが、消しても動き続ける
            dir.listFiles()?.forEach { it.delete() }
            val tmp = File(dir, "tmp")
            ctx.assets.open("playit/playitd.xz").use { input ->
                XZInputStream(input).use { xz -> tmp.outputStream().use { xz.copyTo(it) } }
            }
            Os.chmod(tmp.path, 448) // 0700
            check(tmp.renameTo(bin))
        }
        return bin
    }

    private class Store(ctx: Context, dir: File) : TunnelStore {
        private val sp = ctx.getSharedPreferences("friend_tunnel", Context.MODE_PRIVATE)
        private val file = File(dir, SECRET)

        // playitd が読む形式でそのまま持つ
        override var secret: String?
            get() = runCatching { file.readText() }.getOrNull()?.let { Regex("\"([0-9a-fA-F]+)\"").find(it) }?.groupValues?.get(1)
            set(v) { if (v == null) file.delete() else file.writeTextAtomic("secret_key = \"$v\"\n") }

        override var tunnelId by text("tunnel")
        override var address by text("address")
        override var claimCode by text("claim")
        override var claimAt: Long
            get() = sp.getLong("claim_at", 0)
            set(v) { sp.edit().putLong("claim_at", v).apply() }
        override var enabled: Boolean
            get() = sp.getBoolean("enabled", true)
            set(v) { sp.edit().putBoolean("enabled", v).apply() }

        private fun text(key: String) = object : kotlin.properties.ReadWriteProperty<Any?, String?> {
            override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): String? = sp.getString(key, null)
            override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: String?) =
                sp.edit().putString(key, value).apply()
        }
    }
}

package dev.tinymcserver.app.core.server

import android.content.Context
import dev.tinymcserver.app.core.storage.Paths
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 启动服务端时附加的原生代理（源码在 tools/phone-agent）：在类加载时改掉服务端空转等待的间隔，
 * 使空闲时的 CPU 唤醒次数从每秒数千次降到约一千次；并在游玩中自动比较大小核的分配，选用本机最快的一种。不改动任何服务端文件，也不需要模组。
 */
object PhoneAgent {

    private const val ASSET = "agent/libphone-agent.so"

    /** JRE 大版本 → 本次运行期间试过的结果 */
    private val usable = ConcurrentHashMap<Int, Boolean>()

    /** 返回可用的代理库；这台设备或这个 JRE 上加载不了时返回 null，服务端照常启动 */
    fun prepare(ctx: Context, major: Int, instanceDir: File): File? = runCatching {
        val lib = File(ctx.filesDir, ASSET)
        val bytes = ctx.assets.open(ASSET).use { it.readBytes() }
        if (!lib.isFile || !lib.readBytes().contentEquals(bytes)) {
            lib.parentFile?.mkdirs()
            // 旧文件可能正被运行中的服务端映射，不能原地改写
            val tmp = File(lib.path + ".tmp")
            tmp.writeBytes(bytes)
            check(tmp.renameTo(lib))
        }
        lib.takeIf { usable.getOrPut(major) { loads(Paths.jreHome(ctx, major), it, instanceDir) } }
    }.getOrNull()

    /** 代理一旦加载失败，JVM 会直接退出，所以先用 java -version 试一次 */
    internal fun loads(jreHome: File, lib: File, instanceDir: File): Boolean {
        val args = listOf(File(jreHome, "bin/java").path, "-Xmx64M", LaunchArgs.agent(lib), "-version")
        val p = LaunchArgs.process(args, jreHome, instanceDir).start()
        return try {
            p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0
        } finally {
            p.destroyForcibly()
        }
    }
}

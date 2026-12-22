package dev.tinymcserver.app.core.server

import android.content.Context
import android.system.Os
import android.system.OsConstants
import dev.tinymcserver.app.core.i18n.t
import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.model.ServerInstance
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.runtime.JreManager
import dev.tinymcserver.app.core.service.ServerService
import dev.tinymcserver.app.core.storage.Paths
import dev.tinymcserver.app.core.util.ProcessUtil
import dev.tinymcserver.app.core.util.replaceTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Forge / NeoForge 服务端的安装：下载官方安装器，用内置 JRE 执行 `--installServer`，
 * 成功后把它生成的 unix_args.txt 复制为实例根目录的 [ServerType.FORGE_ARGS_FILE]。
 */
object ForgeInstaller {

    private const val INSTALLER = "forge-installer.jar"

    suspend fun install(
        ctx: Context,
        instance: ServerInstance,
        isCancelled: () -> Boolean,
        onProgress: (Float, String) -> Unit,
    ): File {
        val major = instance.config.jreMajor
        if (!JreManager.ensureExecutable(ctx, major)) throw RuntimeException(t("请先安装 JRE %s", major))
        val controller = ServerManager.controller(ctx, instance)
        return controller.withMaintenance {
            // 安装要几分钟：借用前台服务，切到后台或熄屏时不被系统冻结
            ServerService.start(ctx)
            // 上次 App 被杀时，安装器或服务端可能还在写同一个目录
            if (!controller.clearOrphan()) throw RuntimeException(t("本实例残留的进程无法结束，请重启手机后再试"))
            val dir = Paths.instanceDir(ctx, instance.id)
            onProgress(0f, t("解析下载地址…"))
            val build = ServerProvider.loaderBuild(instance.config.type, instance.config.mcVersion)
            val installer = File(dir, INSTALLER)
            ServerInstaller.fetch(ServerProvider.installerDownload(build), installer, isCancelled) { p, s ->
                onProgress(p * 0.1f, s)
            }
            run(Paths.jreHome(ctx, major), instance.config, dir, installer, build, isCancelled, onProgress)
        }
    }

    /** 执行安装器并检查结果 */
    internal suspend fun run(
        jreHome: File,
        cfg: InstanceConfig,
        dir: File,
        installer: File,
        build: ServerProvider.LoaderBuild,
        isCancelled: () -> Boolean,
        onProgress: (Float, String) -> Unit,
    ): File {
        val name = "${cfg.type.display} ${build.version}"
        val generated = File(dir, build.argsPath)
        val shim = File(dir, build.shimName)
        val target = File(dir, ServerType.FORGE_ARGS_FILE)
        // 安装器在证书校验失败时会以返回码 0 退出、什么都不装；先删掉旧文件，才能用“文件存在”判断成功
        generated.delete()
        shim.delete()
        target.delete()

        onProgress(0.1f, t("正在安装 %s…", name))
        var lastLine = ""
        var lastShown = 0L
        val code = exec(LaunchArgs.forgeInstaller(jreHome, cfg, dir, installer), jreHome, dir, isCancelled) { line ->
            // 最后一行总是笼统的 There was an error…，保留它前面那行真正的原因
            if (line.isBlank() || line.startsWith("There was an error")) return@exec
            lastLine = line.trim().take(160)
            val now = System.currentTimeMillis()
            if (now - lastShown >= 500) {
                lastShown = now
                onProgress(0.1f, t("安装中：%s", lastLine))
            }
        }
        if (code != 0 || !(generated.isFile || shim.isFile)) {
            throw RuntimeException(
                t("%s 安装失败（%s）：%s。详情见 %s", name, CrashDiagnostics.explain(code), lastLine, "$INSTALLER.log")
            )
        }
        val copy = File(dir, "${target.name}.part")
        // Forge 1.20.3 的安装器不生成参数文件，只有启动 jar
        if (generated.isFile) generated.copyTo(copy, overwrite = true)
        else copy.writeText("-jar ${shim.name}\n")
        copy.replaceTo(target)
        installer.delete()
        onProgress(1f, t("完成"))
        return target
    }

    private suspend fun exec(
        args: List<String>,
        jreHome: File,
        dir: File,
        isCancelled: () -> Boolean,
        onLine: (String) -> Unit,
    ): Int = coroutineScope {
        val p = LaunchArgs.process(args, jreHome, dir).start()
        try {
            p.outputStream.close()
            val reader = launch(Dispatchers.IO) {
                // 进程被结束时管道会先关闭，属于正常路径
                runCatching { p.inputStream.bufferedReader().forEachLine(onLine) }
            }
            while (!p.waitFor(300, TimeUnit.MILLISECONDS)) {
                ensureActive()
                if (isCancelled()) throw CancellationException(t("已取消安装"))
            }
            reader.join()
            p.exitValue()
        } finally {
            if (p.isAlive) {
                p.destroy()
                // Android 的 destroy() 只发 SIGTERM，没有响应时按 pid 强杀
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    val pid = ProcessUtil.findPid(LaunchArgs.processMarker(dir))
                    if (pid > 0) runCatching { Os.kill(pid.toInt(), OsConstants.SIGKILL) }
                }
            }
        }
    }
}

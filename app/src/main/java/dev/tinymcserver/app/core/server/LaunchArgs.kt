package dev.tinymcserver.app.core.server

import dev.tinymcserver.app.core.model.GcPreset
import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.util.Timezones
import java.io.File

/**
 * 组装 `java -jar server.jar nogui`（Forge 为 `java @forge-args.txt nogui`）的完整命令。
 *
 * 手机端（Android/bionic）与桌面 Linux 差异较大，这里刻意保持参数克制：
 *  - 不用 `-server`（aarch64 只有 Server VM，写了也是空操作）
 *  - 不写 hsperfdata（Android 上 /tmp 常不可写）
 *  - 强制把 JVM 崩溃报告落到实例目录，方便 App 直接读出来给用户看
 *  - GC 策略交给「预设」，出问题时用户可一键切换，无需重新安装
 */
object LaunchArgs {

    fun build(jreHome: File, cfg: InstanceConfig, instanceDir: File, jar: File, phoneAgent: String? = null): List<String> {
        val args = jvmArgs(jreHome, cfg, instanceDir).toMutableList()
        if (phoneAgent != null) args += phoneAgent
        if (cfg.type.usesInstaller) {
            // 控制台走普通 stdin / stdout：不让 jline 去探测 Android 上不存在的终端
            args += "-Dterminal.jline=false"
            args += "-Dterminal.ansi=false"
            // @文件 由 java 启动器自己展开；其中的 libraries/… 是相对路径，工作目录必须是实例目录
            args += "@${jar.absolutePath}"
        } else {
            args += "-jar"
            args += jar.absolutePath
        }
        args += "nogui"
        return args
    }

    /** [memo] 是「周围没变就不重复计算」的改写器，只有部分服务端用得上 */
    fun agent(lib: File, memo: File? = null): String =
        "-agentpath:${lib.absolutePath}" + if (memo == null) "" else "=${memo.absolutePath}"

    /** Forge / NeoForge 安装器：与服务端用同一套 JVM 参数（GC / JIT 预设），否则安装时可能遇到服务端已规避的崩溃 */
    fun forgeInstaller(jreHome: File, cfg: InstanceConfig, instanceDir: File, installer: File): List<String> =
        jvmArgs(jreHome, cfg.copy(xmsMb = 256, xmxMb = 2048), instanceDir) +
            listOf("-jar", installer.absolutePath, "--installServer", instanceDir.absolutePath)

    /** 本实例的 java 进程命令行里一定会出现的片段，用来在 /proc 里定位它（安装器与服务端都带） */
    fun processMarker(instanceDir: File): String = "-Djava.io.tmpdir=${File(instanceDir, "tmp").absolutePath}"

    /** 在实例目录里运行 [args]，并设好内置 JRE 需要的环境变量 */
    fun process(args: List<String>, jreHome: File, instanceDir: File): ProcessBuilder {
        val pb = ProcessBuilder(args)
            .directory(instanceDir)
            .redirectErrorStream(true)
        runCatching {
            val env = pb.environment()
            val home = jreHome.absolutePath
            env["JAVA_HOME"] = home
            env["PATH"] = "$home/bin:" + (env["PATH"] ?: "/system/bin")
            // 覆盖各版本 JDK 的库布局：JDK 8 的 libjli.so 位于 lib/aarch64/jli，
            // JDK 9~13 位于 lib/jli，JDK 14+ 位于 lib 与 lib/<arch>/server。
            // 缺了 lib/<arch>/jli 会导致 JDK 8 直接报 "library libjli.so not found"。
            env["LD_LIBRARY_PATH"] =
                "$home/lib:$home/lib/jli:$home/lib/server:$home/lib/aarch64:" +
                    "$home/lib/aarch64/jli:$home/lib/aarch64/server:" +
                    (env["LD_LIBRARY_PATH"] ?: "")
            // 对齐 FCL 的做法：HOME / TMPDIR 指向可写目录。
            // Android 上默认 HOME=/data、TMPDIR 走 /tmp 都不一定可写，
            // 而 JVM 与其原生依赖（含 JIT 相关的内存/临时文件逻辑）会用到它们。
            env["HOME"] = instanceDir.absolutePath
            env["TMPDIR"] = File(instanceDir, "tmp").absolutePath
            // 与 -Duser.timezone 双保险：让插件/原生库也拿到正确的本地时区
            env["TZ"] = Timezones.tzEnvValue()
        }
        return pb
    }

    private fun jvmArgs(jreHome: File, cfg: InstanceConfig, instanceDir: File): List<String> {
        val java = File(jreHome, "bin/java").absolutePath
        runCatching { File(instanceDir, "tmp").mkdirs() }
        val args = mutableListOf<String>()

        args += java
        // Xms 大于 Xmx 时 JVM 会直接拒绝启动
        args += "-Xms${minOf(cfg.xmsMb, cfg.xmxMb)}M"
        args += "-Xmx${cfg.xmxMb}M"

        // ---------- Android 平台适配 ----------
        args += "-Dfile.encoding=UTF-8"
        args += "-Djava.awt.headless=true"
        // Android 没有 /etc/localtime，JVM 取不到系统时区会退化为 UTC，日志时间戳全差几个小时。
        // 这里按设备当前时区显式指定（JRE 自带 tzdb，夏令时也正确）。
        args += "-Duser.timezone=${Timezones.deviceId()}"
        args += processMarker(instanceDir)
        // FCL 同款：把 user.home 指到可写目录（Android 上默认是 /data，不可写）
        args += "-Duser.home=${instanceDir.absolutePath}"
        // 关闭共享内存的性能计数器文件（/tmp/hsperfdata_*），Android 上既不可写也没意义
        args += "-XX:+PerfDisableSharedMem"
        // 关键：崩溃报告直接写进实例目录，否则默认落在工作目录/未知位置
        args += "-XX:ErrorFile=${File(instanceDir, "hs_err_%p.log").absolutePath}"
        // 服务端自带的 JNA 是 glibc 版，Android 上一定加载失败；若实例目录里有 bionic 版
        // jnidispatch（由 JnaCompat 准备），让它优先被加载，oshi 才能正常工作。
        val jnaLib = File(instanceDir, "jna/libjnidispatch.so")
        if (jnaLib.isFile) {
            args += "-Djna.boot.library.path=${jnaLib.parentFile.absolutePath}"
        }

        // ---------- GC 预设 ----------
        when (cfg.preset) {
            GcPreset.PERFORMANCE -> {
                args += "-XX:+UseG1GC"
                args += "-XX:+ParallelRefProcEnabled"
                args += "-XX:MaxGCPauseMillis=200"
                args += "-XX:+UnlockExperimentalVMOptions"
                args += "-XX:+DisableExplicitGC"
                args += "-XX:G1NewSizePercent=30"
                args += "-XX:G1MaxNewSizePercent=40"
                args += "-XX:G1HeapRegionSize=8M"
                args += "-XX:G1ReservePercent=20"
                args += "-XX:G1HeapWastePercent=5"
                args += "-XX:InitiatingHeapOccupancyPercent=15"
                args += "-XX:SurvivorRatio=32"
                args += "-XX:MaxTenuringThreshold=1"
            }
            GcPreset.COMPAT -> {
                // 最保守的一档：单线程 GC + 关闭压缩指针 + 关闭显式 GC
                args += "-XX:+UseSerialGC"
                args += "-XX:-UseCompressedOops"
                args += "-XX:+DisableExplicitGC"
            }
            GcPreset.CUSTOM -> {
                // 完全交给额外参数
            }
            GcPreset.CONSERVATIVE -> {
                args += "-XX:+UseG1GC"
                args += "-XX:MaxGCPauseMillis=200"
                args += "-XX:+DisableExplicitGC"
            }
        }

        // Folia：用 ActiveProcessorCount 限制可用核数（Folia 依此确定区域线程数），
        // 避免在手机上全核拉满导致过热降频。
        // ---------- 编译（JIT）预设 ----------
        // Android 上这套 JRE 的 JIT 会触发原生层 abort，因此留出从激进到保守的档位
        args += cfg.jit.args

        if (cfg.type == ServerType.FOLIA && cfg.foliaRegionThreads > 0) {
            args += "-XX:ActiveProcessorCount=${cfg.foliaRegionThreads}"
        }

        if (cfg.extraJvmArgs.isNotBlank()) {
            args += cfg.extraJvmArgs.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        }

        return args
    }

    /** 给 UI 展示用的可读命令行（缩短 JRE 路径） */
    fun preview(cfg: InstanceConfig, jreHome: File, instanceDir: File): String {
        val jar = File(instanceDir, cfg.type.jarFileName)
        return build(jreHome, cfg, instanceDir, jar).joinToString(" ")
    }
}

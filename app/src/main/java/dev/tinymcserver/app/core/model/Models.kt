package dev.tinymcserver.app.core.model

import kotlinx.serialization.Serializable
import dev.tinymcserver.app.core.i18n.t

/** 服务端类型 */
enum class ServerType(val key: String, val display: String) {
    VANILLA("vanilla", "Vanilla"),
    PAPER("paper", "Paper"),
    PURPUR("purpur", "Purpur"),
    FOLIA("folia", "Folia"),
    GALE("gale", "Gale"),
    FABRIC("fabric", "Fabric"),
    FORGE("forge", "Forge"),
    NEOFORGE("neoforge", "NeoForge");

    /**
     * 实例里保存服务端 jar 的文件名。
     * Fabric 的启动器 jar 首次启动会自己下载原版服务端到同目录的 server.jar，
     * 所以启动器本身不能也叫 server.jar，否则会被当成原版服务端。
     * Forge / NeoForge 没有可直接 -jar 的服务端：安装器生成的 unix_args.txt 才是启动入口，
     * 安装成功后把它复制到实例根目录，因此“该文件存在”= 安装完整。
     */
    val jarFileName: String
        get() = when (this) {
            FABRIC -> "fabric-server.jar"
            FORGE, NEOFORGE -> FORGE_ARGS_FILE
            else -> "server.jar"
        }

    /** 需要用内置 JRE 运行官方安装器，并从参数文件启动 */
    val usesInstaller: Boolean get() = this == FORGE || this == NEOFORGE

    /** 加载的是模组（mods/）而不是 Bukkit 系插件（plugins/） */
    val isModLoader: Boolean get() = this == FABRIC || usesInstaller

    /** 模组 / 插件所在的目录名 */
    val contentDirName: String get() = if (isModLoader) "mods" else "plugins"

    companion object {
        const val FORGE_ARGS_FILE = "forge-args.txt"

        fun fromKey(k: String): ServerType = entries.firstOrNull { it.key == k } ?: VANILLA
    }
}

/** 内置 JRE 大版本 */
enum class JreVersion(val major: Int) {
    JRE8(8), JRE17(17), JRE21(21), JRE25(25);

    companion object {
        fun fromMajor(m: Int): JreVersion = entries.firstOrNull { it.major == m } ?: JRE21
    }
}

/**
 * JVM 垃圾回收 / 参数预设。
 * Android（bionic）上 JVM 的兼容性差异较大，所以把预设做成可选，便于逐个排查。
 */
enum class GcPreset(val key: String, private val displayZh: String, private val descZh: String) {
    CONSERVATIVE("conservative", "均衡（G1，推荐）", "G1GC + 最大暂停 200ms，去掉激进微调"),
    PERFORMANCE("performance", "高性能（G1 + Aikar）", "Aikar 调优参数，适合 4GB 以上内存"),
    COMPAT("compat", "兼容（SerialGC）", "单线程 GC 且关闭压缩指针，崩溃时的首选排查档"),
    CUSTOM("custom", "自定义", "只用下方「额外 JVM 参数」里的内容，完全自控");

    /** 显示名（随当前语言变化） */
    val display: String get() = t(displayZh)

    /** 说明（随当前语言变化） */
    val desc: String get() = t(descZh)

    companion object {
        fun fromKey(k: String): GcPreset = entries.firstOrNull { it.key == k } ?: CONSERVATIVE
    }
}

/**
 * 编译（JIT）预设。
 *
 * 实测背景：在 HONOR PPG-AN00 / Android 17 上，内置 JRE 21 跑真实负载时会被原生层
 * SIGABRT（bionic tagged-pointer 校验），而**关掉 JIT（-Xint）后完全稳定** →
 * 问题出在 JIT 编译链。这里给出几档从激进到保守的编译策略，便于逐个试出可用档。
 */
enum class JitPreset(val key: String, private val displayZh: String, private val descZh: String, val args: List<String>) {
    DEFAULT("default", "默认（C1 + C2 分层编译）", "性能最好，若崩溃则往下换", emptyList()),
    C2_ONLY("c2", "只用 C2（关分层编译）", "-XX:-TieredCompilation，性能接近默认", listOf("-XX:-TieredCompilation")),
    NO_BG("nobg", "关后台编译", "-XX:-BackgroundCompilation，编译改在业务线程同步做", listOf("-XX:-BackgroundCompilation")),
    ONE_COMPILER("one", "单编译线程", "-XX:CICompilerCount=1，排除编译线程并发问题", listOf("-XX:CICompilerCount=1")),
    INTERPRET("interpret", "纯解释执行（最稳，最慢）", "-Xint，完全不用 JIT；已实测稳定可跑", listOf("-Xint"));

    /** 显示名（随当前语言变化） */
    val display: String get() = t(displayZh)

    /** 说明（随当前语言变化） */
    val desc: String get() = t(descZh)

    companion object {
        fun fromKey(k: String): JitPreset = entries.firstOrNull { it.key == k } ?: DEFAULT
    }
}

enum class InstanceState { STOPPED, STARTING, RUNNING, STOPPING, CRASHED }

/** 实例配置（可序列化持久化） */
@Serializable
data class InstanceConfig(
    val name: String,
    val typeKey: String = "paper",
    val mcVersion: String = "",
    val jreMajor: Int = 21,
    val xmsMb: Int = 2048,
    val xmxMb: Int = 4096,
    val port: Int = 25565,
    val onlineMode: Boolean = true,
    val difficulty: String = "easy",
    val viewDistance: Int = 8,
    val simulationDistance: Int = 6,
    val maxPlayers: Int = 10,
    val whitelist: Boolean = false,
    val motd: String = "Tiny MC Server",
    val autoRestart: Boolean = false,
    val foliaRegionThreads: Int = -1,
    val extraJvmArgs: String = "",
    val gcPreset: String = "conservative",
    val jitPreset: String = "default",
    /** 自动安装轻量化模组（见 BundledMods） */
    val lightMods: Boolean = false,
    /** 预生成地形的目标半径（方块）；0 = 关闭 */
    val pregenRadius: Int = 0,
    /** 世界边界只开放已预生成的范围 */
    val pregenBorder: Boolean = false,
) {
    val type: ServerType get() = ServerType.fromKey(typeKey)
    val jre: JreVersion get() = JreVersion.fromMajor(jreMajor)
    val preset: GcPreset get() = GcPreset.fromKey(gcPreset)
    val jit: JitPreset get() = JitPreset.fromKey(jitPreset)
}

/** 一个服务端实例 */
@Serializable
data class ServerInstance(
    val id: String,
    val config: InstanceConfig,
    val createdAt: Long,
    val jarFile: String = "server.jar",
    /** 若迁移到 SAF 外置存储，记录其树 URI */
    val safTreeUri: String = "",
    val safRelative: String = "",
) {
    val isExternal: Boolean get() = safTreeUri.isNotEmpty()
}

/** 运行期状态快照 */
data class InstanceRuntime(
    val state: InstanceState = InstanceState.STOPPED,
    val pid: Long = -1,
    val players: Int = 0,
    /** 当前在线的玩家名（由日志里的 joined / left 行实时维护） */
    val onlinePlayers: List<String> = emptyList(),
    val maxPlayers: Int = 0,
    val memoryUsedMb: Long = 0,
    /** 预生成进度的一句话说明；空串 = 未启用 */
    val pregen: String = "",
    val memoryMaxMb: Long = 0,
    val startedAt: Long = 0,
    val exitCode: Int? = null,
    /** 异常退出后收集到的崩溃现场（hs_err 摘要 + logcat 片段） */
    val crashSummary: String = "",
)

package dev.tinymcserver.app.core.server

import dev.tinymcserver.app.core.i18n.t
import dev.tinymcserver.app.core.util.writeTextAtomic
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.ceil
import kotlin.math.sqrt

/** 预生成进度。保存在世界目录里：删除、备份、恢复世界时进度随之一起走。 */
@Serializable
data class PregenState(
    /** 中心区块；null = 还没有查询过出生点 */
    val centerX: Int? = null,
    val centerZ: Int? = null,
    /** 从中心螺旋向外数，前多少格已生成并存盘 */
    val done: Int = 0,
    /** 正在处理到第几格（不含）。异常退出后，done 到这里之间可能残留强制加载标记 */
    val pending: Int = 0,
    /** done 与 pending 之间因为含有用户自己的强制加载区块而跳过的格子，不能去清除它们 */
    val skipped: Set<Int> = emptySet(),
    /** 1.6.0-p1 设置过的世界边界；不为 0 时需要还原一次 */
    val borderRadius: Int = 0,
) {
    companion object {
        private const val FILE = "tinymc-pregen.json"
        private val json = Json { ignoreUnknownKeys = true }

        fun load(worldDir: File): PregenState = runCatching {
            json.decodeFromString<PregenState>(File(worldDir, FILE).readText())
        }.getOrDefault(PregenState())

        fun save(worldDir: File, s: PregenState) {
            if (worldDir.isDirectory) File(worldDir, FILE).writeTextAtomic(json.encodeToString(s))
        }
    }
}

/** 手机当前是否适合全速生成地形 */
data class DeviceHealth(
    val charging: Boolean = false,
    val batteryTempC: Float = 0f,
    /** Android 11+ 的热余量，1.0 = 严重降频；NaN = 设备不支持 */
    val thermalHeadroom: Float = Float.NaN,
)

/**
 * 只用原版的 forceload 命令，从出生点螺旋向外预生成主世界，不需要任何模组或插件。
 * 每次把一小格（2×2 区块）标记为强制加载，服务端生成后立即取消标记。
 * 只负责决策：命令经 [send] 发出，服务端日志由 [onLine] 喂入，便于单元测试。
 */
class PregenEngine(
    targetRadius: Int,
    private var state: PregenState,
    private val send: (String) -> Unit,
    private val save: (PregenState) -> Unit,
    private val notice: (String) -> Unit,
    /** 过 [GAP_MS] 毫秒后执行 */
    private val later: (() -> Unit) -> Unit,
) {
    private enum class Phase { NEW, READY, LISTING, LOCATING, ADDING, REMOVING, GAP, SAVING, FINISHED, FAILED }

    private val total = (2 * ceil(targetRadius.toDouble() / TILE_BLOCKS).toInt() + 1).let { it * it }
    private var phase = Phase.NEW
    private var allowed = false
    private var hot = false
    private var next = state.done
    private var waitingSince = 0L

    /** 给界面显示的一句话；空串 = 不显示 */
    @Volatile var status: String = ""
        private set

    /** 本功能发出的存盘命令还没有得到回复 */
    val saving: Boolean
        @Synchronized get() = phase == Phase.SAVING

    /** 没有等待服务端回复的命令 */
    internal val idle: Boolean
        @Synchronized get() = phase == Phase.NEW || phase == Phase.READY || phase == Phase.FINISHED || phase == Phase.FAILED

    /** 每隔几秒以及玩家进出时调用 */
    @Synchronized
    fun tick(
        health: DeviceHealth,
        players: Int,
        busy: Boolean,
        lowStorage: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (phase == Phase.FINISHED || phase == Phase.FAILED) return
        hot = isHot(health, hot)
        val reason = when {
            busy -> t("等待备份完成")
            players > 0 -> t("有玩家在线，已暂停")
            hot -> t("手机温度较高，已暂停")
            !health.charging -> t("等待充电")
            lowStorage -> t("存储空间不足")
            else -> null
        }
        allowed = reason == null
        if (phase == Phase.NEW && !busy) {
            if (state.borderRadius > 0) {
                send("worldborder set $VANILLA_BORDER")
                update(state.copy(borderRadius = 0))
            }
            if (state.pending <= state.done && state.done >= total) return finish()
            // 先查询一次：上次异常退出留下的强制加载标记要尽早清除，不等到可以生成时
            ask(Phase.LISTING, "forceload query", nowMs)
        } else if (phase == Phase.READY && allowed) {
            ask(Phase.LISTING, "forceload query", nowMs)
        } else if (!idle && nowMs - waitingSince > REPLY_TIMEOUT_MS) {
            return fail(t("服务端没有响应"))
        }
        show(reason ?: t("正在生成"))
    }

    /** 备份前调用：不再生成下一格，也不再存盘。已发出的命令会排在备份的 save-off 之前执行完 */
    @Synchronized
    fun pauseNow() {
        allowed = false
        if (phase != Phase.FINISHED && phase != Phase.FAILED) show(t("等待备份完成"))
    }

    /** @return true = 这一行是对本功能命令的回复，不必显示在控制台 */
    @Synchronized
    fun onLine(line: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (idle) return false
        if (phase != Phase.SAVING && UNKNOWN.containsMatchIn(line)) {
            fail(t("此服务端没有 forceload 命令"))
            return true
        }
        when (phase) {
            Phase.LISTING -> {
                val m = LIST.find(line) ?: return false
                onForcedList(COORDS.findAll(m.groupValues[1]).map { it.groupValues[1].toInt() to it.groupValues[2].toInt() }.toSet(), nowMs)
            }
            Phase.LOCATING -> {
                val m = CENTER.find(line) ?: return false
                update(state.copy(centerX = m.groupValues[1].toInt(), centerZ = m.groupValues[2].toInt()))
                phase = Phase.READY
                // 重新查询一次再开始，使强制加载清单总是最新的
                if (allowed) ask(Phase.LISTING, "forceload query", nowMs)
            }
            Phase.ADDING -> when {
                isReply(ADDED, line) -> ask(Phase.REMOVING, "forceload remove ${blocks(next)}", nowMs)
                // 刚被别人标记过：不归我们取消
                line.contains("]: No chunks were marked for force loading") -> advance(nowMs)
                else -> return false
            }
            Phase.REMOVING ->
                if (isReply(REMOVED, line) || line.contains("]: No chunks were removed from force loading")) advance(nowMs)
                else return false
            Phase.SAVING -> when (LogParser.saveResult(line)) {
                true -> {
                    update(state.copy(done = state.pending, skipped = emptySet()))
                    if (state.done >= total) finish() else step(nowMs)
                }
                false -> fail(t("世界保存失败"))
                null -> return false
            }
            else -> return false
        }
        return true
    }

    private fun onForcedList(forced: Set<Pair<Int, Int>>, nowMs: Long) {
        // 上次异常退出时还没来得及取消的格子
        val leftover = (next until state.pending).filter { it !in state.skipped && forced.containsAll(chunks(it)) }
        leftover.forEach { send("forceload remove ${blocks(it)}") }
        phase = Phase.READY
        if (state.centerX == null) return ask(Phase.LOCATING, "forceload query ~ ~", nowMs)
        if (!allowed) return
        val users = forced - leftover.flatMap { chunks(it) }.toSet()
        val end = if (next < state.pending) state.pending else minOf(state.done + BATCH, total)
        val skip = (next until end).filter { i -> chunks(i).any { it in users } }
        update(state.copy(pending = end, skipped = state.skipped + skip))
        step(nowMs)
    }

    private fun advance(nowMs: Long) {
        next++
        // 服务端会在一个 tick 内一直执行到命令队列变空为止。若马上发送下一条，这个 tick 就永远不会结束，
        // 玩家进不来，60 秒后还会被看门狗当成卡死而强制关闭
        phase = Phase.GAP
        waitingSince = nowMs
        later { afterGap() }
    }

    @Synchronized
    private fun afterGap() {
        if (phase == Phase.GAP) step(System.currentTimeMillis())
    }

    /** 当前没有未回复的命令时调用，决定下一条命令 */
    private fun step(nowMs: Long) {
        while (next < state.pending && next in state.skipped) next++
        when {
            !allowed -> phase = Phase.READY
            next >= state.pending && state.pending > state.done -> ask(Phase.SAVING, "save-all flush", nowMs)
            next < state.pending -> ask(Phase.ADDING, "forceload add ${blocks(next)}", nowMs)
            else -> ask(Phase.LISTING, "forceload query", nowMs)
        }
    }

    private fun isReply(rx: Regex, line: String): Boolean {
        val m = rx.find(line) ?: return false
        return m.groupValues[1].toInt() to m.groupValues[2].toInt() == chunks(next).first()
    }

    private fun chunks(i: Int): List<Pair<Int, Int>> {
        val (dx, dz) = spiral(i)
        val x = (state.centerX ?: 0) + dx * TILE
        val z = (state.centerZ ?: 0) + dz * TILE
        return (0 until TILE).flatMap { a -> (0 until TILE).map { b -> x + a to z + b } }
    }

    private fun blocks(i: Int): String {
        val c = chunks(i)
        return "${c.first().first * 16} ${c.first().second * 16} ${c.last().first * 16} ${c.last().second * 16}"
    }

    private fun ask(p: Phase, command: String, nowMs: Long) {
        phase = p
        waitingSince = nowMs
        send(command)
    }

    private fun finish() {
        phase = Phase.FINISHED
        show(t("已完成"))
    }

    private fun fail(reason: String) {
        phase = Phase.FAILED
        show(reason)
        notice(t("预生成已停止：%s", reason))
    }

    private fun update(s: PregenState) {
        state = s
        save(s)
    }

    private fun show(what: String) {
        status = t("预生成地形 %s% · %s", minOf(100, state.done * 100 / total), what)
    }

    companion object {
        private const val TILE = 2
        private const val TILE_BLOCKS = TILE * 16
        /** 每这么多格存盘一次并记录进度 */
        private const val BATCH = 64
        private const val REPLY_TIMEOUT_MS = 300_000L
        const val GAP_MS = 50L
        private const val VANILLA_BORDER = 59999968

        /** 剩余空间低于此值（MB）就不再生成 */
        const val MIN_FREE_MB = 2_000L

        /** 按剩余空间决定范围。实测原版地形约 17 KB / 区块：半径 1000 约 280 MB，500 约 70 MB */
        fun autoRadius(freeMb: Long): Int = if (freeMb >= 8_000) 1000 else 500

        // 要求紧跟在日志头 "]: " 之后，聊天行（]: <玩家> …）不会误判。
        // 部分版本的 "Marked %s chunks" 会误印成坐标，因此只看 from 后面的起点
        private val LIST = Regex("""]: (?:(?:A|\d+) force loaded chunks? (?:was|were) found in \S+ at: (.*)|No force loaded chunks were found in .*)$""")
        private val COORDS = Regex("""\[(-?\d+), (-?\d+)]""")
        private val CENTER = Regex("""]: Chunk at \[(-?\d+), (-?\d+)] in \S+ is (?:not )?marked for force loading""")
        private val ADDED = Regex("""]: Marked .* chunks in \S+ from \[(-?\d+), (-?\d+)] to """)
        private val REMOVED = Regex("""]: Unmarked .* chunks in \S+ from \[(-?\d+), (-?\d+)] to """)
        private val UNKNOWN = Regex("""]: Unknown (?:or incomplete )?command""")

        /** 暂停和恢复用不同的门槛，避免在临界点反复启停 */
        fun isHot(h: DeviceHealth, wasHot: Boolean): Boolean {
            val temp = if (wasHot) 40f else 43f
            val headroom = if (wasHot) 0.75f else 0.85f
            // NaN 与任何数比较都是 false，不支持热余量的设备只看电池温度
            return h.batteryTempC >= temp || h.thermalHeadroom >= headroom
        }

        /** 第 [i] 格相对中心的偏移：先中心，再一圈一圈向外，每圈连续 */
        fun spiral(i: Int): Pair<Int, Int> {
            if (i == 0) return 0 to 0
            val r = ceil((sqrt(i + 1.0) - 1) / 2).toInt()
            val side = 2 * r
            val k = i - (side - 1) * (side - 1)
            val n = k % side
            return when (k / side) {
                0 -> -r + n to -r
                1 -> r to -r + n
                2 -> r - n to r
                else -> -r to r - n
            }
        }
    }
}

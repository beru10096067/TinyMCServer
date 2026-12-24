package dev.tinymcserver.app.core.server

import dev.tinymcserver.app.core.i18n.t
import dev.tinymcserver.app.core.util.writeTextAtomic
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** 预生成进度。保存在世界目录里：删除、备份、恢复世界时进度随之一起走。 */
@Serializable
data class PregenState(
    /** 以出生点为中心、已全部生成的正方形半径（方块） */
    val doneRadius: Int = 0,
    /** 已交给 Chunky、尚未完成的半径；0 = 没有 */
    val runningRadius: Int = 0,
    /** 由本功能设置的世界边界半径；0 = 没有设置过 */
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
    val batteryPercent: Int = 100,
    val batteryTempC: Float = 0f,
    /** Android 11+ 的热余量，1.0 = 严重降频；NaN = 设备不支持 */
    val thermalHeadroom: Float = Float.NaN,
)

/**
 * 用 Chunky 从出生点向外分圈预生成主世界，并可让世界边界只开放已生成的范围。
 * 只负责决策：命令经 [send] 发出，服务端日志由 [onLine] 喂入，便于单元测试。
 */
class PregenEngine(
    private val targetRadius: Int,
    private val limitBorder: Boolean,
    viewDistance: Int,
    private var state: PregenState,
    private val send: (String) -> Unit,
    private val save: (PregenState) -> Unit,
    private val notice: (String) -> Unit,
) {
    private enum class Phase { NEW, LOCATING, STARTING, RUNNING, PAUSED, FINISHED, FAILED }

    /** 站在边界上也看不到未生成的区块，所以边界要比已生成范围小这么多 */
    private val margin = (viewDistance + 2) * 16
    private var phase = Phase.NEW
    private var hot = false
    private var center: Pair<String, String>? = null
    private var waitingSince = 0L

    /** 给界面显示的一句话；空串 = 不显示 */
    @Volatile var status: String = ""
        private set

    /** 每隔几秒以及玩家进出时调用 */
    @Synchronized
    fun tick(health: DeviceHealth, players: Int, busy: () -> Boolean, nowMs: Long = System.currentTimeMillis()) {
        hot = isHot(health, hot)
        when (phase) {
            Phase.FAILED, Phase.FINISHED -> return
            Phase.NEW -> {
                send("chunky world minecraft:overworld")
                send("chunky shape square")
                send("chunky quiet 60")
                send("chunky spawn")
                enter(Phase.LOCATING, nowMs)
                return
            }
            Phase.LOCATING, Phase.STARTING -> {
                if (nowMs - waitingSince > REPLY_TIMEOUT_MS) fail(t("Chunky 没有响应"))
                return
            }
            else -> Unit
        }
        val reason = blocker(health, players, busy())
        if (reason != null) {
            if (phase == Phase.RUNNING) {
                send("chunky pause")
                phase = Phase.PAUSED
            }
            show(reason)
        } else if (phase == Phase.PAUSED) {
            startStep(nowMs)
        }
    }

    /** 备份前调用：世界文件即将被读取，不能再写入新区块 */
    @Synchronized
    fun pauseNow() {
        if (phase != Phase.RUNNING && phase != Phase.STARTING) return
        send("chunky pause")
        phase = Phase.PAUSED
        show(t("等待备份完成"))
    }

    @Synchronized
    fun onLine(line: String, nowMs: Long = System.currentTimeMillis()) {
        if (phase == Phase.LOCATING && UNKNOWN.containsMatchIn(line)) {
            fail(t("没有找到 Chunky 模组"))
            return
        }
        val msg = CHUNKY.find(line)?.groupValues?.get(1) ?: return
        when {
            phase == Phase.LOCATING -> CENTER.find(msg)?.let {
                center = it.groupValues[1] to it.groupValues[2]
                applyBorder()
                if (nextRadius() == null) finish() else phase = Phase.PAUSED
            }
            // 上次关服时留下的任务：半径相同就接着做，否则换成新的
            phase == Phase.STARTING && msg.startsWith("A task was already started") ->
                send(if (state.runningRadius == nextRadius()) "chunky continue" else "chunky confirm")
            // 刚暂停的任务还没完全停下，下次检查时再试
            phase == Phase.STARTING && msg.startsWith("Task already started") -> phase = Phase.PAUSED
            phase == Phase.STARTING && (msg.startsWith("Task started") || msg.startsWith("Task continuing")) -> {
                update(state.copy(runningRadius = nextRadius() ?: return))
                phase = Phase.RUNNING
                show(t("正在生成"))
            }
            msg.startsWith("The server only has") -> fail(t("存储空间不足"))
            msg.startsWith("Task finished for minecraft:overworld") && state.runningRadius > 0 -> {
                update(state.copy(doneRadius = state.runningRadius, runningRadius = 0))
                applyBorder()
                notice(t("地形已预生成到半径 %s 方块", state.doneRadius))
                if (nextRadius() == null) finish() else phase = Phase.PAUSED
            }
        }
    }

    private fun startStep(nowMs: Long) {
        val r = nextRadius() ?: return finish()
        send("chunky radius $r")
        send("chunky start")
        enter(Phase.STARTING, nowMs)
    }

    private fun nextRadius(): Int? {
        val first = maxOf(FIRST_RADIUS, margin + 200)
        val target = maxOf(targetRadius, first)
        return when {
            state.doneRadius >= target -> null
            state.doneRadius < first -> first
            else -> minOf(state.doneRadius + STEP, target)
        }
    }

    private fun applyBorder() {
        val (x, z) = center ?: return
        val want = if (limitBorder && state.doneRadius > margin) state.doneRadius - margin else 0
        if (want == state.borderRadius) return
        if (want > 0) {
            send("worldborder center $x $z")
            send("worldborder set ${want * 2}")
        } else {
            send(RESET_BORDER)
        }
        update(state.copy(borderRadius = want))
    }

    private fun blocker(h: DeviceHealth, players: Int, busy: Boolean): String? = when {
        busy -> t("等待备份完成")
        players > 0 -> t("有玩家在线，已暂停")
        hot -> t("手机温度较高，已暂停")
        h.charging -> null
        // 第一圈很小，而且没有它边界就无法生效，因此不要求充电
        state.doneRadius == 0 && h.batteryPercent >= MIN_BATTERY -> null
        else -> t("等待充电")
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

    private fun enter(p: Phase, nowMs: Long) {
        phase = p
        waitingSince = nowMs
    }

    private fun update(s: PregenState) {
        state = s
        save(s)
    }

    private fun show(what: String) {
        status = t("预生成 %s/%s 方块 · %s", state.doneRadius, maxOf(targetRadius, state.doneRadius), what)
    }

    companion object {
        const val FIRST_RADIUS = 400
        const val STEP = 250
        private const val MIN_BATTERY = 30
        private const val REPLY_TIMEOUT_MS = 60_000L
        private const val VANILLA_BORDER = 59999968
        const val RESET_BORDER = "worldborder set $VANILLA_BORDER"

        /** 目标半径大约占用的存储（MB）。实测原版地形约 17 KB / 区块 */
        fun estimateMb(radius: Int): Int {
            val side = radius * 2L / 16
            return (side * side * 17 / 1024).toInt()
        }

        // 要求 "]: [Chunky]" 紧跟在日志头之后，聊天行（]: <玩家> …）不会误判
        private val CHUNKY = Regex("""]: \[Chunky] (.*)$""")
        private val CENTER = Regex("""^Center changed to (-?[\d.]+), (-?[\d.]+?)\.?$""")
        private val UNKNOWN = Regex("""]: Unknown or incomplete command""")

        /** 暂停和恢复用不同的门槛，避免在临界点反复启停 */
        fun isHot(h: DeviceHealth, wasHot: Boolean): Boolean {
            val temp = if (wasHot) 40f else 43f
            val headroom = if (wasHot) 0.75f else 0.85f
            // NaN 与任何数比较都是 false，不支持热余量的设备只看电池温度
            return h.batteryTempC >= temp || h.thermalHeadroom >= headroom
        }
    }
}

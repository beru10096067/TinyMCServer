package dev.tinymcserver.app.core.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PregenTest {
    private val sent = mutableListOf<String>()
    private var state = PregenState()
    private val charging = DeviceHealth(charging = true, batteryTempC = 30f)

    /** 服务端：强制加载中的区块、曾经生成过的区块 */
    private val forced = mutableSetOf<Pair<Int, Int>>()
    private val generated = mutableSetOf<Pair<Int, Int>>()
    private var answered = 0

    private fun engine(target: Int = 100) = PregenEngine(target, state, { sent += it }, { state = it }, {}, { it() })

    private fun PregenEngine.go(h: DeviceHealth = charging, players: Int = 0, busy: Boolean = false, lowStorage: Boolean = false) =
        tick(h, players, busy, lowStorage)

    private fun line(msg: String) = "[05:47:04] [Server thread/INFO] [minecraft/MinecraftServer]: $msg"

    /** 按原版的格式回复最多 [max] 条还没回复的命令 */
    private fun PregenEngine.serve(max: Int = Int.MAX_VALUE) {
        var n = 0
        while (answered < sent.size && n++ < max) onLine(line(reply(sent[answered++])))
    }

    private fun reply(cmd: String): String {
        val a = cmd.split(" ")
        fun area(): List<Pair<Int, Int>> {
            val (x1, z1, x2, z2) = a.drop(2).map { it.toInt() shr 4 }
            return (x1..x2).flatMap { x -> (z1..z2).map { x to it } }
        }
        fun span(c: List<Pair<Int, Int>>) = "from [${c.first().first}, ${c.first().second}] to [${c.last().first}, ${c.last().second}]"
        return when {
            cmd == "forceload query" ->
                if (forced.isEmpty()) "No force loaded chunks were found in minecraft:overworld"
                else "${forced.size} force loaded chunks were found in minecraft:overworld at: " +
                    forced.joinToString { "[${it.first}, ${it.second}]" }
            cmd == "forceload query ~ ~" -> "Chunk at [-2, 3] in minecraft:overworld is not marked for force loading"
            cmd.startsWith("forceload add") -> area().let { c ->
                generated += c
                // 1.20.1 会把数量误印成坐标
                if (forced.addAll(c)) "Marked [0, 0] chunks in minecraft:overworld ${span(c)} to be force loaded"
                else "No chunks were marked for force loading"
            }
            cmd.startsWith("forceload remove") -> area().let { c ->
                if (forced.removeAll(c.toSet())) "Unmarked 4 chunks in minecraft:overworld ${span(c)} for force loading"
                else "No chunks were removed from force loading"
            }
            cmd == "save-all flush" -> "Saved the game"
            else -> "ok"
        }
    }

    @Test fun spiralCoversEverySquareOnce() {
        val r = 5
        val n = (2 * r + 1) * (2 * r + 1)
        val seen = (0 until n).map { PregenEngine.spiral(it) }
        assertEquals(n, seen.toSet().size)
        assertTrue(seen.all { it.first in -r..r && it.second in -r..r })
        assertEquals(seen.map { maxOf(kotlin.math.abs(it.first), kotlin.math.abs(it.second)) }.sorted(), seen.map { maxOf(kotlin.math.abs(it.first), kotlin.math.abs(it.second)) })
    }

    @Test fun generatesWholeAreaAndLeavesNothingForced() {
        val e = engine()
        e.go()
        e.serve()
        // 半径 100 → 中心加 4 圈，9×9 格，每格 4 个区块
        assertEquals(81, state.done)
        assertEquals(81 * 4, generated.size)
        assertTrue(forced.isEmpty())
        assertTrue(e.idle)
        // 全部完成后再次启动，不再发送任何命令
        sent.clear()
        engine().go()
        assertTrue(sent.isEmpty())
    }

    @Test fun neverUnforcesChunksTheUserForced() {
        val mine = setOf(-2 to 3, 1 to 6)
        forced += mine
        val e = engine()
        e.go()
        e.serve()
        assertEquals(81, state.done)
        assertEquals(mine, forced)
    }

    @Test fun pausesBetweenTilesAndContinues() {
        val pauses = listOf<PregenEngine.() -> Unit>(
            { go(players = 1) },
            { go(charging.copy(batteryTempC = 43f)) },
            { go(charging.copy(thermalHeadroom = 0.9f)) },
            { go(charging.copy(charging = false)) },
            { go(busy = true) },
            { go(lowStorage = true) },
            { pauseNow() },
        )
        for (pause in pauses) {
            sent.clear(); answered = 0; state = PregenState(); forced.clear(); generated.clear()
            val e = engine()
            e.go()
            e.serve(20)
            assertTrue(sent.last().startsWith("forceload add") || sent.last().startsWith("forceload remove"))
            e.pause()
            assertFalse(e.idle)
            e.serve()
            assertTrue(e.idle)
            assertTrue(forced.isEmpty())
            val before = generated.size
            assertTrue(before < 81 * 4)
            e.go()
            e.serve()
            assertEquals(81 * 4, generated.size)
        }
    }

    @Test fun clearsLeftoverAfterCrashEvenWhenNotAllowed() {
        val mine = setOf(-2 to 3)
        forced += mine
        val e = engine()
        e.go()
        e.serve(15)
        while (!sent.last().startsWith("forceload remove")) e.serve(1)
        // 在取消标记之前崩溃
        assertEquals(5, forced.size)
        sent.clear(); answered = 0
        val again = engine()
        again.go(charging.copy(charging = false))
        again.serve()
        assertEquals(mine, forced)
        again.go()
        again.serve()
        assertEquals(81, state.done)
        assertEquals(mine, forced)
    }

    @Test fun recordsProgressOnlyAfterSave() {
        val e = engine()
        e.go()
        while (sent.last() != "save-all flush") e.serve(1)
        assertEquals(0, state.done)
        e.serve(1)
        assertEquals(64, state.done)
    }

    @Test fun removesBorderSetByOldVersion() {
        state = PregenState(borderRadius = 840)
        engine().go()
        assertEquals("worldborder set 59999968", sent.first())
        assertEquals(0, state.borderRadius)
    }

    @Test fun ignoresChatAndStopsWithoutCommand() {
        val e = engine()
        e.go()
        assertFalse(e.onLine("[1] [Server thread/INFO]: <Steve> No force loaded chunks were found in x"))
        assertFalse(e.idle)
        assertTrue(e.onLine("[1] [Server thread/INFO]: Unknown or incomplete command, see below for error"))
        assertTrue(e.idle)
        sent.clear()
        e.go()
        assertTrue(sent.isEmpty())
    }

    @Test fun heatHasHysteresisAndIgnoresMissingHeadroom() {
        assertFalse(PregenEngine.isHot(DeviceHealth(batteryTempC = 41f), wasHot = false))
        assertTrue(PregenEngine.isHot(DeviceHealth(batteryTempC = 41f), wasHot = true))
        assertFalse(PregenEngine.isHot(DeviceHealth(thermalHeadroom = Float.NaN), wasHot = true))
    }
}

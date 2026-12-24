package dev.tinymcserver.app.core.server

import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.util.HeapAdvisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PregenTest {
    private val sent = mutableListOf<String>()
    private var state = PregenState()
    private val charging = DeviceHealth(charging = true, batteryTempC = 30f)
    private val onBattery = DeviceHealth(charging = false, batteryPercent = 80, batteryTempC = 30f)

    private fun engine(target: Int = 1000, border: Boolean = true, view: Int = 8) =
        PregenEngine(target, border, view, state, { sent += it }, { state = it }, {})

    private fun PregenEngine.chunky(msg: String) =
        onLine("[05:47:04] [Server thread/INFO] [minecraft/MinecraftServer]: [Chunky] $msg")

    private fun PregenEngine.go(h: DeviceHealth = charging, players: Int = 0, busy: Boolean = false) =
        tick(h, players, { busy })

    private fun PregenEngine.locate() {
        go()
        chunky("Center changed to 16.0, -48.0.")
        sent.clear()
    }

    private fun PregenEngine.finishStep(h: DeviceHealth = charging) {
        go(h)
        chunky("Task started in minecraft:overworld for the square region centered at 16, -48 with radius 1.")
        chunky("Task finished for minecraft:overworld. Processed: 1 chunks (100.00%), Total time: 0:00:01")
    }

    @Test fun expandsInRingsAndOpensBorderBehind() {
        val e = engine()
        e.locate()
        e.finishStep()
        assertEquals(400, state.doneRadius)
        // 边界 = 已生成半径 - (视距 + 2) 个区块，直径 = 2 倍
        assertEquals(
            listOf("chunky radius 400", "chunky start", "worldborder center 16.0 -48.0", "worldborder set 480"), sent,
        )
        repeat(3) { e.finishStep() }
        assertEquals(1000, state.doneRadius)
        assertEquals(840, state.borderRadius)
        sent.clear()
        e.go()
        assertTrue(sent.isEmpty())
    }

    @Test fun pausesForPlayersHeatAndBackupThenContinues() {
        for ((h, players, busy) in listOf(
            Triple(charging, 1, false),
            Triple(charging.copy(batteryTempC = 43f), 0, false),
            Triple(charging.copy(thermalHeadroom = 0.9f), 0, false),
            Triple(charging, 0, true),
        )) {
            sent.clear(); state = PregenState()
            val e = engine()
            e.locate()
            e.go()
            e.chunky("Task started in minecraft:overworld for ...")
            sent.clear()
            e.go(h, players, busy)
            assertEquals(listOf("chunky pause"), sent)
            sent.clear()
            e.go()
            assertEquals(listOf("chunky radius 400", "chunky start"), sent)
            e.chunky("A task was already started for this world. To continue running it, type 'chunky continue'.")
            assertEquals("chunky continue", sent.last())
        }
    }

    @Test fun onlyFirstRingRunsOnBattery() {
        val e = engine()
        e.locate()
        e.finishStep(onBattery)
        assertEquals(400, state.doneRadius)
        sent.clear()
        e.go(onBattery)
        assertTrue(sent.isEmpty())
    }

    @Test fun replacesSavedTaskWithDifferentRadius() {
        state = PregenState(doneRadius = 400, runningRadius = 900)
        val e = engine()
        e.locate()
        e.go()
        e.chunky("A task was already started for this world. ...")
        assertEquals("chunky confirm", sent.last())
    }

    @Test fun retriesWhenPausedTaskIsStillStopping() {
        val e = engine()
        e.locate()
        e.go()
        e.chunky("Task already started for minecraft:overworld!")
        sent.clear()
        e.go()
        assertEquals(listOf("chunky radius 400", "chunky start"), sent)
    }

    @Test fun turningBorderOffRestoresVanillaBorder() {
        state = PregenState(doneRadius = 1000, borderRadius = 840)
        val e = engine(border = false)
        e.go()
        e.chunky("Center changed to 0.0, 0.0.")
        assertEquals("worldborder set 59999968", sent.last())
        assertEquals(0, state.borderRadius)
    }

    @Test fun ignoresChatAndReportsMissingChunky() {
        val e = engine()
        e.locate()
        e.go()
        e.chunky("Task started in minecraft:overworld for ...")
        e.onLine("[1] [Server thread/INFO]: <Steve> [Chunky] Task finished for minecraft:overworld.")
        assertEquals(0, state.doneRadius)

        val none = engine()
        none.go()
        none.onLine("[1] [Server thread/INFO]: Unknown or incomplete command, see below for error")
        sent.clear()
        none.go()
        assertTrue(sent.isEmpty())
    }

    @Test fun heatHasHysteresisAndIgnoresMissingHeadroom() {
        assertFalse(PregenEngine.isHot(DeviceHealth(batteryTempC = 41f), wasHot = false))
        assertTrue(PregenEngine.isHot(DeviceHealth(batteryTempC = 41f), wasHot = true))
        assertFalse(PregenEngine.isHot(DeviceHealth(thermalHeadroom = Float.NaN), wasHot = true))
    }

    @Test fun bundledModsSkipPresentAndConflicting() {
        val cfg = InstanceConfig("t", "forge", "1.20.1", lightMods = true, pregenRadius = 1000)
        assertEquals(listOf("radium", "modernfix", "chunky"), BundledMods.missing(cfg, emptyList()).map { it.key })
        assertEquals(listOf("modernfix"), BundledMods.missing(cfg, listOf("canary-mc1.20.1.jar", "Chunky-1.3.146.jar")).map { it.key })
        assertTrue(BundledMods.missing(cfg.copy(mcVersion = "1.21.1"), emptyList()).isEmpty())
    }

    @Test fun distancesFollowRam() {
        assertEquals(5 to 4, HeapAdvisor.defaultDistances(3_700))
        assertEquals(6 to 5, HeapAdvisor.defaultDistances(7_400))
        assertEquals(8 to 6, HeapAdvisor.defaultDistances(11_300))
    }
}

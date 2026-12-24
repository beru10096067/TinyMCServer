package dev.tinymcserver.app.core.server

import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.model.InstanceState
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.util.HeapAdvisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServerRulesTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `同じ計算の省略は Forge 1_20_1 だけに付ける`() {
        assertTrue(PhoneAgent.usesMemo(InstanceConfig("a", "forge", "1.20.1")))
        assertFalse(PhoneAgent.usesMemo(InstanceConfig("a", "forge", "1.21.1")))
        assertFalse(PhoneAgent.usesMemo(InstanceConfig("a", "vanilla", "1.20.1")))
    }

    @Test fun `exit state`() {
        assertEquals(InstanceState.STOPPED, LifecyclePolicy.finalState(true, 143, true))
        assertEquals(InstanceState.STOPPED, LifecyclePolicy.finalState(false, 0, true))
        assertEquals(InstanceState.CRASHED, LifecyclePolicy.finalState(false, 0, false))
        assertEquals(InstanceState.CRASHED, LifecyclePolicy.finalState(false, 134, true))
    }

    @Test fun `restart counter resets after a stable run`() {
        assertEquals(1, LifecyclePolicy.nextRestart(0, 1000))
        assertNull(LifecyclePolicy.nextRestart(5, 1000))
        assertEquals(1, LifecyclePolicy.nextRestart(5, LifecyclePolicy.STABLE_MS))
    }

    @Test fun `save confirmation lines`() {
        assertEquals(true, LogParser.saveResult("[12:00:00] [Server thread/INFO]: Saved the game"))
        assertNull(LogParser.saveResult("[12:00:00] [Server thread/INFO]: <Steve> Saved the game"))
        assertNull(LogParser.saveResult("[12:00:00] [Server thread/INFO]: Automatic saving is now disabled"))
        assertEquals(false, LogParser.saveResult("[12:00:00] [Server thread/INFO]: Unknown or incomplete command, see below for error"))
    }

    @Test fun `crash report name matches what the JVM writes`() {
        assertTrue(CrashDiagnostics.isReport("hs_err_985.log"))
        assertTrue(CrashDiagnostics.isReport("hs_err_pid985.log"))
        val f = File(tmp.root, "hs_err_1.log").apply { writeText("# SIGSEGV\n"); setLastModified(1_000_000) }
        assertEquals(f, CrashDiagnostics.readHsErr(tmp.root)!!.first)
        assertNull(CrashDiagnostics.readHsErr(tmp.root, since = 2_000_000))
    }

    @Test fun `xms never exceeds xmx`() {
        val args = LaunchArgs.build(
            File("/jre"), InstanceConfig("a", xmsMb = 4096, xmxMb = 2048), tmp.root, File("server.jar"),
        )
        assertTrue("-Xms2048M" in args && "-Xmx2048M" in args)
    }

    @Test fun `heap suggestion for common phones`() {
        assertEquals(4096, HeapAdvisor.defaultXmx(11_300))
        assertEquals(3072, HeapAdvisor.defaultXmx(7_400))
        assertEquals(8192, HeapAdvisor.maxXmx(11_300))
    }

    @Test fun `mods folder only for mod loaders`() {
        assertEquals("mods", ServerType.FABRIC.contentDirName)
        assertEquals("mods", ServerType.FORGE.contentDirName)
        assertEquals("mods", ServerType.NEOFORGE.contentDirName)
        assertEquals("plugins", ServerType.PAPER.contentDirName)
    }

    @Test fun `forge versions and builds`() {
        val promos = """{"promos":{"1.16.5-recommended":"36.2.34","1.7.10_pre4-latest":"10.12.2.1149",
            "1.20.1-latest":"47.4.9","1.20.1-recommended":"47.4.0","1.21-latest":"51.0.33","1.21.10-latest":"60.1.18","26.2-latest":"65.1.10"}}"""
        assertEquals(listOf("26.2", "1.21.10", "1.21", "1.20.1"), ServerProvider.parseForgeVersions(promos))
        val b = ServerProvider.parseForgeBuild(promos, "1.20.1")!!
        assertEquals("1.20.1-47.4.0", b.version)
        assertEquals(
            "https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.4.0/forge-1.20.1-47.4.0-installer.jar",
            b.installerUrl,
        )
        assertEquals("1.21-51.0.33", ServerProvider.parseForgeBuild(promos, "1.21")!!.version)
        assertNull(ServerProvider.parseForgeBuild(promos, "1.18"))
    }

    @Test fun `neoforge versions map to minecraft versions`() {
        fun xml(vararg v: String) = v.joinToString("") { "<version>$it</version>" }
        val m = ServerProvider.parseNeoForge(
            xml(
                "26.1.0.0-alpha.1+snapshot-1", "26.1.0.19-beta", "26.1.2.9", "26.1.2.130", "26.1.2.131-beta", "26.2.0.95",
                "20.4.253", "20.4.90", "21.0.167", "21.10.64", "0.25w14craftmine.3-beta",
            ),
            xml("1.20.1-47.1.99", "1.20.1-47.1.106", "47.1.82"),
        ).mapValues { it.value.version }
        assertEquals(
            mapOf(
                "26.1" to "26.1.0.19-beta", "26.1.2" to "26.1.2.130", "26.2" to "26.2.0.95", "1.20.4" to "20.4.253",
                "1.21" to "21.0.167", "1.21.10" to "21.10.64", "1.20.1" to "1.20.1-47.1.106",
            ),
            m,
        )
    }

    @Test fun `only forge starts from an args file`() {
        val jar = File(tmp.root, "x")
        val forge = LaunchArgs.build(File("/jre"), InstanceConfig("a", "forge", "1.20.1"), tmp.root, jar)
        assertEquals(listOf("@${jar.absolutePath}", "nogui"), forge.takeLast(2))
        assertTrue("-jar" !in forge)
        val paper = LaunchArgs.build(File("/jre"), InstanceConfig("a", "paper", "1.20.1"), tmp.root, jar)
        val agent = LaunchArgs.build(File("/jre"), InstanceConfig("a", "paper", "1.20.1"), tmp.root, jar, LaunchArgs.agent(File("/a/lib.so"), File("/a/memo.jar")))
        assertTrue(agent.indexOf("-agentpath:/a/lib.so=/a/memo.jar") in 1 until agent.indexOf("-jar"))
        assertEquals(listOf("-jar", jar.absolutePath, "nogui"), paper.takeLast(3))
    }

    @Test fun `forge log lines are understood`() {
        assertEquals("Steve", LogParser.join("[12:00:00] [Server thread/INFO] [minecraft/MinecraftServer]: Steve joined the game"))
        assertEquals(true, LogParser.saveResult("[12:00:00] [Server thread/INFO] [minecraft/MinecraftServer]: Saved the game"))
        assertTrue(LogParser.isReady("[12:00:00] [Server thread/INFO] [minecraft/DedicatedServer]: Done (9.1s)! For help, type \"help\""))
    }
}

package dev.tinymcserver.app.core.server

import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.model.InstanceState
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.util.HeapAdvisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServerRulesTest {

    @get:Rule val tmp = TemporaryFolder()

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
        assertEquals("plugins", ServerType.PAPER.contentDirName)
    }
}

package dev.tinymcserver.app.core.server

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import dev.tinymcserver.app.core.backup.BackupManager
import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.model.InstanceState
import dev.tinymcserver.app.core.model.ServerInstance
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.storage.EulaManager
import dev.tinymcserver.app.core.storage.InstanceStore
import dev.tinymcserver.app.core.storage.Paths
import dev.tinymcserver.app.core.util.ProcessUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile

/** 用本机的 java 启动一个模拟服务端（[FakeServer]），验证真实进程的启停、重启与在线备份 */
class RuntimeControllerTest {

    /** 只提供被测代码用到的目录；assets 是 SDK 的空桩，JNA 准备步骤会自行跳过 */
    private val ctx = object : ContextWrapper(null) {
        private val root = Files.createTempDirectory("tinymc").toFile()
        private val stubAssets = AssetManager::class.java.getDeclaredConstructor()
            .apply { isAccessible = true }.newInstance()
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getAssets(): AssetManager = stubAssets
    }
    private lateinit var inst: ServerInstance
    private lateinit var dir: File
    private lateinit var c: RuntimeController

    @Before fun setUp() {
        inst = ServerInstance(
            InstanceStore.newId(),
            InstanceConfig("t", "vanilla", "1.20.1", jreMajor = 17, xmsMb = 64, xmxMb = 128),
            0L,
        )
        InstanceStore.add(ctx, inst)
        dir = Paths.instanceDir(ctx, inst.id)
        val java = Paths.jreJava(ctx, 17)
        if (!java.exists()) {
            java.parentFile!!.mkdirs()
            Files.createSymbolicLink(java.toPath(), File(System.getProperty("java.home"), "bin/java").toPath())
        }
        writeJar(File(dir, "server.jar"), "FakeServer")
        EulaManager.accept(dir)
        c = ServerManager.controller(ctx, inst)
    }

    /** 以 [classes] 的第一个为主类打包 */
    private fun writeJar(file: File, vararg classes: String) =
        JarOutputStream(file.outputStream()).use { jar ->
            jar.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jar.write("Manifest-Version: 1.0\nMain-Class: ${classes[0]}\n".toByteArray())
            jar.closeEntry()
            for (name in classes) {
                jar.putNextEntry(JarEntry("$name.class"))
                javaClass.classLoader!!.getResourceAsStream("$name.class")!!.use { it.copyTo(jar) }
                jar.closeEntry()
            }
        }

    private fun installForge(mode: String, isCancelled: () -> Boolean = { false }): File {
        inst = inst.copy(
            config = inst.config.copy(typeKey = ServerType.FORGE.key),
            jarFile = ServerType.FORGE.jarFileName,
        )
        c.instance = inst
        File(dir, "server.jar").delete()
        File(dir, "mode").writeText(mode)
        val installer = File(dir, "forge-installer.jar")
        writeJar(installer, "FakeForgeInstaller", "FakeServer")
        val build = ServerProvider.LoaderBuild("", "net.minecraftforge:forge", "1.20.1-47.4.0")
        return runBlocking {
            ForgeInstaller.run(Paths.jreHome(ctx, 17), inst.config, dir, installer, build, isCancelled) { _, _ -> }
        }
    }

    @After fun tearDown() { c.requestStop(); runBlocking { c.awaitExit(15_000) } }

    private fun await(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout: $what\n" + c.log.value.joinToString("\n"))
            Thread.sleep(50)
        }
    }

    private fun startReady() {
        val before = File(dir, "commands.log").let { if (it.exists()) it.readLines().count { l -> l == "READY" } else 0 }
        c.start()
        await("ready") {
            File(dir, "commands.log").let { it.exists() && it.readLines().count { l -> l == "READY" } > before }
        }
        await("ready line") { c.log.value.any { it.contains("Done (") } }
    }

    private fun awaitState(s: InstanceState) = await("state $s") { c.state.value.state == s }

    @Test fun `stop then immediate restart gives a healthy second run`() {
        startReady()
        c.requestStop()
        awaitState(InstanceState.STOPPED)
        startReady()
        assertEquals(InstanceState.RUNNING, c.state.value.state)
    }

    @Test fun `old stop timer does not kill the next run`() {
        startReady()
        c.requestStop()
        awaitState(InstanceState.STOPPED)
        startReady()
        Thread.sleep(65_000)
        assertEquals(InstanceState.RUNNING, c.state.value.state)
    }

    @Test fun `typing stop in the console is not a crash`() {
        c.instance = inst.copy(config = inst.config.copy(autoRestart = true))
        startReady()
        c.sendCommand("stop")
        awaitState(InstanceState.STOPPED)
        assertFalse(c.needsKeepAlive)
    }

    @Test fun `crash schedules a restart and keeps the service alive`() {
        c.instance = inst.copy(config = inst.config.copy(autoRestart = true))
        startReady()
        c.sendCommand("crash")
        awaitState(InstanceState.CRASHED)
        assertTrue(c.needsKeepAlive)
        awaitState(InstanceState.RUNNING)
    }

    @Test fun `live backup pauses saving and resumes it`() {
        startReady()
        val zip = runBlocking { BackupManager.backup(ctx, inst, worldOnly = true) }
        ZipFile(zip).use { z ->
            val e = z.getEntry("world/level.dat")
            assertEquals("flushed", z.getInputStream(e).reader().readText())
        }
        await("save-on") { File(dir, "commands.log").readLines().contains("save-on") }
        val cmds = File(dir, "commands.log").readLines().filter { it.startsWith("save") }
        assertEquals(listOf("save-off", "save-all flush", "save-on"), cmds)
        assertThrows(IllegalStateException::class.java) { runBlocking { BackupManager.restore(ctx, inst, zip) } }
    }

    @Test fun `properties edits reach the instance at start`() {
        File(dir, "server.properties").writeText("server-port=25999\nwhite-list=true\n")
        startReady()
        val saved = InstanceStore.load(ctx).first { it.id == inst.id }.config
        assertEquals(25999, saved.port)
        assertTrue(saved.whitelist)
    }

    @Test fun `forge installs, starts from the args file and stops`() {
        val target = installForge("ok")
        assertEquals(c.jar, target)
        startReady()
        val pid = ProcessUtil.findPid(LaunchArgs.processMarker(dir))
        assertTrue(pid > 0)
        c.requestStop()
        awaitState(InstanceState.STOPPED)
    }

    @Test fun `forge without an args file starts from the shim jar`() {
        assertEquals("-jar forge-1.20.1-47.4.0-shim.jar\n", installForge("shim").readText())
        startReady()
    }

    @Test fun `forge installer that exits 0 without installing is a failure`() {
        installForge("ok")
        assertThrows(RuntimeException::class.java) { installForge("silent") }
        assertFalse(c.jar.exists())
    }

    @Test fun `failed forge installer leaves nothing startable`() {
        val e = assertThrows(RuntimeException::class.java) { installForge("fail") }
        assertTrue(e.message!!, e.message!!.contains("Failed to download version manifest"))
        assertFalse(c.jar.exists())
    }

    @Test fun `cancelling kills the forge installer`() {
        val start = System.currentTimeMillis()
        assertThrows(CancellationException::class.java) {
            installForge("hang") { System.currentTimeMillis() - start > 2_000 }
        }
        assertEquals(-1L, ProcessUtil.findPid(LaunchArgs.processMarker(dir)))
        assertFalse(c.jar.exists())
    }

    @Test fun `no start while an installation is running`() {
        runBlocking {
            c.withMaintenance {
                assertTrue(c.needsKeepAlive)
                c.start()
                assertEquals(InstanceState.STOPPED, c.state.value.state)
            }
        }
        assertFalse(c.needsKeepAlive)
    }
}

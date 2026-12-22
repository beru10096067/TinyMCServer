package dev.tinymcserver.app.core.storage

import dev.tinymcserver.app.core.model.InstanceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Properties

class ServerPropertiesTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test fun `edits in the file survive the next start`() {
        val f = File(tmp.root, "server.properties")
        val cfg = InstanceConfig("a")
        ServerProperties.applyConfig(f, cfg)
        f.writeText(f.readText().replace("white-list=false", "white-list=true").replace("server-port=25565", "server-port=25570"))
        val merged = ServerProperties.mergeInto(cfg, f)
        ServerProperties.applyConfig(f, merged)
        assertTrue(merged.whitelist)
        val map = ServerProperties.parse(f.readText())
        assertEquals("true", map["white-list"])
        assertEquals("25570", map["server-port"])
    }

    @Test fun `bad values keep the stored setting`() {
        val f = File(tmp.root, "server.properties").apply { writeText("server-port=abc\nonline-mode=\nview-distance=999\n") }
        assertEquals(InstanceConfig("a"), ServerProperties.mergeInto(InstanceConfig("a"), f))
    }

    @Test fun `motd survives a rewrite by the server`() {
        val f = File(tmp.root, "server.properties")
        val cfg = InstanceConfig("a", motd = "日本語 §a: 1=1! \\n二行目")
        ServerProperties.applyConfig(f, cfg)
        // 服务端用 java.util.Properties 读入再写出
        val p = Properties().apply { f.inputStream().use { load(it) } }
        assertEquals("日本語 §a: 1=1! \n二行目", p.getProperty("motd"))
        f.outputStream().use { p.store(it, null) }
        assertEquals(cfg.motd, ServerProperties.mergeInto(cfg.copy(motd = "x"), f).motd)
    }
}

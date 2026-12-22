package dev.tinymcserver.app.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class BackupArchiveTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun File.put(path: String, text: String) =
        File(this, path).apply { parentFile!!.mkdirs(); writeText(text) }

    private fun packTo(dir: File, roots: List<File>, name: String = "b.zip"): File {
        val out = File(dir, "backups/$name").apply { parentFile!!.mkdirs() }
        return BackupArchive.publish(BackupArchive.pack(dir, roots, out), out)
    }

    @Test fun `world backup follows level-name and finds extra worlds`() {
        val d = tmp.root
        d.put("survival/level.dat", "x"); d.put("survival_nether/DIM-1/r.mca", "n")
        d.put("lobby/level.dat", "l"); d.put("plugins/a.jar", "p")
        val names = BackupArchive.worldRoots(d, "survival").map { it.name }.toSet()
        assertEquals(setOf("survival", "survival_nether", "lobby"), names)
    }

    @Test fun `no world means an error and no leftover file`() {
        val d = tmp.root
        val e = assertThrows(BackupArchive.ArchiveException::class.java) { packTo(d, emptyList()) }
        assertEquals(BackupArchive.Reason.NO_WORLD, e.reason)
        assertEquals(0, File(d, "backups").listFiles()!!.size)
    }

    @Test fun `restore replaces the world without mixing newer files`() {
        val d = tmp.root
        d.put("world/level.dat", "old"); d.put("world/region/r.0.0.mca", "old")
        val zip = packTo(d, BackupArchive.worldRoots(d, "world"))
        d.put("world/level.dat", "new"); d.put("world/region/r.9.9.mca", "new")
        d.put("world_nether/DIM-1/r.mca", "new"); d.put("server.properties", "keep")

        BackupArchive.unpack(zip, d)

        assertEquals("old", File(d, "world/level.dat").readText())
        assertFalse(File(d, "world/region/r.9.9.mca").exists())
        assertFalse(File(d, "world_nether").exists())
        assertEquals("keep", File(d, "server.properties").readText())
        assertTrue(zip.exists())
        assertTrue(d.listFiles()!!.none { it.name.startsWith(".restore") })
    }

    @Test fun `full backup skips backups and tmp and round trips`() {
        val d = tmp.root
        d.put("world/level.dat", "w"); d.put("mods/a.jar", "a"); d.put("tmp/x", "t"); d.put("eula.txt", "eula=true")
        val zip = packTo(d, BackupArchive.fullRoots(d))
        d.put("mods/b.jar", "b"); File(d, "eula.txt").delete()
        BackupArchive.unpack(zip, d)
        assertEquals(listOf("a.jar"), File(d, "mods").list()!!.toList())
        assertEquals("eula=true", File(d, "eula.txt").readText())
        assertEquals("t", File(d, "tmp/x").readText())
    }

    @Test fun `nested world does not wipe sibling worlds`() {
        val d = tmp.root
        d.put("worlds/a/level.dat", "a1")
        val zip = packTo(d, BackupArchive.worldRoots(d, "worlds/a"))
        d.put("worlds/a/level.dat", "a2"); d.put("worlds/b/level.dat", "b")
        BackupArchive.unpack(zip, d)
        assertEquals("a1", File(d, "worlds/a/level.dat").readText())
        assertEquals("b", File(d, "worlds/b/level.dat").readText())
    }

    @Test fun `truncated zip leaves everything untouched`() {
        val d = tmp.root
        d.put("world/level.dat", "good")
        val zip = packTo(d, BackupArchive.worldRoots(d, "world"))
        zip.writeBytes(zip.readBytes().let { it.copyOf(it.size / 2) })
        d.put("world/level.dat", "current")
        assertThrows(BackupArchive.ArchiveException::class.java) { BackupArchive.unpack(zip, d) }
        assertEquals("current", File(d, "world/level.dat").readText())
    }

    @Test fun `corrupt entry leaves everything untouched`() {
        val d = tmp.root
        d.put("world/level.dat", "A".repeat(5000)); d.put("world/z.dat", (1..5000).joinToString())
        val zip = packTo(d, BackupArchive.worldRoots(d, "world"))
        val bytes = zip.readBytes()
        for (i in bytes.size / 3 until bytes.size / 3 + 40) bytes[i] = (bytes[i].toInt() xor 0x5A).toByte()
        zip.writeBytes(bytes)
        d.put("world/level.dat", "current")
        assertThrows(IOException::class.java) { BackupArchive.unpack(zip, d) }
        assertEquals("current", File(d, "world/level.dat").readText())
    }

    @Test fun `interrupted restore is rolled back`() {
        val d = tmp.root
        // 替换到一半被杀：world 已换成新内容，原件在中转目录；extra 是还原时新放进来的
        d.put("world/level.dat", "half"); d.put("extra", "half")
        d.put(".restore_old/world/level.dat", "original"); d.put(".restore_old/.units", "+world\n-extra\n+mods\n")
        d.put("mods/a.jar", "a")
        BackupArchive.recover(d)
        assertEquals("original", File(d, "world/level.dat").readText())
        assertFalse(File(d, "extra").exists())
        assertEquals("a", File(d, "mods/a.jar").readText())
        assertFalse(File(d, ".restore_old").exists())
    }
}

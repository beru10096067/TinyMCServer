package dev.tinymcserver.app.core.runtime

import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自检 jar 要在内置的 JRE 17 / 21 / 25 上都能运行，因此字节码不能高于 Java 17。 */
class ProbeJarTest {
    @Test
    fun `selftest jar targets java 17`() {
        ZipFile(File("src/main/assets/runtime/selftest.jar")).use { zip ->
            val classes = zip.entries().asSequence().filter { it.name.endsWith(".class") }.toList()
            assertTrue("jar has no classes", classes.isNotEmpty())
            for (entry in classes) {
                DataInputStream(zip.getInputStream(entry)).use { input ->
                    assertEquals(entry.name, 0xCAFEBABE.toInt(), input.readInt())
                    input.readUnsignedShort()
                    val major = input.readUnsignedShort()
                    assertTrue("${entry.name}: class version $major", major <= 61)
                }
            }
        }
    }
}

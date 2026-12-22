package dev.tinymcserver.app.core.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException

class HttpDownloadTest {

    @get:Rule val tmp = TemporaryFolder()
    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    private val url get() = "http://127.0.0.1:${server.localPort}/f"

    @Before fun up() {
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    s.use {
                        val input = it.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) Unit
                        it.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: close\r\n\r\nnew".toByteArray()
                        )
                    }
                }
            }
        }
    }

    @After fun down() = server.close()

    @Test fun `success replaces the file`() {
        val f = File(tmp.root, "server.jar").apply { writeText("old") }
        Http.download(url, f, expectedSize = 3)
        assertEquals("new", f.readText())
    }

    @Test fun `failure and cancel keep the old file`() {
        val f = File(tmp.root, "server.jar").apply { writeText("old") }
        assertThrows(RuntimeException::class.java) { Http.download(url, f, expectedSize = 99) }
        assertThrows(IllegalStateException::class.java) { Http.download(url, f, verify = { error("hash") }) }
        assertThrows(CancellationException::class.java) { Http.download(url, f, isCancelled = { true }) }
        assertEquals("old", f.readText())
        assertEquals(listOf("server.jar"), tmp.root.list()!!.toList())
    }
}

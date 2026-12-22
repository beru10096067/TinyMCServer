package dev.tinymcserver.app.core.net

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import kotlin.coroutines.cancellation.CancellationException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class HttpDownloadTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var server: HttpServer
    private val url get() = "http://127.0.0.1:${server.address.port}/f"

    @Before fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/f") { ex -> ex.sendResponseHeaders(200, 3); ex.responseBody.use { it.write("new".toByteArray()) } }
            start()
        }
    }

    @After fun down() = server.stop(0)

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

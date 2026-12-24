package dev.tinymcserver.app.core.tunnel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** playit.gg の代わりのサーバーと、playitd の代わりのプログラムで、連携から切断までを通す */
class FriendTunnelTest {

    @get:Rule val tmp = TemporaryFolder()

    private class MemoryStore : TunnelStore {
        @Volatile override var secret: String? = null
        @Volatile override var tunnelId: String? = null
        @Volatile override var address: String? = null
        @Volatile override var claimCode: String? = null
        @Volatile override var claimAt = 0L
        @Volatile override var enabled = true
    }

    // ---- 偽の playit.gg ----
    private val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    @Volatile private var claim = "\"WaitingForUserVisit\""
    @Volatile private var createAnswer = ok("""{"id":"t1"}""")
    @Volatile private var rejectNewShape = false
    @Volatile private var localPort: Int? = null

    private val http = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { server ->
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { s.use(::serve) } }
            }
        }
    }

    private fun serve(s: Socket) {
        val input = s.getInputStream().bufferedReader()
        val path = input.readLine().split(" ")[1]
        val headers = generateSequence { input.readLine().takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(":").lowercase() to it.substringAfter(":").trim() }
        val body = CharArray(headers.getValue("content-length").toInt())
        var n = 0
        while (n < body.size) n += input.read(body, n, body.size - n)
        val request = Json.parseToJsonElement(String(body)).jsonObject
        calls += path to request
        val out = answer(path, request, headers["authorization"])
        s.getOutputStream().write(
            "HTTP/1.1 200 OK\r\nContent-Length: ${out.length}\r\nConnection: close\r\n\r\n$out".toByteArray()
        )
    }

    private fun answer(path: String, body: JsonObject, auth: String?): String {
        if (!path.startsWith("/claim/") && auth != "Agent-Key $KEY") {
            return """{"status":"error","data":{"type":"auth","message":"InvalidAgentKey"}}"""
        }
        return when (path) {
            "/claim/setup" -> ok(claim)
            "/claim/exchange" -> ok("""{"secret_key":"$KEY"}""")
            "/v1/agents/rundata" -> ok(
                """{"agent_id":"a1","pending":[],"notices":[],"tunnels":[""" + (localPort?.let {
                    """{"id":"t1","display_address":"$ADDRESS","tunnel_type":"minecraft-java","disabled_reason":null,
                       "agent_config":{"fields":[{"name":"local_ip","value":"127.0.0.1"},{"name":"local_port","value":"$it"}]}}"""
                } ?: "") + "]}"
            )
            "/v1/tunnels/create" ->
                if (rejectNewShape && "protocol" in body) {
                    """{"status":"error","data":{"type":"validation","message":"missing field `ports`"}}"""
                } else {
                    createAnswer.also { if ("success" in it) localPort = port(body) }
                }
            "/v1/tunnels/config" -> { localPort = port(body); ok("null") }
            else -> error(path)
        }
    }

    private fun port(body: JsonObject) =
        Regex("\"local_port\",\"value\":\"(\\d+)\"").find(body.toString())!!.groupValues[1].toInt()

    // ---- 偽の playitd ----
    private val store = MemoryStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val agentLog by lazy { File(tmp.root, "agent.log") }
    @Volatile private var agentSays = RUNNING

    private fun tunnel() = FriendTunnel(
        api = PlayitApi("http://127.0.0.1:${http.localPort}", "test"),
        store = store,
        scope = scope,
        timing = FriendTunnel.Timing(poll = 20, retry = 60),
    ) { onState ->
        val script = "echo start >> \"$1\"; read -r _; echo \"$2\"; cat > /dev/null; echo stop >> \"$1\""
        val command = listOf("/bin/sh", "-c", script, "sh", agentLog.path, agentSays)
        PlayitAgent(command, tmp.root, tmp.root, onState)
    }

    private fun agentEvents() = if (agentLog.exists()) agentLog.readLines() else emptyList()

    private fun count(path: String) = calls.count { it.first == path }

    private fun FriendTunnel.await(what: String, ok: (TunnelState) -> Boolean) = until("$what: ${state.value}") { ok(state.value) }

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!ok()) {
            check(System.currentTimeMillis() < end) { "timeout: $what $calls" }
            Thread.sleep(10)
        }
    }

    @After fun down() {
        scope.cancel()
        http.close()
    }

    /** 承認するとアドレスを受け取り、用が済んだら接続ソフトを止める */
    @Test fun approvalGivesAddressThenAgentStops() {
        val t = tunnel()
        val url = t.link()
        assertTrue(url, url.matches(Regex("https://playit\\.gg/claim/[0-9a-f]{10}")))
        assertEquals("押し直しても同じページ", url, t.link())
        until("claim") { count("/claim/setup") > 1 }
        assertNull(store.secret)

        claim = "\"UserAccepted\""
        t.await("address") { it.address == ADDRESS }
        assertTrue(t.state.value.linked)
        assertNull(t.state.value.claimUrl)
        assertEquals(KEY, store.secret)
        until("agent stopped") { agentEvents() == listOf("start", "stop") }
        assertEquals(1, count("/v1/tunnels/create"))
        assertFalse(t.state.value.online)
    }

    /** サーバーの起動と停止に合わせてつなぎ、ポートが違えば向け直す */
    @Test fun followsServerStartAndStopAndRepointsPort() {
        linked(port = 25565)
        val t = tunnel()
        t.onServerStarted("a", 25570)
        t.await("online") { it.online && it.serving == "a" }
        assertEquals(25570, localPort)

        // 2つ目は、1つ目が動いている間は奪わない。1つ目が止まったら引き継ぐ
        t.onServerStarted("b", 25580)
        Thread.sleep(100)
        assertEquals("a", t.state.value.serving)
        t.onServerStopped("a")
        t.await("next server") { it.serving == "b" }
        assertEquals(25580, localPort)

        t.onServerStopped("b")
        until("agent stopped") { agentEvents() == listOf("start", "stop") }
        assertFalse(t.state.value.online)
        assertEquals("アドレスは変わらない", ADDRESS, t.state.value.address)
        assertEquals(0, count("/v1/tunnels/create"))
    }

    /** オフにすると、サーバーが動いていてもつながない */
    @Test fun offMeansNoConnectionEvenWhileServerRuns() {
        linked(port = 25565)
        val t = tunnel()
        t.setEnabled(false)
        t.onServerStarted("a", 25565)
        Thread.sleep(150)
        assertEquals(emptyList<String>(), agentEvents())
        t.setEnabled(true)
        t.await("online") { it.online }
        t.setEnabled(false)
        until("agent stopped") { agentEvents() == listOf("start", "stop") }
    }

    /** メールの確認が済んだら、自動で続きが進む */
    @Test fun continuesByItselfAfterEmailVerification() {
        store.secret = KEY
        createAnswer = """{"status":"fail","data":"RequiresVerifiedAccount"}"""
        val t = tunnel()
        t.await("verify") { it.problem == Problem.VERIFY_EMAIL }
        createAnswer = ok("""{"id":"t1"}""")
        t.await("address") { it.address == ADDRESS && it.problem == null }
    }

    /** もう一方の項目名しか受け付けなくても作れる */
    @Test fun fallsBackToTheOtherRequestShape() {
        store.secret = KEY
        rejectNewShape = true
        val t = tunnel()
        t.await("address") { it.address == ADDRESS }
        val last = calls.last { it.first == "/v1/tunnels/create" }.second
        assertTrue("ports" in last && "protocol" !in last)
    }

    /** playit側で消された鍵は捨てて、連携をやり直せる */
    @Test fun revokedKeyIsDroppedAndCanBeLinkedAgain() {
        linked(port = 25565)
        agentSays = """{"message_kind":"event","data":{"ipc_version":3,"event":{"type":"lifecycle","data":{"state":"waiting_for_secret"}}}}"""
        val t = tunnel()
        t.onServerStarted("a", 25565)
        t.await("revoked") { it.problem == Problem.KEY_REVOKED && !it.linked }
        assertNull(store.secret)

        agentSays = RUNNING
        claim = "\"UserAccepted\""
        t.link()
        t.await("online") { it.online && it.problem == null }
    }

    /** 断られたら理由を出し、やり直せる */
    @Test fun rejectionIsShownAndCanBeRetried() {
        claim = "\"UserRejected\""
        val t = tunnel()
        t.link()
        t.await("rejected") { it.problem == Problem.REJECTED && it.claimUrl == null }
        assertNull(store.claimCode)
        claim = "\"UserAccepted\""
        t.link()
        t.await("address") { it.address == ADDRESS }
    }

    /** 承認待ちのままアプリが終了しても、次の起動で続きから受け取る */
    @Test fun pendingApprovalSurvivesAppRestart() {
        store.claimCode = "0011223344"
        store.claimAt = System.currentTimeMillis()
        claim = "\"UserAccepted\""
        tunnel().await("address") { it.address == ADDRESS }
        assertEquals("0011223344", calls.first().second.str("code"))
    }

    /** 接続ソフトが落ちたら起動し直す */
    @Test fun agentIsRestartedAfterCrash() {
        linked(port = 25565)
        agentSays = "x"
        var first = true
        val t = FriendTunnel(
            PlayitApi("http://127.0.0.1:${http.localPort}", "test"), store, scope,
            FriendTunnel.Timing(poll = 20, retry = 60),
        ) { onState ->
            val script = if (first) "exit 3" else "read -r _; echo '$RUNNING'; cat > /dev/null"
            first = false
            PlayitAgent(listOf("/bin/sh", "-c", script), tmp.root, tmp.root, onState)
        }
        t.onServerStarted("a", 25565)
        t.await("online") { it.online && it.problem == null }
        t.onServerStopped("a")
    }

    /** 行の形は、実際の playitd 2.1.1 の出力と同じ */
    @Test fun parsesPlayitdOutput() {
        fun event(type: String, data: String) =
            PlayitAgent.parse("""{"message_kind":"event","data":{"ipc_version":3,"event":{"type":"$type","data":$data}}}""")
        assertNull(PlayitAgent.parse("""{"message_kind":"hello","data":{"protocol":{"ipc_version":3,"capabilities":[]}}}"""))
        assertNull(PlayitAgent.parse("not json"))
        assertNull(event("status", """{"phase":"running"}"""))
        assertEquals(AgentState.Connecting(null), event("lifecycle", """{"state":"starting"}"""))
        assertEquals(
            AgentState.Connecting("Could not reach the playit API."),
            event("lifecycle", """{"state":"error","data":{"code":"internal","message":"Could not reach the playit API.","retryable":true,"details":null}}"""),
        )
        assertEquals(AgentState.OverLimit, event("lifecycle", """{"state":"disabled_over_limit","data":{"code":"agent_disabled_over_limit","message":"x","retryable":true}}"""))
        assertEquals(
            AgentState.KeyRevoked,
            PlayitAgent.parse("""{"message_kind":"response","data":{"ipc_version":3,"request_id":1,"response":{"type":"subscribe","data":{"protocol":{},"snapshot":{"status":{"phase":"waiting_for_secret"},"lifecycle":{"state":"waiting_for_secret"},"stats":{}}}}}}"""),
        )
    }

    private fun linked(port: Int) {
        store.secret = KEY
        store.tunnelId = "t1"
        store.address = ADDRESS
        localPort = port
    }

    private companion object {
        const val KEY = "00112233445566778899aabbccddeeff"
        const val ADDRESS = "example.joinmc.link"
        const val RUNNING = """{"message_kind":"event","data":{"ipc_version":3,"event":{"type":"lifecycle","data":{"state":"running","data":{"tunnels":[]}}}}}"""
        fun ok(data: String) = """{"status":"success","data":$data}"""
    }
}

package dev.tinymcserver.app.core.tunnel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.SecureRandom

/** 連携の情報。アプリを終了しても残す */
interface TunnelStore {
    var secret: String?
    var tunnelId: String?
    var address: String?
    /** 承認待ちのコードと、発行した時刻 */
    var claimCode: String?
    var claimAt: Long
    var enabled: Boolean
}

enum class Problem {
    NETWORK, REJECTED, EXPIRED, VERIFY_EMAIL, LIMIT, DISABLED, KEY_REVOKED, AGENT_FAILED, OTHER
}

data class TunnelState(
    val linked: Boolean = false,
    /** 承認待ちの間だけ入る、ブラウザで開くページ */
    val claimUrl: String? = null,
    val address: String? = null,
    val online: Boolean = false,
    val enabled: Boolean = true,
    /** いまアドレスがつながっているサーバー */
    val serving: String? = null,
    val problem: Problem? = null,
    val detail: String = "",
)

/**
 * 友達を呼ぶためのトンネル。playit.gg と連携した後は、サーバーの起動と停止に合わせて自動でつなぐ。
 * アドレスは1つだけ持ち、つなぎ先を動いているサーバーへ向ける。複数動いていれば、先に起動した方を使う。
 */
class FriendTunnel(
    private val api: PlayitApi,
    private val store: TunnelStore,
    private val scope: CoroutineScope,
    private val timing: Timing = Timing(),
    private val newAgent: (onState: (AgentState) -> Unit) -> PlayitAgent,
) {
    class Timing(
        val poll: Long = 2_000,
        val retry: Long = 10_000,
        val claimLife: Long = 15 * 60_000,
        val createWait: Long = 60_000,
    )

    private class Running(val agent: PlayitAgent) {
        @Volatile var state: AgentState = AgentState.Connecting(null)
        @Volatile var ended = false
        val startedAt = System.currentTimeMillis()
    }

    private val _state = MutableStateFlow(
        TunnelState(linked = store.secret != null, address = store.address, enabled = store.enabled)
    )
    val state: StateFlow<TunnelState> = _state.asStateFlow()

    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private val servers = LinkedHashMap<String, Int>()
    private var claimJob: Job? = null

    // ここから下は worker だけが触る
    private var running: Running? = null
    private var configuredPort: Int? = null
    private var createdAt = 0L
    private var failures = 0

    init {
        scope.launch {
            while (true) {
                val wait = try {
                    reconcile()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem(Problem.OTHER, e.message ?: e.javaClass.simpleName)
                    timing.retry
                }
                if (wait == null) kicks.receive() else withTimeoutOrNull(wait) { kicks.receive() }
            }
        }
        val code = store.claimCode
        if (code != null && store.secret == null) waitForApproval(code)
    }

    fun onServerStarted(id: String, port: Int) {
        synchronized(servers) { servers[id] = port }
        kicks.trySend(Unit)
    }

    fun onServerStopped(id: String) {
        synchronized(servers) { servers.remove(id) }
        kicks.trySend(Unit)
    }

    /** 連携を始め、ブラウザで開くページを返す。承認待ちのものがあれば、同じページを使う */
    fun link(): String {
        _state.value.claimUrl?.let { return it }
        val code = ByteArray(5).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        store.claimAt = System.currentTimeMillis()
        store.claimCode = code
        return waitForApproval(code)
    }

    fun cancelLink() {
        claimJob?.cancel()
        store.claimCode = null
        _state.update { it.copy(claimUrl = null, problem = null) }
    }

    fun unlink() {
        forget()
        _state.update { it.copy(problem = null) }
        kicks.trySend(Unit)
    }

    fun setEnabled(on: Boolean) {
        store.enabled = on
        _state.update { it.copy(enabled = on, problem = null) }
        kicks.trySend(Unit)
    }

    private fun waitForApproval(code: String): String {
        val url = "https://playit.gg/claim/$code"
        _state.update { it.copy(claimUrl = url, problem = null) }
        claimJob?.cancel()
        claimJob = scope.launch {
            val failed: Problem = try {
                claim(code)
            } catch (e: PlayitRefused) {
                if (e.code == "CodeExpired") Problem.EXPIRED
                else if (e.code == "UserRejected") Problem.REJECTED
                else { _state.update { it.copy(detail = e.code) }; Problem.OTHER }
            } ?: return@launch
            store.claimCode = null
            _state.update { it.copy(claimUrl = null, problem = failed) }
        }
        return url
    }

    /** 承認されて鍵を受け取れたら null */
    private suspend fun claim(code: String): Problem? {
        while (System.currentTimeMillis() - store.claimAt < timing.claimLife) {
            try {
                when (api.claimSetup(code)) {
                    PlayitApi.Claim.REJECTED -> return Problem.REJECTED
                    PlayitApi.Claim.ACCEPTED -> {
                        val secret = api.claimExchange(code)
                        // 別の端末から復元された古い情報を引き継がない
                        store.tunnelId = null
                        store.address = null
                        store.secret = secret
                        store.claimCode = null
                        _state.update { it.copy(linked = true, address = null, claimUrl = null, problem = null) }
                        kicks.trySend(Unit)
                        return null
                    }
                    else -> _state.update { if (it.problem == Problem.NETWORK) it.copy(problem = null) else it }
                }
            } catch (e: PlayitRefused) {
                // 承認の直後は、鍵の用意が少し遅れることがある
                if (e.code != "NotAccepted" && e.code != "NotSetup") throw e
            } catch (e: IOException) {
                problem(Problem.NETWORK)
            }
            delay(timing.poll)
        }
        return Problem.EXPIRED
    }

    /** 望む状態に一歩近づける。次に見直すまでの時間を返す（null なら変化があるまで待つ） */
    private suspend fun reconcile(): Long? {
        val secret = store.secret
        val first = synchronized(servers) { servers.entries.firstOrNull()?.toPair() }
        // アドレスをまだ持っていなければ、サーバーが止まっていても一度つないで受け取る
        val needed = secret != null && store.enabled && (first != null || store.address == null)
        if (!needed) {
            stopAgent()
            return null
        }

        val r = running
        if (r == null || r.ended) {
            if (r != null) {
                running = null
                configuredPort = null
                failures = if (System.currentTimeMillis() - r.startedAt > 60_000) 1 else failures + 1
                _state.update { it.copy(online = false, serving = null) }
                problem(Problem.AGENT_FAILED)
                return (timing.poll shl failures.coerceAtMost(5))
            }
            startAgent()
            return null
        }

        when (val s = r.state) {
            is AgentState.Connecting -> {
                _state.update { it.copy(online = false, serving = null) }
                if (s.error != null) problem(Problem.NETWORK, s.error)
                return null
            }
            AgentState.OverLimit -> {
                _state.update { it.copy(online = false, serving = null) }
                problem(Problem.LIMIT)
                return null
            }
            AgentState.KeyRevoked -> {
                forget()
                stopAgent()
                problem(Problem.KEY_REVOKED)
                return null
            }
            AgentState.Online -> Unit
        }

        val port = first?.second ?: DEFAULT_PORT
        if (configuredPort != port) {
            try {
                pointTunnelTo(secret!!, port)?.let { return it }
            } catch (e: IOException) {
                problem(Problem.NETWORK)
                return timing.retry
            } catch (e: PlayitRefused) {
                if (e.isKeyRevoked) {
                    r.state = AgentState.KeyRevoked
                    return 0
                }
                problem(
                    when (e.code) {
                        "RequiresVerifiedAccount", "EmailMustBeVerified", "GuestAccountNotAllowed" -> Problem.VERIFY_EMAIL
                        "RequiresPlayitPremium" -> Problem.LIMIT
                        else -> Problem.OTHER
                    },
                    e.code,
                )
                return timing.retry
            }
            configuredPort = port
        }
        if (first == null) {
            // アドレスを受け取る用は済んだ
            _state.update { it.copy(problem = null, detail = "") }
            stopAgent()
            return null
        }
        _state.update { it.copy(online = true, serving = first.first, problem = null, detail = "") }
        return null
    }

    /** トンネルを（無ければ作って）[port] へ向ける。終わったら null、まだなら次に見るまでの時間 */
    private fun pointTunnelTo(secret: String, port: Int): Long? {
        val data = api.runData(secret)
        val mine = data.tunnels.filter { it.type == PlayitApi.MINECRAFT }
        val t = mine.firstOrNull { it.id == store.tunnelId } ?: mine.firstOrNull()
        if (t == null) {
            val waiting = data.pending.any { it.type == PlayitApi.MINECRAFT } ||
                System.currentTimeMillis() - createdAt < timing.createWait
            if (!waiting) {
                api.createTunnel(secret, data.agentId, port)
                createdAt = System.currentTimeMillis()
            }
            return timing.poll
        }
        if (t.disabledReason != null) {
            problem(Problem.DISABLED, t.disabledReason)
            return timing.retry
        }
        if (t.address.isBlank()) return timing.poll
        if (t.localPort != port) api.setLocalPort(secret, t.id, port)
        store.tunnelId = t.id
        store.address = t.address
        _state.update { it.copy(address = t.address) }
        return null
    }

    private fun startAgent() {
        lateinit var r: Running
        val agent = newAgent { s ->
            if (r.state != s) {
                r.state = s
                kicks.trySend(Unit)
            }
        }
        r = Running(agent)
        running = r
        configuredPort = null
        scope.launch {
            runCatching { agent.run() }.onFailure { e -> _state.update { it.copy(detail = e.message.orEmpty()) } }
            r.ended = true
            kicks.trySend(Unit)
        }
    }

    private fun stopAgent() {
        running?.agent?.stop()
        running = null
        configuredPort = null
        failures = 0
        _state.update { it.copy(online = false, serving = null) }
    }

    private fun forget() {
        store.secret = null
        store.tunnelId = null
        store.address = null
        _state.update { it.copy(linked = false, address = null) }
    }

    private fun problem(p: Problem, detail: String = "") {
        _state.update { it.copy(problem = p, detail = detail) }
    }

    private companion object {
        const val DEFAULT_PORT = 25565
    }
}

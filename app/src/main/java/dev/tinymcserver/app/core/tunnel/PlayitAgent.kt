package dev.tinymcserver.app.core.tunnel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 接続ソフトの状態 */
sealed interface AgentState {
    /** 接続中。[error] があれば、失敗して再試行を待っている */
    data class Connecting(val error: String?) : AgentState
    data object Online : AgentState
    data object KeyRevoked : AgentState
    data object OverLimit : AgentState
}

/**
 * 同梱の playitd（tools/playit）を子プロセスとして動かす。やり取りは標準入出力で行う。
 * アプリが強制終了されると標準入力が閉じ、playitd も自分で終わるので、残骸は残らない。
 */
class PlayitAgent(
    private val command: List<String>,
    private val dir: File,
    private val tmp: File,
    private val onState: (AgentState) -> Unit,
) {
    @Volatile private var process: Process? = null

    /** 終了するまで戻らない。戻り値は終了コード */
    fun run(): Int {
        val pb = ProcessBuilder(command).directory(dir)
        pb.environment()["HOME"] = dir.path
        pb.environment()["TMPDIR"] = tmp.path
        pb.environment()["PLAYIT_LOG"] = "error"
        val p = pb.start()
        process = p
        // 読まないと、いずれパイプが詰まって止まる
        thread(isDaemon = true, name = "playitd-stderr") {
            runCatching { p.errorStream.use { s -> val b = ByteArray(4096); while (s.read(b) >= 0) Unit } }
        }
        try {
            p.outputStream.write(SUBSCRIBE.toByteArray())
            p.outputStream.flush()
            p.inputStream.bufferedReader().forEachLine { line -> parse(line)?.let(onState) }
        } catch (_: java.io.IOException) {
            // 停止時はパイプが先に閉じる
        }
        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
        return p.waitFor()
    }

    fun stop() {
        val p = process ?: return
        runCatching { p.outputStream.close() }
        thread(isDaemon = true, name = "playitd-stop") {
            if (!p.waitFor(6, TimeUnit.SECONDS)) p.destroyForcibly()
        }
    }

    companion object {
        private const val SUBSCRIBE = "{\"ipc_version\":3,\"request_id\":1,\"request\":{\"type\":\"subscribe\"}}\n"

        fun command(bin: File, secret: File, certs: File) = listOf(
            bin.path, "--ipc", "stdio", "--secret-path", secret.path, "--cert-dir", certs.path,
        )

        /** playitd の出力1行から状態を読む。状態と関係ない行は null */
        fun parse(line: String): AgentState? {
            val data = runCatching { Json.parseToJsonElement(line).jsonObject["data"] as? JsonObject }.getOrNull()
            val event = data?.get("event") as? JsonObject
            val lifecycle = if (event != null) {
                if (event.str("type") != "lifecycle") return null
                event["data"] as? JsonObject
            } else {
                val answer = (data?.get("response") as? JsonObject)?.get("data") as? JsonObject
                (answer?.get("snapshot") as? JsonObject)?.get("lifecycle") as? JsonObject
            } ?: return null
            return when (lifecycle.str("state")) {
                "running" -> AgentState.Online
                "starting" -> AgentState.Connecting(null)
                "error" -> AgentState.Connecting((lifecycle["data"] as? JsonObject)?.str("message"))
                "waiting_for_secret", "has_invalid_secret" -> AgentState.KeyRevoked
                "disabled_over_limit" -> AgentState.OverLimit
                else -> null
            }
        }
    }
}

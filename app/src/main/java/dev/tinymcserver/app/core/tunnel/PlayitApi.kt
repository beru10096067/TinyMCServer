package dev.tinymcserver.app.core.tunnel

import dev.tinymcserver.app.core.net.Http
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** playit.gg が要求を断った。[code] は API のエラー名（RequiresVerifiedAccount など） */
class PlayitRefused(val code: String) : Exception(code) {
    /** 要求の形が今のサーバーと合わない */
    val isValidation: Boolean get() = code.startsWith(VALIDATION)

    /** この端末の鍵がもう使えない（playit.gg 側で消されたなど） */
    val isKeyRevoked: Boolean get() = code == "InvalidAgentKey" || code == "NoLongerValid"

    companion object { const val VALIDATION = "validation" }
}

/**
 * playit.gg の API のうち、公式の接続ソフト（playit-agent の packages/api_client）と同じものだけを使う。
 * どれも JSON の POST で、`{"status": "success"|"fail"|"error", "data": …}` が返る。
 */
class PlayitApi(private val base: String = "https://api.playit.gg", private val version: String) {

    data class Tunnel(
        val id: String,
        val address: String,
        val type: String?,
        val localPort: Int?,
        val disabledReason: String?,
    )

    data class RunData(val agentId: String, val tunnels: List<Tunnel>, val pending: List<Pending>)
    data class Pending(val id: String, val type: String?)

    enum class Claim { WAITING_VISIT, WAITING_APPROVAL, ACCEPTED, REJECTED }

    /** 承認コードを登録し、いまの状態を返す。承認されるまで繰り返し呼ぶ */
    fun claimSetup(code: String): Claim {
        val body = buildJsonObject {
            put("code", code)
            // 自分のトンネルを自分で作れるのは self-managed だけ
            put("agent_type", "self-managed")
            put("version", version)
        }
        return when (val s = (call("/claim/setup", body) as? JsonPrimitive)?.contentOrNull) {
            "WaitingForUserVisit" -> Claim.WAITING_VISIT
            "WaitingForUser" -> Claim.WAITING_APPROVAL
            "UserAccepted" -> Claim.ACCEPTED
            "UserRejected" -> Claim.REJECTED
            else -> throw IOException("unexpected claim state: $s")
        }
    }

    /** 承認されたコードを、この端末専用の鍵に交換する */
    fun claimExchange(code: String): String =
        call("/claim/exchange", buildJsonObject { put("code", code) }).jsonObject.str("secret_key")
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]+")) }
            ?: throw IOException("no secret key in the answer")

    fun runData(secret: String): RunData {
        val d = call("/v1/agents/rundata", JsonObject(emptyMap()), secret).jsonObject
        return RunData(
            agentId = d.str("agent_id").orEmpty(),
            tunnels = d.objects("tunnels").map { t ->
                Tunnel(
                    id = t.str("id").orEmpty(),
                    address = t.str("display_address").orEmpty(),
                    type = t.str("tunnel_type"),
                    localPort = (t["agent_config"] as? JsonObject)?.objects("fields")
                        ?.firstOrNull { it.str("name") == "local_port" }?.str("value")?.toIntOrNull(),
                    disabledReason = t.str("disabled_reason"),
                )
            },
            pending = d.objects("pending").map { Pending(it.str("id").orEmpty(), it.str("tunnel_type")) },
        )
    }

    /** Minecraft Java 用のトンネルを作る。無料アカウントで使える global と自動ポートだけを頼む */
    fun createTunnel(secret: String, agentId: String, port: Int) {
        try {
            call("/v1/tunnels/create", createBody(agentId, port) {
                putJsonObject("protocol") { put("type", "tunnel-type"); put("details", MINECRAFT) }
                putJsonObject("endpoint") {
                    put("type", "region")
                    putJsonObject("details") { put("region", "global"); put("port", JsonNull) }
                }
            }, secret)
        } catch (e: PlayitRefused) {
            if (!e.isValidation) throw e
            // playit の公式ソース2つ（minecraft-plugin と agent）で項目名が違う。受け付けられなければもう一方を使う
            call("/v1/tunnels/create", createBody(agentId, port) {
                putJsonObject("ports") { put("type", "tunnel-type"); put("details", MINECRAFT) }
                put("alloc", JsonNull)
            }, secret)
        }
    }

    private fun createBody(agentId: String, port: Int, shape: JsonObjectBuilder.() -> Unit) =
        buildJsonObject {
            put("name", "TinyMC")
            put("enabled", true)
            put("firewall_id", JsonNull)
            putJsonObject("origin") {
                put("type", "agent")
                putJsonObject("data") {
                    put("agent_id", agentId)
                    put("config", localConfig(port))
                }
            }
            shape()
        }

    /** 同じアドレスのまま、つなぎ先のポートだけを変える */
    fun setLocalPort(secret: String, tunnelId: String, port: Int) {
        call("/v1/tunnels/config", buildJsonObject {
            put("tunnel_id", tunnelId)
            put("new_agent_id", JsonNull)
            put("new_config", localConfig(port))
        }, secret)
    }

    private fun localConfig(port: Int) = buildJsonObject {
        putJsonArray("fields") {
            addJsonObject { put("name", "local_ip"); put("value", "127.0.0.1") }
            addJsonObject { put("name", "local_port"); put("value", port.toString()) }
        }
    }

    private fun call(path: String, body: JsonObject, secret: String? = null): JsonElement {
        val req = Request.Builder().url(base + path)
            .header("User-Agent", version)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        if (secret != null) req.header("Authorization", "Agent-Key $secret")
        client.newCall(req.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val answer = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: throw IOException("HTTP ${r.code}")
            val data = answer["data"] ?: JsonNull
            when (answer.str("status")) {
                "success" -> return data
                "fail", "error" -> throw PlayitRefused(reason(data))
                else -> throw IOException("HTTP ${r.code}")
            }
        }
    }

    companion object {
        const val MINECRAFT = "minecraft-java"

        private val client = Http.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()

        /** `"名前"`、`{"type": "auth", "message": "名前"}`、`{"error": "名前"}` のどれでも名前を取り出す */
        private fun reason(data: JsonElement): String {
            if (data !is JsonObject) return (data as? JsonPrimitive)?.contentOrNull ?: data.toString()
            val type = data.str("type")
            if (type == "validation") return "${PlayitRefused.VALIDATION}: ${data["message"]}"
            return data.str("message") ?: data.str("error") ?: type ?: data.toString()
        }
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.objects(key: String): List<JsonObject> =
    (this[key] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

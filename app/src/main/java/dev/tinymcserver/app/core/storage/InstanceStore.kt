package dev.tinymcserver.app.core.storage

import android.content.Context
import dev.tinymcserver.app.core.model.ServerInstance
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.util.writeTextAtomic
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import dev.tinymcserver.app.core.i18n.t

/** 实例清单持久化（instances.json） */
object InstanceStore {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private fun file(ctx: Context) = File(ctx.filesDir, "instances.json")

    @Synchronized
    fun load(ctx: Context): MutableList<ServerInstance> {
        val f = file(ctx)
        if (!f.exists()) return mutableListOf()
        return try {
            json.decodeFromString<List<ServerInstance>>(f.readText()).toMutableList()
        } catch (e: Exception) {
            // 清单损坏时先留一份原件再返回空列表，否则下一次保存会把所有实例记录覆盖掉
            runCatching {
                f.copyTo(File(f.parentFile, "instances.json.corrupt-${System.currentTimeMillis()}"))
            }
            mutableListOf()
        }
    }

    @Synchronized
    fun save(ctx: Context, list: List<ServerInstance>) {
        file(ctx).writeTextAtomic(json.encodeToString(list))
    }

    @Synchronized
    fun add(ctx: Context, inst: ServerInstance): MutableList<ServerInstance> {
        val l = load(ctx).apply { add(inst) }
        save(ctx, l); return l
    }

    @Synchronized
    fun update(ctx: Context, inst: ServerInstance): MutableList<ServerInstance> {
        val l = load(ctx)
        val i = l.indexOfFirst { it.id == inst.id }
        if (i >= 0) l[i] = inst
        save(ctx, l); return l
    }

    @Synchronized
    fun remove(ctx: Context, id: String): MutableList<ServerInstance> {
        val l = load(ctx).filterNot { it.id == id }.toMutableList()
        save(ctx, l); return l
    }

    fun newId(): String = "srv_" + System.currentTimeMillis().toString(36) +
        "_" + (1000..9999).random()

    fun defaultConfig(): InstanceConfig = InstanceConfig(
        name = t("新服务器"),
        typeKey = ServerType.PAPER.key,
        jreMajor = 21,
    )
}

package dev.tinymcserver.app.core.backup

import android.content.Context
import dev.tinymcserver.app.core.datapack.Datapacks
import dev.tinymcserver.app.core.i18n.t
import dev.tinymcserver.app.core.model.InstanceState
import dev.tinymcserver.app.core.model.ServerInstance
import dev.tinymcserver.app.core.server.ServerManager
import dev.tinymcserver.app.core.storage.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 实例备份 / 恢复（zip） */
object BackupManager {

    /**
     * 备份实例（排除 backups 自身），仅世界 或 全量。
     * 运行中：先暂停自动保存并把世界完整写盘再打包，结束后恢复自动保存；
     * 已停止：打包期间禁止启动。
     */
    suspend fun backup(
        ctx: Context,
        inst: ServerInstance,
        worldOnly: Boolean,
        onFile: (String) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val dir = Paths.instanceDir(ctx, inst.id)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(Paths.backupsDir(ctx, inst.id), "${if (worldOnly) "world" else "full"}_$stamp.zip")
        val controller = ServerManager.controller(ctx, inst)

        val pack: suspend () -> File = {
            val roots = if (worldOnly) {
                BackupArchive.worldRoots(dir, Datapacks.levelName(ctx, inst.id))
            } else {
                BackupArchive.fullRoots(dir)
            }
            explained { BackupArchive.pack(dir, roots, out, onFile) }
        }
        val part = File(out.parentFile, "${out.name}.part")
        try {
            if (controller.state.value.state == InstanceState.RUNNING) {
                controller.withSavingPaused(pack)
            } else {
                controller.withMaintenance(pack)
            }
            BackupArchive.publish(part, out)
        } finally {
            part.delete()
        }
    }

    fun list(ctx: Context, id: String): List<File> =
        Paths.backupsDir(ctx, id).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    /** 恢复备份；服务端必须已停止，恢复期间禁止启动 */
    suspend fun restore(
        ctx: Context,
        inst: ServerInstance,
        zip: File,
        onFile: (String) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        ServerManager.controller(ctx, inst).withMaintenance {
            explained { BackupArchive.unpack(zip, Paths.instanceDir(ctx, inst.id), onFile) }
        }
    }

    fun delete(zip: File): Boolean = zip.delete()

    private inline fun <T> explained(block: () -> T): T = try {
        block()
    } catch (e: BackupArchive.ArchiveException) {
        throw RuntimeException(
            when (e.reason) {
                BackupArchive.Reason.NO_WORLD -> t("没有找到世界目录，未生成备份")
                BackupArchive.Reason.BAD_ZIP -> t("备份包已损坏，现有文件未改动")
                BackupArchive.Reason.NO_SPACE -> t("存储空间不足，现有文件未改动")
            }
        )
    }
}

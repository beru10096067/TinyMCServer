package dev.tinymcserver.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tinymcserver.app.core.backup.BackupManager
import dev.tinymcserver.app.core.datapack.DatapackSearch
import dev.tinymcserver.app.core.datapack.Datapacks
import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.model.ServerInstance
import dev.tinymcserver.app.core.net.Http
import dev.tinymcserver.app.core.plugin.PluginSearch
import dev.tinymcserver.app.core.util.HashUtil
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.runtime.JreManager
import dev.tinymcserver.app.core.server.BundledMods
import dev.tinymcserver.app.core.server.ServerInstaller
import dev.tinymcserver.app.core.server.ServerManager
import dev.tinymcserver.app.core.server.ServerProvider
import dev.tinymcserver.app.core.service.DownloadNotifier
import dev.tinymcserver.app.core.storage.EulaManager
import dev.tinymcserver.app.core.storage.InstanceStore
import dev.tinymcserver.app.core.storage.Paths
import dev.tinymcserver.app.core.storage.ServerProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import java.io.File
import dev.tinymcserver.app.core.i18n.t

class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx get() = getApplication<Application>()

    private val _instances = MutableStateFlow<List<ServerInstance>>(emptyList())
    val instances: StateFlow<List<ServerInstance>> = _instances.asStateFlow()

    private val _message = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val message = _message.asSharedFlow()

    private val _progress = MutableStateFlow<Pair<Float, String>?>(null)
    val progress: StateFlow<Pair<Float, String>?> = _progress.asStateFlow()

    private val versionCache = HashMap<String, List<String>>()

    init { refresh() }

    fun refresh() {
        _instances.value = InstanceStore.load(ctx)
    }

    fun toast(msg: String) { _message.tryEmit(msg) }

    /** 从列表移除，等服务端进程真正退出后再在后台删除文件 */
    fun deleteInstance(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                InstanceStore.remove(ctx, id)
                _instances.value = InstanceStore.load(ctx)
                ServerManager.controllerOrNull(id)?.let {
                    it.forceKill()
                    it.awaitExit(20_000)
                }
                ServerManager.forget(id)
                Paths.instanceDir(ctx, id).deleteRecursively()
            }
            toast(t("已删除实例"))
        }
    }

    fun saveInstance(inst: ServerInstance) {
        InstanceStore.update(ctx, inst)
        // 控制台页面持有的控制器也要换成新配置，否则改完参数直接启动仍用旧值
        ServerManager.controllerOrNull(inst.id)?.instance = inst
        refresh()
    }

    /** 读取实例配置，其中网络与规则类设置以 server.properties 的当前内容为准 */
    fun currentConfig(inst: ServerInstance): InstanceConfig =
        ServerProperties.mergeInto(inst.config, propertiesFile(inst.id))

    /** 编辑向导保存：同时写入实例清单与 server.properties */
    fun saveEdited(inst: ServerInstance) {
        ServerProperties.applyConfig(propertiesFile(inst.id), inst.config)
        saveInstance(inst)
    }

    /** 「配置」页保存 server.properties 之后调用 */
    fun syncFromProperties(id: String) {
        val inst = _instances.value.firstOrNull { it.id == id } ?: return
        val merged = currentConfig(inst)
        if (merged != inst.config) saveInstance(inst.copy(config = merged))
    }

    private fun propertiesFile(id: String) = File(Paths.instanceDir(ctx, id), "server.properties")

    // ---------------- 备份与恢复 ----------------

    /** 正在进行的备份 / 恢复：实例 id 与当前文件名；空闲时为 null。离开页面后任务继续。 */
    private val _backupJob = MutableStateFlow<Pair<String, String>?>(null)
    val backupJob: StateFlow<Pair<String, String>?> = _backupJob.asStateFlow()

    fun backup(inst: ServerInstance, worldOnly: Boolean) =
        runBackupJob(inst, "备份失败：%s") { onFile ->
            BackupManager.backup(ctx, inst, worldOnly, onFile)
            if (worldOnly) t("世界备份完成") else t("全量备份完成")
        }

    fun restore(inst: ServerInstance, zip: File) =
        runBackupJob(inst, "恢复失败：%s") { onFile ->
            BackupManager.restore(ctx, inst, zip, onFile)
            syncFromProperties(inst.id)
            t("已从备份恢复")
        }

    private fun runBackupJob(
        inst: ServerInstance,
        failure: String,
        block: suspend ((String) -> Unit) -> String,
    ) {
        if (!_backupJob.compareAndSet(null, inst.id to "")) return
        viewModelScope.launch {
            val message = try {
                block { name -> _backupJob.value = inst.id to name }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                t(failure, e.message)
            } finally {
                _backupJob.value = null
            }
            toast(message)
        }
    }

    /** 创建实例目录 + 写配置 + 写 EULA（用户已同意时） */
    fun createInstance(inst: ServerInstance, acceptEula: Boolean): ServerInstance {
        val dir = Paths.instanceDir(ctx, inst.id)
        dir.mkdirs()
        File(dir, inst.config.type.contentDirName).mkdirs()
        File(dir, "backups").mkdirs()
        File(dir, "tmp").mkdirs()
        ServerProperties.applyConfig(File(dir, "server.properties"), inst.config)
        if (acceptEula) EulaManager.accept(dir)
        InstanceStore.add(ctx, inst)
        refresh()
        return inst
    }

    /**
     * 拉取版本列表。
     *
     * 注意：**只缓存非空结果** —— 旧实现会把一次失败 / 空响应缓存下来，
     * 导致「列表空白」在本次进程内一直无法恢复。
     *
     * @param force 忽略缓存重新请求（界面上的「重试」用它）
     */
    suspend fun loadVersions(
        type: ServerType,
        force: Boolean = false,
        includeTesting: Boolean = false,
    ): List<String> {
        val key = if (includeTesting) "${type.key}#testing" else type.key
        if (!force) versionCache[key]?.takeIf { it.isNotEmpty() }?.let { return it }
        val list = withContext(Dispatchers.IO) {
            ServerProvider.listVersions(type, includeTesting)
        }
        if (list.isNotEmpty()) versionCache[key] = list
        return list
    }

    fun clearVersionCache() { versionCache.clear() }

    fun installJar(inst: ServerInstance, onDone: (Boolean) -> Unit = {}) {
        val title = t("下载 %s %s", inst.config.type.display, inst.config.mcVersion)
        viewModelScope.launch {
            val taskId = DownloadNotifier.start(ctx, title)
            try {
                ServerInstaller.install(ctx, inst, isCancelled = { DownloadNotifier.isCancelled(taskId) }) { p, s ->
                    _progress.value = (p to s)
                    DownloadNotifier.progress(ctx, taskId, title, p, s)
                }
                _progress.value = null
                DownloadNotifier.finish(ctx, taskId)
                toast(t("服务端 jar 下载完成"))
                onDone(true)
            } catch (e: CancellationException) {
                _progress.value = null
                DownloadNotifier.finish(ctx, taskId)
                toast(t("已取消下载"))
                onDone(false)
            } catch (e: Exception) {
                _progress.value = null
                DownloadNotifier.finish(ctx, taskId)
                toast(t("下载失败：%s", e.message))
                onDone(false)
            }
        }
    }

    fun installJre(major: Int, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                JreManager.install(ctx, major) { part, idx, total ->
                    _progress.value = ((idx.toFloat() / total) to t("解压 %s", part))
                }
                _progress.value = null
                toast(t("JRE %s 安装完成", major))
                onDone(true)
            } catch (e: Exception) {
                _progress.value = null
                toast(t("JRE 安装失败：%s", e.message))
                onDone(false)
            }
        }
    }

    /** 一键准备：先解压匹配的 JRE，再从官方源下载服务端 jar */
    fun prepareInstance(inst: ServerInstance, onDone: (Boolean) -> Unit = {}) {
        val title = t("准备 %s", inst.config.name)
        viewModelScope.launch {
            val taskId = DownloadNotifier.start(ctx, title)
            try {
                if (!JreManager.isInstalled(ctx, inst.config.jreMajor)) {
                    _progress.value = (0f to t("解压 JRE %s…", inst.config.jreMajor))
                    DownloadNotifier.progress(ctx, taskId, title, 0f, t("解压 JRE %s…", inst.config.jreMajor))
                    JreManager.install(ctx, inst.config.jreMajor) { part, idx, total ->
                        _progress.value = ((idx.toFloat() / total) to t("解压 %s", part))
                        DownloadNotifier.progress(ctx, taskId, title, idx.toFloat() / total, t("解压 %s", part))
                    }
                }
                _progress.value = (0.02f to t("解析下载地址…"))
                ServerInstaller.install(ctx, inst, isCancelled = { DownloadNotifier.isCancelled(taskId) }) { p, s ->
                    _progress.value = (p to s)
                    DownloadNotifier.progress(ctx, taskId, title, p, s)
                }
                _progress.value = null
                DownloadNotifier.finish(ctx, taskId)
                toast(t("准备完成，可以启动了"))
                onDone(true)
            } catch (e: CancellationException) {
                _progress.value = null
                DownloadNotifier.finish(ctx, taskId)
                toast(t("已取消"))
                onDone(false)
            } catch (e: Exception) {
                _progress.value = null
                DownloadNotifier.finish(ctx, taskId)
                toast(t("准备失败：%s", e.message))
                onDone(false)
            }
        }
    }

    /** 编辑已有服务器时补装新勾选的轻量化模组 */
    fun installBundledMods(inst: ServerInstance) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    BundledMods.install(Paths.instanceDir(ctx, inst.id), inst.config, { false }) { p, s ->
                        _progress.value = (p to s)
                    }
                }
            } catch (e: Exception) {
                toast(t("插件下载失败：%s", e.message))
            } finally {
                _progress.value = null
            }
        }
    }

    /** 取消当前下载（界面上的取消按钮 / 通知里的取消都走这里） */
    fun cancelDownload() {
        DownloadNotifier.requestCancelLatest()
    }

    /**
     * 下载 Modrinth 插件 / 模组到实例的 plugins/ 或 mods/ 目录。
     * 带通知进度、取消与**完整性校验**（按上游声明的字节数），
     * 校验通过后才替换同名旧文件，避免服务端报 "Failed to open plugin jar"。
     */
    fun downloadPlugin(
        inst: ServerInstance,
        projectId: String,
        loader: String,
        title: String,
        onDone: (Boolean) -> Unit = {},
    ) {
        val jobTitle = t("下载插件 %s", title)
        viewModelScope.launch {
            val taskId = DownloadNotifier.start(ctx, jobTitle)
            try {
                val d = withContext(Dispatchers.IO) {
                    PluginSearch.pickDownload(projectId, inst.config.mcVersion, loader)
                } ?: throw RuntimeException(t("Modrinth 上没有与该 MC 版本兼容的文件"))
                if (d.size > 0 && d.size < 4096) {
                    throw RuntimeException(t("上游文件异常（仅 %s 字节）", d.size))
                }
                val dir = File(Paths.instanceDir(ctx, inst.id), inst.config.type.contentDirName)
                dir.mkdirs()
                val out = File(dir, d.filename)
                withContext(Dispatchers.IO) {
                    Http.download(
                        url = d.url,
                        dest = out,
                        isCancelled = { DownloadNotifier.isCancelled(taskId) },
                        expectedSize = d.size,
                        verify = { verifyDigest(it, d, "插件校验失败（%s 不匹配），已删除") },
                    ) { read, total ->
                        val p = if (total > 0) read.toFloat() / total else 0f
                        val totalTxt = if (total > 0) "${total / 1024}KB" else "?"
                        DownloadNotifier.progress(
                            ctx, taskId, jobTitle, p,
                            t("下载中 %sKB / %s", read / 1024, totalTxt),
                        )
                    }
                }

                DownloadNotifier.finish(ctx, taskId)
                toast(t("已下载 %s（重启服务端后生效）", d.filename))
                onDone(true)
            } catch (e: CancellationException) {
                DownloadNotifier.finish(ctx, taskId)
                toast(t("已取消下载"))
                onDone(false)
            } catch (e: Exception) {
                DownloadNotifier.finish(ctx, taskId)
                toast(t("插件下载失败：%s", e.message))
                onDone(false)
            }
        }
    }

    /** 与 Modrinth 公布的摘要比对（优先 sha512，其次 sha1） */
    private fun verifyDigest(file: File, d: PluginSearch.Download, failure: String) {
        val (algorithm, digest) = when {
            d.sha512.isNotBlank() -> HashUtil.SHA512 to d.sha512
            d.sha1.isNotBlank() -> HashUtil.SHA1 to d.sha1
            else -> return
        }
        if (HashUtil.verify(file, digest, algorithm) == false) {
            throw RuntimeException(t(failure, algorithm))
        }
    }

    /** 从 Modrinth 下载数据包，落到 `<实例目录>/<level-name>/datapacks/` */
    fun downloadDatapack(
        inst: ServerInstance,
        projectId: String,
        title: String,
        onDone: (Boolean) -> Unit = {},
    ) {
        val jobTitle = t("下载数据包 %s", title)
        viewModelScope.launch {
            val taskId = DownloadNotifier.start(ctx, jobTitle)
            try {
                val d = withContext(Dispatchers.IO) {
                    DatapackSearch.pickDownload(projectId, inst.config.mcVersion)
                } ?: throw RuntimeException(t("Modrinth 上没有与该 MC 版本兼容的文件"))
                if (d.size > 0 && d.size < 512) {
                    throw RuntimeException(t("上游文件异常（仅 %s 字节）", d.size))
                }
                val dir = Datapacks.dir(ctx, inst.id)
                dir.mkdirs()
                val out = File(dir, d.filename)
                withContext(Dispatchers.IO) {
                    Http.download(
                        url = d.url,
                        dest = out,
                        isCancelled = { DownloadNotifier.isCancelled(taskId) },
                        expectedSize = d.size,
                        verify = { verifyDigest(it, d, "数据包校验失败（%s 不匹配），已删除") },
                    ) { read, total ->
                        val p = if (total > 0) read.toFloat() / total else 0f
                        val totalTxt = if (total > 0) "${total / 1024}KB" else "?"
                        DownloadNotifier.progress(
                            ctx, taskId, jobTitle, p,
                            t("下载中 %sKB / %s", read / 1024, totalTxt),
                        )
                    }
                }

                DownloadNotifier.finish(ctx, taskId)
                toast(t("已下载 %s（重启服务端后生效）", d.filename))
                onDone(true)
            } catch (e: CancellationException) {
                DownloadNotifier.finish(ctx, taskId)
                toast(t("已取消下载"))
                onDone(false)
            } catch (e: Exception) {
                DownloadNotifier.finish(ctx, taskId)
                toast(t("数据包下载失败：%s", e.message))
                onDone(false)
            }
        }
    }

    fun bundledJres(): List<Int> = JreManager.bundledMajors(ctx)
    fun installedJres(): List<Int> = JreManager.BUNDLED.filter { JreManager.isInstalled(ctx, it) }
    fun jreInstalled(major: Int) = JreManager.isInstalled(ctx, major)
    fun jreVersionLabel(major: Int) = JreManager.versionLabel(ctx, major)
    fun jreSize(major: Int) = JreManager.installedSize(ctx, major)
}

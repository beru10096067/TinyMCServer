package dev.tinymcserver.app.core.server

import android.content.Context
import android.system.Os
import android.system.OsConstants
import dev.tinymcserver.app.core.backup.BackupArchive
import dev.tinymcserver.app.core.model.InstanceState
import dev.tinymcserver.app.core.model.InstanceRuntime
import dev.tinymcserver.app.core.model.ServerInstance
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.runtime.JreManager
import dev.tinymcserver.app.core.storage.EulaManager
import dev.tinymcserver.app.core.storage.InstanceStore
import dev.tinymcserver.app.core.storage.Paths
import dev.tinymcserver.app.core.trigger.TriggerEngine
import dev.tinymcserver.app.core.tunnel.Friends
import dev.tinymcserver.app.core.storage.ServerProperties
import dev.tinymcserver.app.core.util.DeviceHealthReader
import dev.tinymcserver.app.core.util.ProcessUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import dev.tinymcserver.app.core.frp.FrpAutoStarter
import dev.tinymcserver.app.core.i18n.t

/** 全局启停入口：按实例 id 管理运行期控制器 */
object ServerManager {

    private val controllers = ConcurrentHashMap<String, RuntimeController>()

    fun controller(ctx: Context, instance: ServerInstance): RuntimeController {
        val c = controllers.getOrPut(instance.id) { RuntimeController(ctx.applicationContext, instance) }
        c.instance = instance
        return c
    }

    fun controllerOrNull(id: String): RuntimeController? = controllers[id]

    fun all(): List<RuntimeController> = controllers.values.toList()

    fun runningCount(): Int =
        controllers.values.count { it.state.value.state == InstanceState.RUNNING }

    /** 实例被删除后丢弃控制器 */
    fun forget(id: String) { controllers.remove(id) }

    fun stopAll() { controllers.values.forEach { it.requestStop() } }
}

/**
 * 单个实例的运行期控制器：组装命令、启动进程、读写 stdio、日志解析、自动重启、内存采样。
 */
class RuntimeController(
    private val appCtx: Context,
    @Volatile var instance: ServerInstance,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(InstanceRuntime(maxPlayers = instance.config.maxPlayers))
    val state: StateFlow<InstanceRuntime> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val ring = ArrayDeque<String>()
    private val publishPending = AtomicBoolean(false)

    /** 一次进程运行。停止定时器、清理逻辑都绑定到具体的一次运行，不会误伤之后启动的进程。 */
    private class Run(val process: Process) {
        val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
        val startedAt = System.currentTimeMillis()
        val exited = CompletableDeferred<Unit>()
        @Volatile var ready = false
    }

    /** 保护状态切换：启动 / 停止 / 维护互斥判断都在这把锁里完成 */
    private val lifecycle = Any()
    @Volatile private var current: Run? = null
    @Volatile private var userStop = false
    private var maintenance = false
    private var restartCount = 0
    private var restartJob: Job? = null
    private var memJob: Job? = null
    private var pregenJob: Job? = null
    @Volatile private var pregen: PregenEngine? = null

    private val writeLock = Any()
    /** 命令按提交顺序逐条写入 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val commandDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val lineListeners = CopyOnWriteArrayList<(String) -> Unit>()

    /** 前台服务是否需要继续保活：运行、启停过程中，等待自动重启，或正在安装 / 备份 / 恢复 */
    val needsKeepAlive: Boolean
        get() = when (_state.value.state) {
            InstanceState.STARTING, InstanceState.RUNNING, InstanceState.STOPPING -> true
            else -> synchronized(lifecycle) { maintenance || restartJob?.isActive == true }
        }

    /** 是否正处于「Android 环境固有告警」的折叠状态（glibc 版 JNA / oshi 降级） */
    private var noiseSuppressing = false
    private var noiseSuppressed = 0

    val dir: File get() = Paths.instanceDir(appCtx, instance.id)
    val jar: File get() = File(dir, instance.jarFile)
    /** 不能按 jar 路径找进程：Forge 的命令行里没有 jar，@文件 也可能已被 java 展开 */
    private val processMarker: String get() = LaunchArgs.processMarker(dir)
    val propertiesFile: File get() = File(dir, "server.properties")

    // ---------------- 公共操作 ----------------

    fun start(restart: Boolean = false) {
        synchronized(lifecycle) {
            if (!isIdle()) return
            if (maintenance) {
                appendLocal(t("正在安装、备份或恢复，完成后再启动"))
                return
            }
            if (!restart) {
                restartJob?.cancel()
                restartCount = 0
            }
            userStop = false
            _state.update { it.copy(state = InstanceState.STARTING, exitCode = null) }
        }
        scope.launch { doStart() }
    }

    private fun isIdle(): Boolean =
        _state.value.state == InstanceState.STOPPED || _state.value.state == InstanceState.CRASHED

    /** 在服务端停止的前提下执行 [block]，期间禁止启动 */
    suspend fun <T> withMaintenance(block: suspend () -> T): T {
        synchronized(lifecycle) {
            if (!isIdle()) throw IllegalStateException(t("请先停止服务端"))
            if (maintenance) throw IllegalStateException(t("已有安装、备份或恢复正在进行"))
            maintenance = true
            restartJob?.cancel()
        }
        try {
            return block()
        } finally {
            synchronized(lifecycle) { maintenance = false }
        }
    }

    /**
     * 让运行中的服务端把世界完整写盘并暂停自动保存，再执行 [block]，最后恢复自动保存。
     * 期间服务端若停止，说明 [block] 读到的文件可能不一致，按失败处理。
     */
    suspend fun <T> withSavingPaused(block: suspend () -> T): T {
        val r = synchronized(lifecycle) {
            val cur = current
            if (cur == null || _state.value.state != InstanceState.RUNNING) {
                throw IllegalStateException(t("服务端正在启动或停止，请稍后再试"))
            }
            if (maintenance) throw IllegalStateException(t("已有安装、备份或恢复正在进行"))
            maintenance = true
            cur
        }
        try {
            pregen?.let { engine ->
                engine.pauseNow()
                // 先等它自己的存盘回复，否则会被误认为是备份的
                withTimeoutOrNull(120_000) { while (engine.saving && pregen === engine) delay(100) }
                    ?: throw IllegalStateException(t("服务端没有确认世界已保存，请停止后再备份"))
            }
            write(r, "save-off")
            val saved = CompletableDeferred<Boolean>()
            val listener: (String) -> Unit = { line -> LogParser.saveResult(line)?.let { saved.complete(it) } }
            lineListeners += listener
            val ok = try {
                write(r, "save-all flush")
                withTimeoutOrNull(120_000) { saved.await() } ?: false
            } finally {
                lineListeners -= listener
            }
            if (!ok) throw IllegalStateException(t("服务端没有确认世界已保存，请停止后再备份"))
            val result = block()
            if (current !== r || _state.value.state != InstanceState.RUNNING) {
                throw IllegalStateException(t("备份途中服务端停止了，请重新备份"))
            }
            return result
        } finally {
            if (current === r) write(r, "save-on")
            synchronized(lifecycle) { maintenance = false }
        }
    }

    /**
     * 重新生成地图：运行中的服务端先正常停止（save-all + stop），
     * 再删除 level-name 对应的世界目录（主世界 / 下界 / 末地），最后重新启动，让服务端自己生成新地图。
     * 不做备份；插件、配置与其他文件一律不动。
     */
    fun regenerateWorld() {
        synchronized(lifecycle) { restartJob?.cancel() }
        scope.launch {
            val st = _state.value.state
            if (st == InstanceState.RUNNING || st == InstanceState.STARTING) {
                runCatching { sendCommand("save-all") }
                delay(1_500)
                requestStop()
                withTimeoutOrNull(190_000) {
                    while (_state.value.state != InstanceState.STOPPED &&
                        _state.value.state != InstanceState.CRASHED
                    ) {
                        delay(300)
                    }
                }
            }
            val now = _state.value.state
            if (now != InstanceState.STOPPED && now != InstanceState.CRASHED) {
                appendLocal(t("服务端未能停止，已取消重新生成地图"))
                return@launch
            }
            val levelName = runCatching {
                if (propertiesFile.isFile) ServerProperties.parse(propertiesFile.readText())["level-name"]
                else null
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "world"
            var removed = 0
            runCatching {
                withMaintenance {
                    for (name in listOf(levelName, "${levelName}_nether", "${levelName}_the_end")) {
                        val f = File(dir, name)
                        if (f.exists() && runCatching { f.deleteRecursively() }.getOrDefault(false)) removed++
                    }
                }
            }.onFailure {
                appendLocal(it.message.orEmpty())
                return@launch
            }
            appendLocal(t("已删除 %s 个世界目录，正在重新生成…", removed))
            start()
        }
    }

    fun requestStop() {
        val r = synchronized(lifecycle) {
            userStop = true
            restartJob?.cancel()
            when (_state.value.state) {
                InstanceState.STOPPING, InstanceState.STOPPED -> return
                InstanceState.CRASHED -> {
                    _state.update { it.copy(state = InstanceState.STOPPED) }
                    return
                }
                // 进程尚未创建：doStart 创建进程前会检查 userStop
                else -> current ?: return
            }.also { _state.update { it.copy(state = InstanceState.STOPPING) } }
        }
        sendCommand("stop")
        // 大型世界保存很慢：SIGTERM 后仍留足时间给 JVM 的关服钩子，最后才用 SIGKILL
        scope.launch { terminate(r, termAfterMs = 60_000, killAfterMs = 120_000) }
    }

    /** 立即要求进程退出，10 秒后仍未退出则强杀 */
    fun forceKill() {
        val r = synchronized(lifecycle) {
            userStop = true
            restartJob?.cancel()
            val cur = current ?: return
            _state.update { it.copy(state = InstanceState.STOPPING) }
            cur
        }
        scope.launch { terminate(r, termAfterMs = 0, killAfterMs = 10_000) }
    }

    /** 等待当前进程退出；没有进程时立即返回 true */
    suspend fun awaitExit(timeoutMs: Long): Boolean {
        val r = current ?: return true
        return withTimeoutOrNull(timeoutMs) { r.exited.await() } != null
    }

    private suspend fun terminate(r: Run, termAfterMs: Long, killAfterMs: Long) {
        if (withTimeoutOrNull(termAfterMs) { r.exited.await() } != null || r.exited.isCompleted) return
        if (termAfterMs > 0) appendLocal(t("停止超时，强制结束进程"))
        signal(r, OsConstants.SIGTERM)
        if (withTimeoutOrNull(killAfterMs) { r.exited.await() } != null) return
        appendLocal(t("进程没有响应，已强制杀掉"))
        signal(r, OsConstants.SIGKILL)
    }

    /**
     * Android 的 Process.destroy() / destroyForcibly() 都只发 SIGTERM，还会立刻关掉输出管道，
     * 看不到关服日志；因此按 pid 直接发信号，找不到 pid 时才退回 destroy()。
     */
    private fun signal(r: Run, sig: Int) {
        if (r.exited.isCompleted) return
        val pid = ProcessUtil.findPid(processMarker)
        val sent = pid > 0 && runCatching { Os.kill(pid.toInt(), sig) }.isSuccess
        if (!sent) r.process.destroy()
    }

    fun sendCommand(cmd: String) {
        val r = current ?: run { appendLocal(t("进程未运行")); return }
        scope.launch(commandDispatcher) {
            write(r, cmd)
                .onSuccess { appendLocal("> $cmd") }
                .onFailure { appendLocal(t("命令发送失败: %s", it.message)) }
        }
    }

    private fun write(r: Run, cmd: String): Result<Unit> = runCatching {
        synchronized(writeLock) {
            r.writer.write(cmd)
            r.writer.newLine()
            r.writer.flush()
        }
    }

    fun appendLocal(line: String) = appendLine("[Tiny] $line")

    // ---------------- 内部 ----------------

    private suspend fun doStart() = withContext(Dispatchers.IO) {
        try {
            // 上次恢复备份若被中途杀掉，先把原文件放回去
            BackupArchive.recover(dir)
            if (!jar.exists()) {
                appendLine(t("[Tiny] 未找到 server.jar，请先在实例中下载服务端"))
                _state.update { it.copy(state = InstanceState.CRASHED) }
                return@withContext
            }
            if (!EulaManager.isAccepted(dir)) {
                appendLine(t("[Tiny] 尚未同意 Mojang EULA，无法启动"))
                _state.update { it.copy(state = InstanceState.CRASHED) }
                return@withContext
            }
            val major = instance.config.jreMajor
            val jreHome = Paths.jreHome(appCtx, major)
            if (!Paths.jreJava(appCtx, major).exists()) {
                appendLine(t("[Tiny] 未安装 JRE %s，请到「设置 → JRE 管理」安装", major))
                _state.update { it.copy(state = InstanceState.CRASHED) }
                return@withContext
            }
            // 自愈：确保 bin/java 有可执行权限（否则 exec 报 error=13 Permission denied）
            if (!JreManager.ensureExecutable(appCtx, major)) {
                appendLine(t("[Tiny] JRE %s 的 bin/java 不可执行，自动修复失败，请到设置里「重装」该 JRE", major))
                _state.update { it.copy(state = InstanceState.CRASHED) }
                return@withContext
            }

            if (!clearOrphan()) {
                appendLine(t("[Tiny] 上次残留的服务端进程无法结束，请重启手机后再试"))
                _state.update { it.copy(state = InstanceState.CRASHED) }
                return@withContext
            }

            // server.properties 为准：把其中的改动同步回实例配置，再补齐缺失的键
            val merged = ServerProperties.mergeInto(instance.config, propertiesFile)
            if (merged != instance.config) {
                instance = instance.copy(config = merged)
                InstanceStore.update(appCtx, instance)
            }
            ServerProperties.applyConfig(propertiesFile, instance.config)
            File(dir, "tmp").mkdirs()

            // 服务端自带的 JNA 是 glibc 版，在 Android 上一定加载失败（找不到 libc.so.6）；
            // 换成 bionic 版后 oshi 才能正常初始化，控制台不再刷那串红字。
            val jnaDir = JnaCompat.prepare(appCtx.assets, dir)

            _state.update {
                it.copy(
                    startedAt = System.currentTimeMillis(),
                    players = 0,
                    onlinePlayers = emptyList(),
                    maxPlayers = instance.config.maxPlayers,
                )
            }
            appendLine(t("[Tiny] 使用 JRE %s 启动：%s %s", major, instance.config.type.display, instance.config.mcVersion))
            if (jnaDir != null) appendLine(t("[Tiny] 已为服务端启用 Android 版 JNA 原生库"))

            val args = LaunchArgs.build(jreHome, instance.config, dir, jar, PhoneAgent.prepare(appCtx, instance.config, major, dir))
            appendLine(t("[Tiny] 启动参数: ") + args.drop(1).joinToString(" "))
            val pb = LaunchArgs.process(args, jreHome, dir)
            val r = synchronized(lifecycle) {
                if (userStop) {
                    _state.update { it.copy(state = InstanceState.STOPPED) }
                    return@withContext
                }
                Run(pb.start()).also {
                    current = it
                    _state.update { s -> s.copy(state = InstanceState.RUNNING, pid = -1) }
                }
            }
            supervise(r)
        } catch (e: Exception) {
            appendLine(t("[Tiny] 启动失败：%s", e.message))
            synchronized(lifecycle) {
                _state.update { it.copy(state = InstanceState.CRASHED) }
                scheduleRestart(uptimeMs = 0)
            }
        }
    }

    /** 上次 App 被系统杀掉时，java 子进程可能还活着；同一个世界绝不能同时跑两个服务端 */
    suspend fun clearOrphan(): Boolean {
        val pid = ProcessUtil.findPid(processMarker)
        if (pid <= 0) return true
        appendLocal(t("发现上次残留的服务端进程，正在等待它保存并退出…"))
        for ((sig, seconds) in listOf(OsConstants.SIGTERM to 60, OsConstants.SIGKILL to 5)) {
            val p = ProcessUtil.findPid(processMarker)
            if (p <= 0) return true
            runCatching { Os.kill(p.toInt(), sig) }
            repeat(seconds) {
                delay(1_000)
                if (ProcessUtil.findPid(processMarker) <= 0) return true
            }
        }
        return false
    }

    /** 读取输出直到进程退出，然后统一清理。无论读取是正常结束还是抛异常，清理都会执行。 */
    private suspend fun supervise(r: Run) {
        try {
            // 触发器引擎：日志驱动；命令直接写回服务端 stdin
            TriggerEngine.register(
                TriggerEngine.Session(
                    ctx = appCtx,
                    instanceId = instance.id,
                    scope = scope,
                    send = { cmd -> write(r, cmd) },
                    online = { _state.value.onlinePlayers },
                    maxPlayers = { instance.config.maxPlayers },
                    running = {
                        _state.value.state == InstanceState.RUNNING ||
                            _state.value.state == InstanceState.STARTING
                    },
                    notice = { text -> appendLocal(text) },
                )
            )
            val pid = ProcessUtil.findPid(processMarker)
            appendLine(t("[Tiny] 进程已启动") + if (pid > 0) " (pid=$pid)" else "")
            _state.update { it.copy(pid = pid) }

            // 关联启动：拉起绑定本实例的 frp 隧道（失败不影响服务器）
            runCatching { FrpAutoStarter.onServerStarted(instance.id) }
            runCatching { Friends.tunnel.onServerStarted(instance.id, instance.config.port) }

            startMemorySampler()

            val reader = r.process.inputStream.bufferedReader(Charsets.UTF_8)
            while (true) {
                val line = reader.readLine() ?: break
                handleLine(r, line)
            }
        } catch (e: IOException) {
            // 进程被 destroy() 时输出管道会先关闭，属于正常的结束路径
        } catch (e: Exception) {
            appendLine(t("[Tiny] 启动失败：%s", e.message))
        }

        val code = r.process.waitFor()
        val uptime = System.currentTimeMillis() - r.startedAt
        r.exited.complete(Unit)
        current = null
        runCatching { r.writer.close() }
        memJob?.cancel()
        pregenJob?.cancel()
        pregen = null
        runCatching { TriggerEngine.unregister(instance.id) }
        runCatching { FrpAutoStarter.onServerStopped(instance.id) }
        runCatching { Friends.tunnel.onServerStopped(instance.id) }
        flushNoise()
        appendLine(
            t("[Tiny] 进程退出，返回码 %s", code) +
                if (code != 0) "（${CrashDiagnostics.explain(code)}）" else ""
        )
        if (!userStop && code != 0) {
            runCatching { diagnose(dir, r.startedAt) }
            appendLocal(
                t("排查建议：① 在「参数」里把 JIT 预设往下换（先试「单编译线程」，仍崩溃再用「纯解释执行」）；") +
                    t("② 降低 Xmx（先试 2048）；③ 换一个 JRE 版本（如 25 / 17）试。")
            )
        }
        synchronized(lifecycle) {
            val end = LifecyclePolicy.finalState(userStop, code, r.ready)
            _state.update {
                it.copy(
                    state = end,
                    exitCode = code,
                    players = 0,
                    onlinePlayers = emptyList(),
                    pid = -1,
                    memoryUsedMb = 0,
                    pregen = "",
                )
            }
            if (end == InstanceState.CRASHED) scheduleRestart(uptime)
        }
    }

    /**
     * 异常退出后收集崩溃现场。Android 上 java 子进程被原生层 abort 时，
     * App 只能拿到退出码，真正的死因在 hs_err_<pid>.log 与 logcat 的 crash buffer 里。
     */
    private suspend fun diagnose(dir: File, since: Long) {
        appendLocal(t("进程异常退出，开始收集崩溃现场…"))
        _state.update { it.copy(crashSummary = "") }
        val sb = StringBuilder()

        val hs = withContext(Dispatchers.IO) {
            runCatching { CrashDiagnostics.readHsErr(dir, since) }.getOrNull()
        }
        if (hs != null) {
            appendLocal(t("找到 JVM 崩溃报告 %s：", hs.first.name))
            hs.second.lineSequence().forEach { appendLine(t("[崩溃] %s", it)) }
            sb.append(t("=== JVM 崩溃报告 ")).append(hs.first.name).append(" ===\n")
                .append(hs.second).append('\n')
        } else {
            appendLocal(t("没有生成 hs_err_pid*.log —— 崩溃发生在 JVM 之外的原生层（如 bionic 分配器 / 动态链接器）。"))
            sb.append(t("未生成 hs_err 报告（崩溃点在 JVM 之外的原生层）\n"))
        }

        val lg = withTimeoutOrNull(8_000) {
            withContext(Dispatchers.IO) {
                runCatching { CrashDiagnostics.captureLogcat() }.getOrDefault(emptyList())
            }
        } ?: emptyList()
        if (lg.isEmpty()) {
            appendLocal(t("logcat 未取到内容（部分系统限制读取，可忽略）"))
        } else {
            appendLocal(t("logcat 崩溃片段（%s 行）：", lg.size))
            lg.forEach { appendLine("[logcat] $it") }
            sb.append("\n=== logcat ===\n").append(lg.joinToString("\n"))
        }

        _state.update { it.copy(crashSummary = sb.toString()) }
        appendLocal(t("诊断信息已生成，点底部「诊断」查看或复制。"))
    }

    /** 须在 [lifecycle] 锁内调用 */
    private fun scheduleRestart(uptimeMs: Long) {
        if (userStop || !instance.config.autoRestart) return
        val next = LifecyclePolicy.nextRestart(restartCount, uptimeMs)
        if (next == null) {
            appendLine(t("[Tiny] 自动重启已达上限(5)，停止。"))
            return
        }
        restartCount = next
        appendLocal(t("将在 10 秒后自动重启（第 %s 次）", next))
        restartJob = scope.launch {
            delay(10_000)
            if (!userStop) start(restart = true)
        }
    }

    private fun handleLine(r: Run, line: String) {
        lineListeners.forEach { l -> runCatching { l(line) } }
        runCatching { TriggerEngine.onLine(instance.id, line) }
        if (pregen?.onLine(line) == true) return
        // Android 环境固有告警（glibc 版 JNA / oshi 降级）：原文写进 logs/android-noise.log，
        // 控制台只留一行提示，避免整屏红字掩盖真正的问题。
        if (noiseSuppressing) {
            if (LogParser.isStackTraceLine(line)) {
                noiseSuppressed++
                appendNoiseFile(line)
                return
            }
            noiseSuppressing = false
        }
        if (LogParser.isAndroidNativeNoise(line)) {
            noiseSuppressing = true
            noiseSuppressed++
            appendNoiseFile(line)
            return
        }
        appendLine(line)
        // 在线玩家完全由日志事件维护：joined 加入、left 移除，
        // 人数直接取列表长度，不再依赖 list 命令的输出。
        val joined = LogParser.join(line)
        val left = LogParser.leave(line)
        if (joined != null || left != null) {
            _state.update { cur ->
                val online = when {
                    joined == null -> cur.onlinePlayers - left.orEmpty()
                    joined in cur.onlinePlayers -> cur.onlinePlayers
                    else -> cur.onlinePlayers + joined
                }
                cur.copy(onlinePlayers = online, players = online.size)
            }
            // 玩家一进来就让出 CPU，不等下一次定时检查
            tickPregen()
        }
        when {
            LogParser.isOom(line) -> appendLocal(t("检测到内存溢出(OOM)，建议提高 Xmx 或降低视距"))
            LogParser.isReady(line) -> {
                r.ready = true
                // 启动阶段的固有告警此时统一收尾，只留一行提示
                flushNoise()
                appendLocal(t("服务端已就绪"))
                startPregen(r)
            }
        }
    }

    /** 结束一段被折叠的告警，补一行提示 */
    private fun flushNoise() {
        noiseSuppressing = false
        if (noiseSuppressed > 0) {
            appendLine(t("[Tiny] 已忽略 %s 行 Android 环境固有告警（oshi 读取系统信息受限，不影响运行；原文见 logs/android-noise.log）", noiseSuppressed))
            noiseSuppressed = 0
        }
    }

    /** 被折叠的告警原文仍然留档，供排查时查看 */
    private fun appendNoiseFile(line: String) {
        runCatching {
            val f = File(dir, "logs/android-noise.log")
            f.parentFile?.mkdirs()
            f.appendText(line + "\n")
        }
    }

    /** 日志先进缓冲区，每 100ms 最多向界面发布一次，避免刷屏时反复复制整个列表 */
    private fun appendLine(line: String) {
        synchronized(ring) {
            ring.addLast(line)
            while (ring.size > 3000) ring.removeFirst()
        }
        if (publishPending.compareAndSet(false, true)) {
            scope.launch {
                delay(100)
                publishPending.set(false)
                synchronized(ring) { _log.value = ring.toList() }
            }
        }
    }

    /** Folia 没有 forceload 命令，不启用 */
    private fun startPregen(r: Run) {
        if (instance.config.type == ServerType.FOLIA) return
        val levelName = runCatching { ServerProperties.parse(propertiesFile.readText())["level-name"] }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: "world"
        val world = File(dir, levelName)
        pregen = PregenEngine(
            targetRadius = PregenEngine.autoRadius(freeMb()),
            state = PregenState.load(world),
            send = { write(r, it) },
            save = { s -> runCatching { PregenState.save(world, s) } },
            notice = { appendLocal(it) },
            later = { next -> scope.launch { delay(PregenEngine.GAP_MS); next() } },
        )
        pregenJob?.cancel()
        pregenJob = scope.launch {
            while (true) {
                tickPregen()
                delay(10_000)
            }
        }
    }

    private fun freeMb(): Long = dir.usableSpace / (1024 * 1024)

    private fun tickPregen() {
        val engine = pregen ?: return
        engine.tick(
            DeviceHealthReader.read(appCtx),
            _state.value.players,
            busy = synchronized(lifecycle) { maintenance || _state.value.state != InstanceState.RUNNING },
            lowStorage = freeMb() < PregenEngine.MIN_FREE_MB,
        )
        _state.update { it.copy(pregen = engine.status) }
    }

    private fun startMemorySampler() {
        memJob?.cancel()
        memJob = scope.launch {
            while (true) {
                val pid = ProcessUtil.findPid(processMarker)
                if (pid > 0) {
                    val used = ProcessUtil.readVmRss(pid)
                    _state.update {
                        it.copy(pid = pid, memoryUsedMb = used, memoryMaxMb = instance.config.xmxMb.toLong())
                    }
                } else {
                    _state.update { it.copy(memoryMaxMb = instance.config.xmxMb.toLong()) }
                }
                delay(5000)
            }
        }
    }
}

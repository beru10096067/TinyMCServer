package dev.tinymcserver.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import dev.tinymcserver.app.core.backup.BackupManager
import dev.tinymcserver.app.core.model.InstanceState
import dev.tinymcserver.app.core.server.ServerManager
import dev.tinymcserver.app.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import dev.tinymcserver.app.core.i18n.t

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(vm: AppViewModel, nav: NavController, id: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val inst = vm.instances.collectAsState().value.firstOrNull { it.id == id }
    if (inst == null) { Text(t("实例不存在"), Modifier.padding(16.dp)); return }

    var tick by remember { mutableIntStateOf(0) }
    var exportTarget by remember { mutableStateOf<File?>(null) }
    var pendingRestore by remember { mutableStateOf<File?>(null) }
    val job by vm.backupJob.collectAsState()
    val busy = job != null
    val controller = remember(id) { ServerManager.controller(ctx, inst) }
    val st by controller.state.collectAsState()
    val stopped = st.state == InstanceState.STOPPED || st.state == InstanceState.CRASHED
    val backups = remember(tick, busy) { BackupManager.list(ctx, id) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val src = exportTarget
        if (uri != null && src != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openOutputStream(uri)?.use { out ->
                            src.inputStream().use { it.copyTo(out) }
                        }
                    }
                    vm.toast(t("已导出到所选位置"))
                }.onFailure { vm.toast(t("导出失败：%s", it.message)) }
            }
        }
        exportTarget = null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(t("备份")) },
                navigationIcon = {
                    IconButton(onClick = { if (nav.previousBackStackEntry != null) nav.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = t("返回"))
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement =
                androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !busy,
                    onClick = { vm.backup(inst, worldOnly = false) },
                    modifier = Modifier.weight(1f),
                ) { Text(t("全量备份")) }
                Button(
                    enabled = !busy,
                    onClick = { vm.backup(inst, worldOnly = true) },
                    modifier = Modifier.weight(1f),
                ) { Text(t("仅世界")) }
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                Text(
                    job?.second.orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
            Text(
                t("备份保存在实例目录 backups/ 下，可导出到外置存储。") +
                    if (stopped) "" else "\n" + t("恢复备份前请先停止服务端。"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            LazyColumn(Modifier.weight(1f)) {
                items(backups, key = { it.path }) { zip ->
                    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Row(
                            Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${zip.name}\n${"%.1f".format(zip.length() / 1048576.0)} MB",
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            IconButton(
                                enabled = !busy && stopped,
                                onClick = { pendingRestore = zip },
                            ) { Icon(Icons.Filled.Restore, contentDescription = t("恢复")) }
                            IconButton(onClick = {
                                exportTarget = zip
                                exportLauncher.launch(zip.name)
                            }) { Icon(Icons.Filled.Download, contentDescription = t("导出")) }
                            IconButton(onClick = {
                                BackupManager.delete(zip); tick++
                            }) { Icon(Icons.Filled.Delete, contentDescription = t("删除")) }
                        }
                    }
                }
            }
        }
    }

    pendingRestore?.let { zip ->
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text(t("恢复备份")) },
            text = { Text(t("将用「%s」替换当前的世界与文件，备份之后的改动会丢失。", zip.name)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingRestore = null
                    vm.restore(inst, zip)
                }) { Text(t("恢复")) }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text(t("取消")) } },
        )
    }
}

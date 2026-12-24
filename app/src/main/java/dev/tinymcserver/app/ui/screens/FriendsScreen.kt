package dev.tinymcserver.app.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import dev.tinymcserver.app.core.i18n.ja
import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.tunnel.Friends
import dev.tinymcserver.app.core.tunnel.Problem
import dev.tinymcserver.app.core.tunnel.TunnelState
import dev.tinymcserver.app.ui.AppViewModel

private const val ACCOUNT_PAGE = "https://playit.gg/account"

/** サーバー一覧の先頭に出す入口。いまの状態が一目で分かるようにする */
@Composable
fun FriendsCard(onOpen: () -> Unit) {
    val ctx = LocalContext.current
    val s by Friends.tunnel.state.collectAsState()
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth().clickable { onOpen() },
    ) {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Filled.Group, contentDescription = null)
            Column(Modifier.weight(1f)) {
                Text(ja("友達を呼ぶ", "Invite friends"), style = MaterialTheme.typography.titleMedium)
                Text(
                    problemText(s) ?: when {
                        s.claimUrl != null -> ja("ブラウザでの承認を待っています", "Waiting for your approval in the browser")
                        !s.linked -> ja("最初に1回だけ準備が必要です", "One-time setup needed")
                        !s.enabled -> ja("オフ", "Off")
                        s.online -> s.address.orEmpty()
                        s.address == null -> ja("アドレスを準備しています", "Getting your address")
                        else -> ja("サーバーを起動すると、つながります", "Connects when you start a server")
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val address = s.address
            if (s.linked && address != null) {
                IconButton(onClick = { shareAddress(ctx, address, null) }) {
                    Icon(Icons.Filled.Share, contentDescription = ja("アドレスを送る", "Share address"))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FriendsScreen(vm: AppViewModel, nav: NavController) {
    val s by Friends.tunnel.state.collectAsState()
    val instances by vm.instances.collectAsState()
    val serving = instances.firstOrNull { it.id == s.serving }?.config

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(ja("友達を呼ぶ", "Invite friends")) },
                navigationIcon = {
                    IconButton(onClick = { if (nav.previousBackStackEntry != null) nav.popBackStack() }) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = ja("戻る", "Back"))
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ProblemCard(s)
            when {
                s.claimUrl != null -> WaitingCard(s.claimUrl!!)
                !s.linked -> SetupCard()
                else -> LinkedContent(s, serving)
            }
        }
    }
}

@Composable
private fun SetupCard() {
    val ctx = LocalContext.current
    Text(
        ja("離れた友達も、このスマホのサーバーに入れるようになります。ルーターの設定は不要です。",
            "Friends anywhere can join the server on this phone. No router setup."),
    )
    Text(
        ja("1. 下のボタンで playit.gg を開く\n2. 無料登録かログインをして、承認する\n3. この画面に戻ると、アドレスが出る",
            "1. Open playit.gg with the button below\n2. Sign up for free or log in, then approve\n3. Come back here to see your address"),
    )
    Button(
        onClick = { open(ctx, Friends.tunnel.link()) },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(ja("はじめる", "Get started")) }
    Note(
        ja("通信は playit.gg の中継サーバーを通ります。準備は最初の1回だけです。",
            "Traffic goes through playit.gg's relay servers. You only do this once."),
    )
}

@Composable
private fun WaitingCard(url: String) {
    val ctx = LocalContext.current
    Busy(ja("ブラウザで承認されるのを待っています", "Waiting for your approval in the browser"))
    Button(onClick = { open(ctx, url) }, modifier = Modifier.fillMaxWidth()) {
        Text(ja("承認ページを開く", "Open the approval page"))
    }
    TextButton(onClick = { Friends.tunnel.cancelLink() }) { Text(ja("やめる", "Cancel")) }
}

@Composable
private fun LinkedContent(s: TunnelState, serving: InstanceConfig?) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var confirmUnlink by remember { mutableStateOf(false) }
    val address = s.address

    if (address == null) {
        if (s.enabled && s.problem == null) Busy(ja("アドレスを準備しています", "Getting your address"))
    } else {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    when {
                        !s.enabled -> ja("オフ", "Off")
                        s.online -> ja("● 友達が入れます", "● Friends can join") + (serving?.let { "（${it.name}）" } ?: "")
                        else -> ja("○ サーバーを起動すると、友達が入れます", "○ Friends can join once a server is running")
                    },
                    color = if (s.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.titleSmall,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SelectionContainer(Modifier.weight(1f)) {
                        Text(address, style = MaterialTheme.typography.titleLarge)
                    }
                    IconButton(onClick = { clipboard.setText(AnnotatedString(address)) }) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = ja("コピー", "Copy"))
                    }
                }
                Button(onClick = { shareAddress(ctx, address, serving) }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Share, contentDescription = null)
                    Text(ja("  友達に送る", "  Send to friends"))
                }
            }
        }
        Note(
            ja("アドレスは毎回同じです。知っている人は誰でも入れるので、友達だけに送ってください。",
                "The address stays the same. Anyone who knows it can join, so send it only to friends."),
        )
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(ja("サーバーの起動に合わせてつなぐ", "Connect when a server starts"), Modifier.weight(1f))
        Switch(checked = s.enabled, onCheckedChange = { Friends.tunnel.setEnabled(it) })
    }
    TextButton(onClick = { confirmUnlink = true }) { Text(ja("連携を解除", "Unlink")) }

    if (confirmUnlink) {
        AlertDialog(
            onDismissRequest = { confirmUnlink = false },
            title = { Text(ja("連携を解除しますか？", "Unlink?")) },
            text = {
                Text(
                    ja("友達は今のアドレスで入れなくなります。もう一度連携すると、アドレスが変わります。",
                        "Friends can no longer join with this address. Linking again gives you a new one."),
                )
            },
            confirmButton = {
                TextButton(onClick = { Friends.tunnel.unlink(); confirmUnlink = false }) { Text(ja("解除", "Unlink")) }
            },
            dismissButton = { TextButton(onClick = { confirmUnlink = false }) { Text(ja("やめる", "Cancel")) } },
        )
    }
}

@Composable
private fun ProblemCard(s: TunnelState) {
    val ctx = LocalContext.current
    val text = problemText(s) ?: return
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(text)
            if (s.detail.isNotBlank()) Text(s.detail, style = MaterialTheme.typography.bodySmall)
            if (s.problem == Problem.VERIFY_EMAIL || s.problem == Problem.LIMIT || s.problem == Problem.DISABLED) {
                OutlinedButton(onClick = { open(ctx, ACCOUNT_PAGE) }) {
                    Text(ja("playit.gg を開く", "Open playit.gg"))
                }
            }
        }
    }
}

private fun problemText(s: TunnelState): String? = when (s.problem) {
    null -> null
    Problem.NETWORK -> ja("playit.gg につながりません。通信を確認してください。自動でやり直します。",
        "Can't reach playit.gg. Check your connection. Retrying automatically.")
    Problem.REJECTED -> ja("承認されませんでした。もう一度お試しください。", "The request was declined. Please try again.")
    Problem.EXPIRED -> ja("承認の期限が切れました。もう一度お試しください。", "The request expired. Please try again.")
    Problem.VERIFY_EMAIL -> ja("playit.gg でメールアドレスの確認が必要です。済むと、自動で続きが進みます。",
        "playit.gg needs you to verify your email. This continues by itself once you do.")
    Problem.LIMIT -> ja("playit.gg の無料枠の上限です。使っていないトンネルか端末を、playit.gg で消してください。",
        "You reached the playit.gg free limit. Remove an unused tunnel or agent on playit.gg.")
    Problem.DISABLED -> ja("このアドレスは playit.gg で止められています。", "playit.gg has disabled this address.")
    Problem.KEY_REVOKED -> ja("playit.gg との連携が切れました。もう一度連携してください。",
        "The link to playit.gg was removed. Please link again.")
    Problem.AGENT_FAILED -> ja("接続ソフトが止まりました。自動でやり直します。", "The connector stopped. Retrying automatically.")
    Problem.OTHER -> ja("playit.gg でエラーが起きました。", "playit.gg returned an error.")
}

@Composable
private fun Busy(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        Text(text)
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun open(ctx: Context, url: String) {
    runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** 受け取った友達が、そのまま入れるだけの情報を付ける */
private fun shareAddress(ctx: Context, address: String, server: InstanceConfig?) {
    val version = server?.let { "\n" + ja("バージョン: ", "Version: ") + "Java ${it.mcVersion} (${it.type.display})" }.orEmpty()
    val text = ja("マイクラで一緒に遊ぼう！\n「マルチプレイ」→「サーバーを追加」に、このアドレスを入れてね。\n\n",
        "Join my Minecraft server!\nMultiplayer > Add Server, then enter this address:\n\n") + address + version
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    ctx.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

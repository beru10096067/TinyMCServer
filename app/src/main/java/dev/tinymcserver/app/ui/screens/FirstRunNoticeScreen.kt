package dev.tinymcserver.app.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.tinymcserver.app.core.i18n.t
import kotlinx.coroutines.delay

private val NoticeRed = Color(0xFFE53935)
private val NoticeBlue = Color(0xFF4C8DFF)

private fun noticeActivity(ctx: Context?): Activity? {
    var c = ctx
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/** 首次启动时的「开始之前」提示：正版来源、免费提醒、反馈渠道、Android 12 子进程限制说明。 */
@Composable
fun FirstRunNoticeScreen(onConfirm: () -> Unit) {
    val ctx = LocalContext.current
    val activity = remember(ctx) { noticeActivity(ctx) }

    // 倒计时：5 秒内右下角按钮不可点，走完变成「确定」
    var remain by remember { mutableIntStateOf(5) }
    LaunchedEffect(Unit) {
        for (i in 5 downTo 1) {
            delay(1000)
            remain = i - 1
        }
    }
    // 倒计时期间返回键不生效，必须明确选择
    BackHandler(enabled = true) { }

    Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 18.dp)) {
            Text(
                t("开始之前"),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))

            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                NoticeSection(t("简介"))
                NoticePara(t("Tiny MC Server 是一款运行在 Android 手机上的 Minecraft Java 版服务端启动器。内置精简版 OpenJDK，不需要 root，也不依赖 Termux。创建实例、下载服务端、进入控制台、安装插件和数据包、备份与清理、frp 公网联机都在同一个应用里完成。界面支持五种语言，分享日志会自动隐去玩家 IP 与 UUID；Vanilla / Paper / Purpur / Folia / Gale / Fabric / Forge / NeoForge 八种服务端都能一键创建。"))

                NoticeSection(t("只在这三个地方发布"))
                NoticeLink("GitHub", "https://github.com/TinyMCServer/TinyMCServer")
                NoticeLink("Codeberg", "https://codeberg.org/starclimber/TinyMCServer")
                NoticeLink("Gitea", "https://gitea.com/starclimber/TinyMCServer")
                NoticePara(
                    t("如果你不是从上面任何一处下载的，请多加小心。本软件完全免费，谨防任何形式的收费，各种下载站里的“官方版”“破解版”也都不要信。"),
                    color = NoticeRed,
                )

                NoticeSection(t("遇到问题"))
                NoticePara(t("请到 GitHub 提 Issue："))
                NoticeLink("GitHub Issues", "https://github.com/TinyMCServer/TinyMCServer/issues")
                NoticePara(
                    t("不要在下载站提问：那里的“客服”可能会收费，但他们不是开发者，收了费也说不出什么，甚至不知道这个软件是干什么的。唯一的例外是 git.hiwiki.org，可以在那里反馈。"),
                    color = NoticeRed,
                )
                NoticePara(t("这个项目还在早期，可能有不少问题；遇到问题可以先问问 AI，再来提 Issue。"))

                NoticeSection(t("Android 12 及以上：子进程限制"))
                NoticePara(
                    t("另外提醒 Android 12 及以上的用户：系统会限制应用能派生的子进程数量，服务端运行一段时间后可能被系统直接终止，而控制台不会有任何报错。你需要关闭这项限制：如果能在开发者选项里找到“子进程限制 / Phantom process killing”，就直接关闭；如果找不到入口，就用 ADB 或 Shizuku + aShell 执行关闭命令。"),
                    color = NoticeRed,
                )

                NoticeSection(t("首次使用"))
                NoticePara(t("第一次创建实例需要下载 JRE 和服务端 jar（约 100–200 MB），建议连上 Wi-Fi 再开始。"))

                NoticeSection(t("官网与更新日志"))
                NoticeLink(t("官网"), "https://tinymcserver.quest.l.cd/")
                NoticeLink(t("更新日志"), "https://github.com/TinyMCServer/TinyMCServer/blob/main/CHANGELOG.md")
                NoticePara(t("觉得这个软件对你有帮助的话，欢迎点个 Star ⭐ —— 每一颗星都是我们继续做下去的动力！"))
            }

            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                OutlinedButton(onClick = { activity?.finish() }) {
                    Text(t("取消"))
                }
                Button(
                    onClick = onConfirm,
                    enabled = remain == 0,
                ) {
                    Text(if (remain > 0) t("请稍候 %s s", remain) else t("确定"))
                }
            }
        }
    }
}

@Composable
private fun NoticeSection(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 14.dp, bottom = 4.dp),
    )
}

@Composable
private fun NoticePara(text: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

@Composable
private fun NoticeLink(label: String, url: String) {
    val uri = LocalUriHandler.current
    Row(
        Modifier.fillMaxWidth().padding(bottom = 3.dp).clickable { runCatching { uri.openUri(url) } }
    ) {
        Text(
            "$label → ",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            url,
            style = MaterialTheme.typography.bodySmall,
            color = NoticeBlue,
            modifier = Modifier.weight(1f),
        )
    }
}

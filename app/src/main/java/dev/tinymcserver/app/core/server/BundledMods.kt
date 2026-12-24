package dev.tinymcserver.app.core.server

import dev.tinymcserver.app.core.i18n.t
import dev.tinymcserver.app.core.model.InstanceConfig
import dev.tinymcserver.app.core.model.ServerType
import dev.tinymcserver.app.core.net.Http
import dev.tinymcserver.app.core.util.HashUtil
import java.io.File

/**
 * 可自动安装的轻量化模组。版本固定为实际一起运行验证过的组合，
 * 不追最新版：模组更新后互相冲突会让服务端直接起不来。
 */
object BundledMods {

    data class Mod(val key: String, val url: String, val size: Long, val sha512: String, val conflicts: List<String> = emptyList())

    private const val CDN = "https://cdn.modrinth.com/data"

    private val RADIUM = Mod(
        "radium", "$CDN/2gvRmQXx/versions/n947JjJH/radium-mc1.20.1-0.12.4%2Bgit.26c9d8e.jar", 713454,
        "7b59c491d72801257c740626faab8c14ed580db28493c474147341531bca3de5ea822d4042d3786ae619449b6f6ffc1001a1cdc1b9276ec900e57ab17dd8989a",
        // 同为 Lithium 移植，不能同时安装
        conflicts = listOf("canary", "lithium"),
    )
    private val MODERNFIX = Mod(
        "modernfix", "$CDN/nmDcB62a/versions/3tOhOJc4/modernfix-forge-5.29.1%2Bmc1.20.1.jar", 1047385,
        "68c6379b2c7289435300e26ed06f02193d49c83b7e1e188e37c8742dab20a88dcbe3c773413d2b2db464bc330e175f67486745e9da2a42a365098c867c2331b2",
    )
    private val CHUNKY = Mod(
        "chunky", "$CDN/fALzjamp/versions/4FTDk9wv/Chunky-1.3.146.jar", 341451,
        "13ef9d5bfea1895118eec45aa3071e2d79408241f29990624f67e157d4c525391753b0a1539ff3359dad79a6e5ab5e0b84fffbe528bdefcaaefd579ec794d9c9",
    )

    fun supports(type: ServerType, mcVersion: String): Boolean =
        type == ServerType.FORGE && mcVersion == "1.20.1"

    /** 按配置还缺哪些模组；[present] 是 mods/ 里已有的文件名 */
    fun missing(cfg: InstanceConfig, present: List<String>): List<Mod> {
        if (!supports(cfg.type, cfg.mcVersion)) return emptyList()
        val wanted = buildList {
            if (cfg.lightMods) { add(RADIUM); add(MODERNFIX) }
            if (cfg.pregenRadius > 0) add(CHUNKY)
        }
        val names = present.map { it.lowercase() }.filter { it.endsWith(".jar") }
        return wanted.filter { m -> names.none { n -> (m.conflicts + m.key).any { n.startsWith(it) } } }
    }

    fun install(dir: File, cfg: InstanceConfig, isCancelled: () -> Boolean, onProgress: (Float, String) -> Unit) {
        val mods = File(dir, cfg.type.contentDirName)
        val todo = missing(cfg, mods.list()?.toList().orEmpty())
        if (todo.isEmpty()) return
        mods.mkdirs()
        todo.forEachIndexed { i, m ->
            onProgress(i.toFloat() / todo.size, t("安装轻量化模组 %s…", m.key))
            val name = java.net.URLDecoder.decode(m.url.substringAfterLast('/'), "UTF-8")
            Http.download(m.url, File(mods, name), isCancelled, expectedSize = m.size, verify = {
                if (HashUtil.verify(it, m.sha512, HashUtil.SHA512) == false) {
                    throw RuntimeException(t("插件校验失败（%s 不匹配），已删除", HashUtil.SHA512))
                }
            })
        }
    }
}

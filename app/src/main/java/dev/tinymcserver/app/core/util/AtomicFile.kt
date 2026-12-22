package dev.tinymcserver.app.core.util

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 原子地写入文本：先写同目录临时文件并落盘，再改名替换。中途被杀也不会留下半截文件。 */
fun File.writeTextAtomic(text: String) {
    parentFile?.mkdirs()
    val tmp = File(parentFile, ".$name.tmp")
    try {
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        tmp.replaceTo(this)
    } finally {
        tmp.delete()
    }
}

/** 改名并覆盖目标（同一文件系统内是原子操作） */
fun File.replaceTo(target: File) {
    Files.move(toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
}

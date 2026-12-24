package dev.tinymcserver.app.core.i18n

import java.util.Locale

/** 翻訳表に日本語がないため、このフォークで足した画面は端末が日本語なら日本語、それ以外は英語で出す */
fun ja(japanese: String, english: String): String =
    if (Locale.getDefault().language == "ja") japanese else english

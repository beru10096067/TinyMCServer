package dev.tinymcserver.app.core.util

import android.app.ActivityManager
import android.content.Context

/** 按设备物理内存给出堆大小的默认值与上限 */
object HeapAdvisor {

    fun totalRamMb(ctx: Context): Int {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return 0
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return (info.totalMem / 1048576L).toInt()
    }

    /** 新建实例的默认 Xmx。系统报告的内存总比标称少一些，所以分档线略低于 12 / 8 / 6 GB。 */
    fun defaultXmx(totalMb: Int): Int = when {
        totalMb <= 0 || totalMb >= 10_000 -> 4096
        totalMb >= 7_000 -> 3072
        totalMb >= 5_000 -> 2048
        else -> 1024
    }

    /** 新建实例的默认（视距, 模拟距离） */
    fun defaultDistances(totalMb: Int): Pair<Int, Int> = when {
        totalMb <= 0 || totalMb >= 10_000 -> 8 to 6
        totalMb >= 5_000 -> 6 to 5
        else -> 5 to 4
    }

    /** 可选的最大 Xmx：物理内存的 3/4，按 512 取整；JVM 堆外与系统还要用剩下的部分 */
    fun maxXmx(totalMb: Int): Int =
        if (totalMb <= 0) 16384 else (totalMb * 3 / 4 / 512 * 512).coerceIn(1024, 16384)
}

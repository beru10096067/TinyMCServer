package dev.tinymcserver.app.core.util

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import dev.tinymcserver.app.core.server.DeviceHealth

object DeviceHealthReader {

    /** 系统规定热余量最多每 10 秒读一次，过于频繁会返回 NaN */
    private const val HEADROOM_INTERVAL_MS = 12_000L
    private var headroomAt = 0L
    private var headroom = Float.NaN

    @Synchronized
    fun read(ctx: Context): DeviceHealth {
        val i = runCatching {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return DeviceHealth()
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return DeviceHealth(
            charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
            batteryPercent = if (level < 0 || scale <= 0) 100 else level * 100 / scale,
            batteryTempC = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f,
            thermalHeadroom = readHeadroom(ctx),
        )
    }

    private fun readHeadroom(ctx: Context): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Float.NaN
        val now = System.currentTimeMillis()
        if (now - headroomAt >= HEADROOM_INTERVAL_MS) {
            headroomAt = now
            headroom = runCatching {
                ctx.getSystemService(PowerManager::class.java).getThermalHeadroom(0)
            }.getOrDefault(Float.NaN)
        }
        return headroom
    }
}

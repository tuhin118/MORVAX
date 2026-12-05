package com.tuhin118.morvax.core.system

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.tuhin118.morvax.core.state.DeviceDiagnosticSnapshot

class DeviceDiagnostics(context: Context) {

    private val appContext = context.applicationContext

    fun capture(): DeviceDiagnosticSnapshot {
        val activityManager =
            appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        val hasMemInfo = if (activityManager != null) {
            activityManager.getMemoryInfo(memoryInfo)
            true
        } else {
            false
        }

        val powerManager =
            appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isPowerSave = powerManager?.isPowerSaveMode == true

        val animatorScale = runCatching {
            Settings.Global.getFloat(
                appContext.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f
            )
        }.getOrDefault(1.0f)

        val versionName = readAppVersionName()

        return DeviceDiagnosticSnapshot(
            deviceModel = Build.MODEL.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            packageName = appContext.packageName,
            appVersion = versionName,
            totalRamMb = if (hasMemInfo) memoryInfo.totalMem / (1024L * 1024L) else 0L,
            availableRamMb = if (hasMemInfo) memoryInfo.availMem / (1024L * 1024L) else 0L,
            isPowerSaveMode = isPowerSave,
            isSystemReducedMotion = animatorScale <= 0f
        )
    }

    private fun readAppVersionName(): String {
        return runCatching {
            val pm = appContext.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(appContext.packageName, 0)
            }
            val code = info.longVersionCode
            "${info.versionName ?: "1.0"} ($code)"
        }.getOrDefault("1.0 (1)")
    }
}

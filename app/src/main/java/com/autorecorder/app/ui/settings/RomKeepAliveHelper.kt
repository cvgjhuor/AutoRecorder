package com.autorecorder.app.ui.settings

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

enum class RomVendor {
    SAMSUNG,
    XIAOMI,
    HUAWEI,
    OPPO,
    VIVO,
    OTHER
}

data class KeepAliveHealthStatus(
    val hasRecordAudioPermission: Boolean,
    val hasPostNotificationPermission: Boolean,
    val isIgnoringBatteryOptimizations: Boolean,
    val vendor: RomVendor
)

/**
 * Provides battery-whitelist checks and OEM-specific keep-alive deep links with `try-catch`
 * fallbacks—specifically tailored for Samsung One UI 6.1 (Android 14) Device Care as well as
 * major Chinese ROMs.
 */
object RomKeepAliveHelper {

    fun detectVendor(): RomVendor {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        return when {
            m.contains("samsung") || b.contains("samsung") -> RomVendor.SAMSUNG
            m.contains("xiaomi") || m.contains("redmi") || b.contains("poco") -> RomVendor.XIAOMI
            m.contains("huawei") || m.contains("honor") -> RomVendor.HUAWEI
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") -> RomVendor.OPPO
            m.contains("vivo") || b.contains("iqoo") -> RomVendor.VIVO
            else -> RomVendor.OTHER
        }
    }

    fun inspectHealth(context: Context): KeepAliveHealthStatus {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return KeepAliveHealthStatus(
            hasRecordAudioPermission = hasMic,
            hasPostNotificationPermission = hasNotif,
            isIgnoringBatteryOptimizations = pm.isIgnoringBatteryOptimizations(context.packageName),
            vendor = detectVendor()
        )
    }

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!tryStartActivity(context, intent)) {
            openAppDetailsSettings(context)
        }
    }

    /**
     * Opens Samsung One UI Device Care -> Background usage limits -> "Never sleeping apps"
     * (`activity_type = 2`), falling back gracefully to Samsung Battery settings or App Info.
     */
    fun openSamsungNeverSleepingApps(context: Context) {
        val candidates = listOf(
            Intent().apply {
                action = "com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY"
                setPackage("com.samsung.android.lool")
                putExtra("activity_type", 2) // 0=Sleeping, 1=Deep sleeping, 2=Never sleeping
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent().apply {
                component = ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.battery.ui.BatteryActivity"
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent().apply {
                component = ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm.ui.battery.BatteryActivity"
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        for (intent in candidates) {
            if (tryStartActivity(context, intent)) return
        }
        openAppDetailsSettings(context)
    }

    fun openVendorKeepAliveSettings(context: Context) {
        when (detectVendor()) {
            RomVendor.SAMSUNG -> openSamsungNeverSleepingApps(context)
            RomVendor.XIAOMI -> tryComponents(
                context,
                listOf(
                    "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
                    "com.miui.powerkeeper" to "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                )
            )
            RomVendor.HUAWEI -> tryComponents(
                context,
                listOf(
                    "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    "com.huawei.systemmanager" to "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"
                )
            )
            RomVendor.OPPO -> tryComponents(
                context,
                listOf(
                    "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                    "com.oplus.battery" to "com.oplus.powermanager.fuelgaue.PowerControlActivity"
                )
            )
            RomVendor.VIVO -> tryComponents(
                context,
                listOf(
                    "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                    "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )
            )
            RomVendor.OTHER -> openAppDetailsSettings(context)
        }
    }

    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        tryStartActivity(context, intent)
    }

    private fun tryComponents(context: Context, targets: List<Pair<String, String>>) {
        for ((pkg, cls) in targets) {
            val intent = Intent().apply {
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, intent)) return
        }
        openAppDetailsSettings(context)
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return try {
            context.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }
}

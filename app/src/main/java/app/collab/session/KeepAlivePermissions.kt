package app.collab.session

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.collab.R

enum class KeepAlivePermission(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val hintRes: Int,
) {
    BATTERY("battery", R.string.permission_battery_title, R.string.permission_battery_hint),
    BACKGROUND("background", R.string.permission_background_title, R.string.permission_background_hint),
    NOTIFICATIONS("notifications", R.string.permission_notifications_title, R.string.permission_notifications_hint),
    CAMERA("camera", R.string.permission_camera_title, R.string.permission_camera_hint),
}

/** Status pill state for one row, mirroring Craft's granted / denied / settings tri-state. */
enum class PermissionGrantState(@StringRes val labelRes: Int) {
    GRANTED(R.string.permission_state_on),
    DENIED(R.string.permission_state_off),
    SYSTEM_SETTINGS(R.string.permission_state_settings),
}

/** System status readers and settings deep-links for the background/permission page. */
object KeepAlivePermissions {
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java)
        return power != null && power.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun snapshot(context: Context): Map<KeepAlivePermission, PermissionGrantState> = mapOf(
        KeepAlivePermission.BATTERY to (
            if (isIgnoringBatteryOptimizations(context)) PermissionGrantState.GRANTED else PermissionGrantState.DENIED
            ),
        // OEM autostart / background power switches have no public read API on any brand; always manual.
        KeepAlivePermission.BACKGROUND to PermissionGrantState.SYSTEM_SETTINGS,
        KeepAlivePermission.NOTIFICATIONS to (
            if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                PermissionGrantState.GRANTED
            } else {
                PermissionGrantState.DENIED
            }
            ),
        KeepAlivePermission.CAMERA to (
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                PermissionGrantState.GRANTED
            } else {
                PermissionGrantState.DENIED
            }
            ),
    )

    @SuppressLint("BatteryLife") // Sideloaded companion app (Craft parity), not Play-distributed.
    fun open(
        context: Context,
        permission: KeepAlivePermission,
        activity: Activity?,
        requestRuntimePermission: (String) -> Unit,
        cameraAlreadyRequested: Boolean = false,
    ) {
        val pkg = context.packageName
        val appDetails = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$pkg"),
        )
        when (permission) {
            KeepAlivePermission.BATTERY -> {
                if (!isIgnoringBatteryOptimizations(context)) {
                    val candidates = listOf(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    )
                    if (candidates.any { launch(context, activity, it) }) return
                }
                launch(context, activity, appDetails)
            }

            KeepAlivePermission.BACKGROUND -> {
                // Try OEM autostart/background managers if present, else standard App info everywhere.
                val oemIntents = backgroundComponentSpecs().map { (oemPkg, cls) ->
                    Intent().setClassName(oemPkg, cls)
                }
                (oemIntents + appDetails).any { launch(context, activity, it) }
            }

            KeepAlivePermission.NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && activity != null) {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        requestRuntimePermission(Manifest.permission.POST_NOTIFICATIONS)
                        return
                    }
                }
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
                if (!launch(context, activity, intent)) launch(context, activity, appDetails)
            }

            KeepAlivePermission.CAMERA -> {
                if (!cameraAlreadyRequested &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    requestRuntimePermission(Manifest.permission.CAMERA)
                    return
                }
                launch(context, activity, appDetails)
            }
        }
    }

    /**
     * Ordered OEM autostart/background manager components (package to activity class). Missing or
     * non-exported components are skipped by [launch] and always fall back to standard AOSP
     * `ACTION_APPLICATION_DETAILS_SETTINGS`, which exists on every Android brand.
     */
    internal fun backgroundComponentSpecs(): List<Pair<String, String>> = listOf(
        // Xiaomi / Redmi / POCO (MIUI, HyperOS)
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        // OPPO / realme / OnePlus (ColorOS / OxygenOS, legacy and current package layouts)
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.oplus.safecenter" to "com.oplus.safecenter.startupapp.StartupAppListActivity",
        "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
        // vivo / iQOO
        "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        // Huawei (EMUI) and Honor (MagicOS)
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
    )

    private fun launch(context: Context, activity: Activity?, intent: Intent): Boolean = try {
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

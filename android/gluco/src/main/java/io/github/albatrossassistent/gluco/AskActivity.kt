package io.github.albatrossassistent.gluco

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings

// Opens the page where Gluco gets a permission (notification access, notifications, full-screen alarm, exact alarms, Do not
// disturb, battery, accessibility), for Gluco's own page and for Albatross' settings (only Albatross may start it).
class AskActivity : Activity() {
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val pkg = Uri.parse("package:$packageName")
        try {
            when (intent.getStringExtra("what")) {
                "notifications" -> if (Build.VERSION.SDK_INT >= 33) { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 5); return }
                    else startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                "location" -> { requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 6); return }
                "locationBg" -> if (Build.VERSION.SDK_INT >= 29) { requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 7); return }
                "notifaccess" -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                "fullscreen" -> startActivity(if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg) else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                "overlay" -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))
                "exact" -> startActivity(if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg) else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
                "dnd" -> startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                "battery" -> startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
                "aod", "screenReader" -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                "livechannel" -> startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName).putExtra(Settings.EXTRA_CHANNEL_ID, "glucose_live"))
                "promoted" -> { val tries = listOf("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS", "android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS")
                    if (tries.none { a -> try { startActivity(Intent(a).putExtra(Settings.EXTRA_APP_PACKAGE, packageName).setData(pkg)); true } catch (_: Exception) { false } })
                        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }
                else -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
            }
        } catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) } catch (_: Exception) {} }
        finish()
    }
    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) { finish() }
}

// after a restart: keep ringing, keep the lock-screen value, keep watching for missing readings
class BootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(c: android.content.Context, i: Intent) { io.github.albatrossassistent.app.Glucose.resume(c) }
}

package io.github.albatrossassistent.gluco

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import org.json.JSONObject

/**
 * Turns Android's "Wireless debugging" on or off. Android only lets an app do this with the WRITE_SECURE_SETTINGS permission,
 * which can't be asked for on the phone: it is given once from a PC (adb shell pm grant <this app> android.permission.WRITE_SECURE_SETTINGS).
 * Developer options must be on, and the phone must be on Wi-Fi for Android to switch it on.
 */
internal object AdbWifi {
    const val PERMISSION = "android.permission.WRITE_SECURE_SETTINGS"
    private const val KEY = "adb_wifi_enabled"
    fun allowed(c: Context) = c.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
    fun on(c: Context) = Settings.Global.getInt(c.contentResolver, KEY, 0) == 1
    fun developerOptions(c: Context) = Settings.Global.getInt(c.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

    /** Returns an error text, or null when it worked. */
    fun set(c: Context, enable: Boolean): String? {
        if (!allowed(c)) return "Not allowed yet: on a PC run  adb shell pm grant ${c.packageName} $PERMISSION"
        if (!developerOptions(c)) return "Turn on Developer options first (Settings → About phone → tap Build number 7 times)"
        return try {
            Settings.Global.putInt(c.contentResolver, KEY, if (enable) 1 else 0)
            if (on(c) == enable) null else "Android didn't switch it (is the phone on Wi-Fi?)"
        } catch (e: SecurityException) { "Android refused: " + (e.message ?: "") }
    }
    fun state(c: Context) = JSONObject().put("allowed", allowed(c)).put("on", on(c)).put("developer", developerOptions(c))
        .put("grant", "adb shell pm grant ${c.packageName} $PERMISSION")
}

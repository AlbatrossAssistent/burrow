package io.github.albatrossassistent.gluco

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build

/**
 * Where the phone is, for alarms that only ring at (or away from) a place. Uses the newest position Android already has, and
 * asks for a fresh one now and then; nothing leaves the phone. Without location access the place rule counts as met.
 */
internal object Places {
    private const val FRESH = 15 * 60_000L
    @Volatile private var asked = 0L

    fun allowed(c: Context) = c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    fun background(c: Context) = Build.VERSION.SDK_INT < 29 || c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    @Suppress("MissingPermission")
    private fun newest(c: Context): Location? {
        if (!allowed(c)) return null
        val lm = c.getSystemService(LocationManager::class.java) ?: return null
        return lm.allProviders.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
    }

    @Suppress("MissingPermission")
    private fun refresh(c: Context) {
        val now = System.currentTimeMillis()
        if (!allowed(c) || Build.VERSION.SDK_INT < 30 || now - asked < 5 * 60_000L) return
        asked = now
        val lm = c.getSystemService(LocationManager::class.java) ?: return
        val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .firstOrNull { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) } ?: return
        runCatching { lm.getCurrentLocation(provider, null, c.mainExecutor) { } }
    }

    /** latitude, longitude, accuracy in metres; null when not known in the last 15 minutes */
    fun here(c: Context): DoubleArray? {
        val l = newest(c)
        if (l == null || System.currentTimeMillis() - l.time > FRESH / 3) refresh(c)
        if (l == null || System.currentTimeMillis() - l.time > FRESH) return null
        return doubleArrayOf(l.latitude, l.longitude, l.accuracy.toDouble())
    }

    /** for "Use where I am now": the newest position even if older, with its age */
    fun json(c: Context): org.json.JSONObject {
        refresh(c)
        val l = newest(c)
        return org.json.JSONObject().put("allowed", allowed(c)).put("background", background(c))
            .put("lat", l?.latitude ?: org.json.JSONObject.NULL).put("lon", l?.longitude ?: org.json.JSONObject.NULL)
            .put("acc", l?.accuracy?.toDouble() ?: org.json.JSONObject.NULL).put("at", l?.time ?: 0)
    }
}

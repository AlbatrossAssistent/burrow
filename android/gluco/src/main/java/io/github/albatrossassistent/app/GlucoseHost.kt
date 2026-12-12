package io.github.albatrossassistent.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.github.albatrossassistent.gluco.GlucoAod
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// Albatross Gluco's side of the shared diabetes alarm engine (android/glucose): here the engine always runs, readings go to the
// always-on display (GlucoAod) and to the PC (the phone link Albatross handed over, so the Windows app can show them).
object GlucoseHost {
    const val notificationOnlyHigh = true
    fun observeNotification(c: Context, pkg: String, postedAt: Long, rows: () -> List<String>) =
        io.github.albatrossassistent.gluco.CamapsScreen.observeNotification(c, pkg, postedAt, rows)
    fun active(c: Context) = true
    fun camaps(c: Context, key: String): Double? = io.github.albatrossassistent.gluco.CamapsScreen.current(c, key)
    fun predict(c: Context, minutes: Int): Double? = io.github.albatrossassistent.gluco.Forecast.at(c, minutes)
    fun where(c: Context): DoubleArray? = io.github.albatrossassistent.gluco.Places.here(c)
    fun reading(c: Context, at: Long, v: Int) = io.github.albatrossassistent.gluco.GlucoHistory.add(c, at, v)
    fun openIntent(c: Context): Intent = Intent().setClassName(c, "io.github.albatrossassistent.gluco.MainActivity")

    fun note(c: Context, title: String, text: String, id: Int) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("gluco_info") == null) nm.createNotificationChannel(NotificationChannel("gluco_info", "Messages", NotificationManager.IMPORTANCE_DEFAULT))
        val n = NotificationCompat.Builder(c, "gluco_info").setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(c, 3, openIntent(c), PendingIntent.FLAG_IMMUTABLE)).build()
        try { NotificationManagerCompat.from(c).notify(id, n) } catch (_: SecurityException) {}
    }

    fun changed(c: Context, preview: Boolean = false) {
        if (preview) GlucoAod.preview() else GlucoAod.update()
        push(c)
    }

    fun extra(c: Context): JSONObject = JSONObject().put("app", "gluco").put("aodEnabled", GlucoAod.enabled(c)).put("aodRunning", GlucoAod.running())

    // what Gluco is allowed to do, for its own page and Albatross' settings
    fun perms(c: Context): JSONObject {
        val nm = c.getSystemService(NotificationManager::class.java)
        return JSONObject()
            .put("notifaccess", GlucoseListener.allowed(c))
            .put("notifications", (Build.VERSION.SDK_INT < 33 || c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) && nm.areNotificationsEnabled())
            .put("fullscreen", Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent())
            .put("overlay", android.provider.Settings.canDrawOverlays(c))
            .put("exact", Glucose.canExact(c))
            .put("dnd", nm.isNotificationPolicyAccessGranted)
            .put("battery", c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName))
            .put("aod", GlucoAod.enabled(c))
    }

    // The mailbox on the Albatross server (server.js /box), so the website shows the reading while the PC is off: the newest reading
    // and the last 3 hours, encrypted (AES-GCM) with a key made from the PC's secret link; the mailbox's name is a hash of the link,
    // so the server can't read it (public/glucobox.js decrypts it on the website).
    private fun box(hook: String, plain: String) {
        val m = Regex("^(https://[^/]+)/hook/(.+?)/*$").find(hook) ?: return
        val origin = m.groupValues[1]; val s = m.groupValues[2]
        val sha = { t: String -> java.security.MessageDigest.getInstance("SHA-256").digest(t.toByteArray()) }
        val id = sha("albatross-gluco-box-id:$s").joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(40)
        val iv = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val ci = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        ci.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(sha("albatross-gluco-box-key:$s"), "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
        val ct = ci.doFinal(plain.toByteArray())
        val b64 = { b: ByteArray -> android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP) }
        val conn = URL("$origin/box/$id").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"; conn.doOutput = true; conn.connectTimeout = 15000; conn.readTimeout = 20000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(JSONObject().put("data", b64(iv) + "." + b64(ct)).toString().toByteArray()) }
        conn.responseCode; conn.disconnect()
    }
    // each new reading to the PC, through the phone link (POST <hook>/glucose; host/shortcuts.js); the value stays in the body
    @Volatile private var pushedAt = 0L
    fun pushNow(c: Context) { pushedAt = 0; push(c) }
    private fun push(c: Context) {
        val p = Glucose.prefs(c); val hook = p.getString("hook", "") ?: ""
        val at = p.getLong("lastAt", 0)
        if (!hook.startsWith("https://") || !p.contains("last") || at == pushedAt || !Glucose.on(c)) return
        pushedAt = at
        val v = p.getInt("last", 0)
        val body = JSONObject().put("v", v).put("at", at).put("arrow", GlucoseLive.trend(Glucose.readings(c)))
            .put("low", Glucose.UNDER).put("high", Glucose.HIGH).put("urgent", Glucose.URGENT).put("unit", Glucose.unit(c)).toString()
        val now = System.currentTimeMillis()
        val boxed = JSONObject(body).put("hist", org.json.JSONArray(Glucose.readings(c).filter { now - it.first < 3 * 3600_000L }.map { org.json.JSONArray().put(it.first).put(it.second) })).toString()
        Thread { try { box(hook, boxed) } catch (_: Exception) {} }.start()
        Thread {
            try {
                val conn = URL("$hook/glucose").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true; conn.connectTimeout = 15000; conn.readTimeout = 20000
                conn.setRequestProperty("Content-Type", "application/json")
                val payload = JSONObject(body)
                val observations by lazy { io.github.albatrossassistent.gluco.CamapsScreen.state(c) }
                if (p.getString("screenShareHook", "") == hook)
                    payload.put("screenReadings", observations.getJSONObject("readings"))
                if (p.getString("notificationShareHook", "") == hook)
                    payload.put("notificationReadings", observations.getJSONObject("notificationReadings"))
                conn.outputStream.use { it.write(payload.toString().toByteArray()) }
                val code = conn.responseCode
                if (code in 200..299) Glucose.prefs(c).edit().putLong("pcAt", System.currentTimeMillis()).putString("pcErr", "").apply()
                else Glucose.prefs(c).edit().putString("pcErr", if (code == 403) "The PC refused it: scan the code again (new links were made)" else if (code == 504 || code == 502 || code == 404) "Your PC is off or Albatross isn't running on it" else "The PC answered $code").apply()
            } catch (e: Exception) { pushedAt = 0; Glucose.prefs(c).edit().putString("pcErr", "No connection: " + (e.message ?: "")).apply() }
        }.start()
    }
}

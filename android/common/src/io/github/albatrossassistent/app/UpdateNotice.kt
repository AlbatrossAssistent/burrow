package io.github.albatrossassistent.app

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.pm.PackageManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// "Update ready" notifications, for Albatross and Albatross Gluco alike: about every 30 minutes while the device is awake
// each app looks at its own version file (version.json or gluco.json) and, once per new version, says so. A tap (or "Update now")
// opens the app and starts the update at once (EXTRA: MainActivity of each app); Android then asks to confirm it. Albatross's "Skip this version" and "check automatically: off" are respected.
object UpdateNotice {
    private const val BASE = "https://github.com/AlbatrossAssistent/AlbatrossAssistent.github.io/releases/download/android-app/"
    private const val CH = "app_updates"; private const val NOTE = 7801
    private const val EVERY = 30 * 60_000L
    const val EXTRA = "io.github.albatrossassistent.UPDATE_NOW"

    // which app this is: Albatross (version.json) or Albatross Gluco (gluco.json)
    private fun extra(c: Context) = c.packageName.substringAfterLast(".").takeIf { it == "gluco" }
    private fun gluco(c: Context) = extra(c) != null
    private fun prefs(c: Context) = c.getSharedPreferences("updatenotice", Context.MODE_PRIVATE)
    private fun own(c: Context): Long = try {
        val p = c.packageManager.getPackageInfo(c.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
    } catch (_: Exception) { 0 }
    private fun pi(c: Context, flags: Int) = PendingIntent.getBroadcast(c, NOTE, Intent(c, UpdateCheckReceiver::class.java).setPackage(c.packageName), flags or PendingIntent.FLAG_IMMUTABLE)

    // A persisted network job can run even if the app has not been opened since a reboot.
    fun start(c: Context) {
        try {
            if (prefs(c).getLong("code", 0) in 1..own(c)) clear(c)        // updated since the note: it's done
            val jobs = c.getSystemService(JobScheduler::class.java)
            if (jobs.getPendingJob(NOTE) == null) {
                val job = JobInfo.Builder(NOTE, ComponentName(c, UpdateCheckJob::class.java))
                    .setPeriodic(EVERY).setPersisted(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build()
                if (jobs.schedule(job) != JobScheduler.RESULT_SUCCESS) return
            }
            pi(c, PendingIntent.FLAG_NO_CREATE)?.let { alarm ->
                c.getSystemService(AlarmManager::class.java).cancel(alarm)
                alarm.cancel()
            }
        } catch (_: Exception) {}
    }
    fun clear(c: Context) { NotificationManagerCompat.from(c).cancel(NOTE); prefs(c).edit().remove("code").apply() }

    private var lastForegroundCheck = -EVERY
    fun visible(a: Activity) {
        start(a)
        if (!gluco(a) && !a.getSharedPreferences("updates", Context.MODE_PRIVATE).getBoolean("auto", true)) return
        if (Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            if (!prefs(a).getBoolean("askedNotifications", false)) {
                prefs(a).edit().putBoolean("askedNotifications", true).apply()
                a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTE)
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastForegroundCheck < 5 * 60_000L) return
        lastForegroundCheck = now
        val c = a.applicationContext
        Thread { try { check(c) } catch (_: Exception) {} }.start()
    }

    @Synchronized fun check(c: Context) {
        val up = c.getSharedPreferences("updates", Context.MODE_PRIVATE)       // Albatross's own update settings
        if (!gluco(c) && !up.getBoolean("auto", true)) return
        val nm = c.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(CH)?.importance == NotificationManager.IMPORTANCE_NONE) {
            prefs(c).edit().remove("code").apply()
            return
        }
        var u = URL(BASE + (extra(c)?.let { "$it.json" } ?: "version.json")); var h: HttpURLConnection? = null
        for (i in 0 until 5) {
            val x = u.openConnection() as HttpURLConnection
            x.instanceFollowRedirects = false; x.connectTimeout = 15000; x.readTimeout = 20000; x.setRequestProperty("User-Agent", "AlbatrossAndroid")
            if (x.responseCode in 300..399) { u = URL(u, x.getHeaderField("Location")); x.disconnect() } else { h = x; break }
        }
        val conn = h ?: return; if (conn.responseCode != 200) { conn.disconnect(); return }
        val j = try { JSONObject(conn.inputStream.bufferedReader().use { it.readText() }) } finally { conn.disconnect() }
        val code = j.optLong("code"); val name = j.optString("name"); val important = j.optBoolean("important")
        if (code <= own(c)) { clear(c); return }
        if (!important && up.getString("skip", "") == name) return
        if (prefs(c).getLong("code", 0) == code) return                         // already said
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(NotificationChannel(CH, "Updates", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "When a new version is ready" })
        val app = when (extra(c)) { "gluco" -> "Albatross Gluco"; else -> "Albatross" }
        val open = c.packageManager.getLaunchIntentForPackage(c.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)?.putExtra(EXTRA, true) ?: return
        val go = PendingIntent.getActivity(c, NOTE, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(c, CH).setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (important) "Important update for $app" else "$app $name is ready")
            .setContentText(if (important) "Version $name changes how the app keeps you safe. Tap to update." else "Tap to update.")
            .setAutoCancel(true).setContentIntent(go).addAction(0, "Update now", go).build()
        try { NotificationManagerCompat.from(c).notify(NOTE, n); prefs(c).edit().putLong("code", code).apply() } catch (_: SecurityException) {}
    }
}

class UpdateCheckJob : JobService() {
    private var active: JobParameters? = null
    override fun onStartJob(params: JobParameters): Boolean {
        active = params
        Thread {
            val retry = try { UpdateNotice.check(applicationContext); false } catch (_: Exception) { true }
            android.os.Handler(mainLooper).post {
                if (active === params) { active = null; jobFinished(params, retry) }
            }
        }.start()
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { active = null; return true }
}

class UpdateCheckReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val done = goAsync()
        Thread { try { UpdateNotice.check(c) } catch (_: Exception) {} finally { done.finish() } }.start()
    }
}

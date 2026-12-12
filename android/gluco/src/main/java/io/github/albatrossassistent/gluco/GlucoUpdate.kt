package io.github.albatrossassistent.gluco

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// Albatross Gluco updates itself (it doesn't need Albatross for that): gluco.json and gluco.apk sit next to Albatross's download.
object GlucoUpdate {
    private const val BASE = "https://github.com/AlbatrossAssistent/AlbatrossAssistent.github.io/releases/download/android-app/"
    @Volatile var state = ""; @Volatile var note = ""; @Volatile var latest = ""; @Volatile var progress = -1
    @Volatile private var stateAt = 0L
    // "" idle · downloading · installing (Android's confirm window is up) · ready (downloaded, not installed: cancelled or never confirmed) · error
    private fun set(s: String, n: String = note) { state = s; note = n; stateAt = System.currentTimeMillis() }
    @Volatile private var checkedAt = 0L; @Volatile private var busy = false

    private fun code(c: Context) = try { c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode } catch (_: Exception) { 0L }
    private fun get(url: String): HttpURLConnection {
        var u = url
        repeat(6) {
            val conn = URL(u).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false; conn.connectTimeout = 15000; conn.readTimeout = 30000
            if (conn.responseCode in 300..399) { u = conn.getHeaderField("Location") ?: throw Exception("Bad redirect"); conn.disconnect() } else return conn
        }
        throw Exception("Too many redirects")
    }

    // on opening the app: at most every 15 minutes
    fun check(c: Context, force: Boolean = false) {
        if (busy || (!force && System.currentTimeMillis() - checkedAt < 15 * 60_000L)) return
        busy = true
        Thread {
            try {
                val j = JSONObject(get(BASE + "gluco.json").inputStream.bufferedReader().use { it.readText() })
                latest = if (j.optLong("code") > code(c)) j.optString("name") else ""
                checkedAt = System.currentTimeMillis(); if (state == "error") { state = ""; note = "" }
            } catch (e: Exception) { if (force) { state = "error"; note = "Couldn't look for updates: " + (e.message ?: "no connection") } }
            busy = false
        }.start()
    }

    fun json(c: Context): JSONObject {
        // the confirm window can vanish without a word (closed with a tap beside it): never stay "installing" for ever
        if (state == "installing" && System.currentTimeMillis() - stateAt > 45_000L) set("ready", "Not confirmed. Tap Install to try again.")
        if (state == "" && latest.isNotEmpty() && cached(c)) set("ready", note)
        return json2(c)
    }
    private fun json2(c: Context): JSONObject = JSONObject().put("current", try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Exception) { "" })
        .put("latest", latest).put("state", state).put("note", note).put("progress", progress).put("cached", cached(c))

    /** The downloaded file, if it is newer than the app: a cancelled install can be repeated without downloading again. */
    private fun cached(c: Context): Boolean {
        val f = apk(c)
        if (!f.exists()) return false
        val info = try { c.packageManager.getPackageArchiveInfo(f.path, 0) } catch (_: Exception) { null }
        if (info == null || info.longVersionCode <= code(c)) { f.delete(); return false }
        return true
    }

    fun install(a: Activity) {
        if (!a.packageManager.canRequestPackageInstalls()) {
            note = "Allow Albatross Gluco to install updates, then tap Update again."
            try { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}"))) } catch (_: Exception) {}
            return
        }
        if (busy) return
        busy = true; set("downloading", ""); progress = 0
        val app = a.applicationContext
        Thread {
            try {
                // an earlier, unfinished install must not block this one
                try { app.packageManager.packageInstaller.mySessions.forEach { app.packageManager.packageInstaller.abandonSession(it.sessionId) } } catch (_: Exception) {}
                val f = apk(app).also { it.parentFile?.mkdirs() }
                if (!cached(app)) {
                    val conn = get(BASE + "gluco.apk"); val total = conn.contentLengthLong
                    val part = File(f.parentFile, "gluco.apk.part")
                    conn.inputStream.use { inp -> part.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024); var got = 0L
                        while (true) { val n = inp.read(buf); if (n < 0) break; out.write(buf, 0, n); got += n; progress = if (total > 0) (got * 100 / total).toInt() else -1 }
                    } }
                    f.delete(); part.renameTo(f)
                }
                set("installing", "Confirm it in Android's window.")
                commitApk(app, f)     // the file stays until it is in: a cancelled confirm window can be repeated with one tap
            } catch (e: Exception) { set("error", e.message ?: "The update failed") }
            busy = false
        }.start()
    }
    fun commitApk(c: Context, f: File) {
        appCtx = c.applicationContext
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("gluco.apk", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(c, id, Intent(c, UpdateReceiver::class.java).setPackage(c.packageName), flags).intentSender)
        }
    }
    fun apk(c: Context) = File(File(c.cacheDir, "update"), "gluco.apk")
    fun cancelled() = set("ready", "Cancelled. Tap Install to try again.")
    fun done() { apk(appCtx ?: return).delete(); set(""); latest = "" }
    @Volatile var appCtx: Context? = null
    fun failed(msg: String) = set("error", msg)
    fun asking() = set("installing", "Confirm it in Android's window.")
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        GlucoUpdate.appCtx = c.applicationContext
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                GlucoUpdate.asking()
                try { c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { GlucoUpdate.cancelled() }
            }
            PackageInstaller.STATUS_SUCCESS -> GlucoUpdate.done()
            PackageInstaller.STATUS_FAILURE_ABORTED -> GlucoUpdate.cancelled()      // the file stays: one tap installs it again
            else -> GlucoUpdate.failed(i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Android didn't install the update")
        }
    }
}

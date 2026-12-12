package io.github.albatrossassistent.gluco

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import io.github.albatrossassistent.app.Glucose
import io.github.albatrossassistent.app.GlucoseHost
import io.github.albatrossassistent.app.GlucoseLive
import org.json.JSONObject

// How Albatross mirrors Gluco: it reads the state and changes settings through call() on this provider. Only apps signed with
// the same key get in (the GLUCO signature permission in the manifest). No tables: call() only.
class GlucoProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val c = context!!
        val out = Bundle()
        when (method) {
            "state" -> out.putString("json", Gluco.state(c).toString())
            "live" -> out.putString("json", GlucoseLive.status(c).toString())
            "set" -> { try { Glucose.set(c, JSONObject(arg ?: "{}")); Glucose.resume(c) } catch (_: Exception) {}; out.putString("json", Gluco.state(c).toString()) }
            "test" -> Glucose.test(c)
            "testLow" -> Glucose.test(c, low = true)
            "stop" -> Glucose.stop(c)
        }
        return out
    }
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

// everything about Gluco in one JSON: the engine's state, what it may do, the lock-screen notification, the always-on number
object Gluco {
    fun state(c: android.content.Context): JSONObject = Glucose.state(c).put("perms", GlucoseHost.perms(c)).put("lock", GlucoseLive.status(c))
        .put("forecast", Forecast.json(c) ?: JSONObject.NULL).put("forecastSet", Forecast.settings(c))
        .put("location", JSONObject().put("allowed", Places.allowed(c)).put("background", Places.background(c)))
        .put("screenShare", Glucose.prefs(c).let { p -> val hook = p.getString("hook", ""); !hook.isNullOrEmpty() && p.getString("screenShareHook", "") == hook })
        .put("notificationShare", Glucose.prefs(c).let { p -> val hook = p.getString("hook", ""); !hook.isNullOrEmpty() && p.getString("notificationShareHook", "") == hook })
        .put("camapsScreen", CamapsScreen.state(c))
        .put("app", "gluco").put("version", try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Exception) { "" })
}

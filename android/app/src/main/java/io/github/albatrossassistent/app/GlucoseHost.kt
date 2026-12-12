package io.github.albatrossassistent.app

import android.content.Context
import android.content.Intent
import org.json.JSONObject

// Albatross's side of the shared diabetes alarm engine (android/glucose). Albatross Gluco runs the alarm; this copy only keeps
// watching until Gluco reads CamAPS FX itself (it was here first), so the alarm never has a gap while Gluco is being set up.
object GlucoseHost {
    const val notificationOnlyHigh = false
    // The standalone Gluco app owns the on-phone therapy observations.
    fun observeNotification(c: Context, pkg: String, postedAt: Long, rows: () -> List<String>): Map<String, Double> = emptyMap()
    fun active(c: Context) = !GlucoLink.ready(c)
    // values from CamAPS FX's own screens: only Albatross Gluco reads them
    fun camaps(c: Context, key: String): Double? = null
    fun predict(c: Context, minutes: Int): Double? = null
    fun where(c: Context): DoubleArray? = null
    fun reading(c: Context, at: Long, v: Int) {}
    fun openIntent(c: Context): Intent = Intent(c, MainActivity::class.java)
    fun note(c: Context, title: String, text: String, id: Int) = Actions.notify(c, title, text, id)
    fun changed(c: Context, preview: Boolean = false) {}
    fun extra(c: Context): JSONObject = JSONObject().put("app", "albatross")
}

package io.github.albatrossassistent.gluco

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import io.github.albatrossassistent.app.Glucose
import io.github.albatrossassistent.app.GlucoseHost
import org.json.JSONObject

// Albatross Gluco's screen: a page inside the app (assets/gluco.html, the Albatross glass look) with the current value, the
// alarm, the always-on display and its options, the lock-screen value, units, permissions and the connection to Albatross.
// It loads nothing from the internet; the page talks to the app through window.Gluco.
class MainActivity : Activity() {
    override fun onKeyDown(code: Int, event: android.view.KeyEvent): Boolean {
        if ((code == android.view.KeyEvent.KEYCODE_VOLUME_UP || code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) &&
            event.repeatCount == 0 && Glucose.volumeShortcut(this, code == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return true
        }
        return super.onKeyDown(code, event)
    }

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        io.github.albatrossassistent.app.UpdateNotice.start(this)    // "update ready" notifications
        // black or white only, as the phone is set (dark or light)
        val light = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) != android.content.res.Configuration.UI_MODE_NIGHT_YES
        val bg = if (light) Color.WHITE else Color.BLACK
        window.statusBarColor = bg; window.navigationBarColor = bg
        if (light) window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or (if (Build.VERSION.SDK_INT >= 26) android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
        web = WebView(this).apply { setBackgroundColor(bg) }
        val frame = FrameLayout(this).apply { setBackgroundColor(bg) }
        frame.addView(web, FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)
        if (Build.VERSION.SDK_INT >= 30) frame.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom); android.view.WindowInsets.CONSUMED
        }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true          // the page remembers which sections are folded
        web.settings.allowFileAccess = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = true      // stays on its own page
        }
        web.addJavascriptInterface(Bridge(), "Gluco")
        web.loadUrl("file:///android_asset/gluco.html?theme=" + if (light) "light" else "dark")
        updateNow(intent)
    }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); updateNow(i) }
    // "Update now" / a tap on the "update ready" notification: the download starts at once, then Android asks to confirm
    private fun updateNow(i: Intent?) {
        if (i?.getBooleanExtra(io.github.albatrossassistent.app.UpdateNotice.EXTRA, false) != true) return
        i.removeExtra(io.github.albatrossassistent.app.UpdateNotice.EXTRA); io.github.albatrossassistent.app.UpdateNotice.clear(this); GlucoUpdate.install(this)
    }
    override fun onResume() { super.onResume(); io.github.albatrossassistent.app.UpdateNotice.visible(this); Glucose.resume(this); GlucoUpdate.check(this); if (::web.isInitialized) web.evaluateJavascript("window.paint&&paint()", null) }

    private fun say(t: String) { runOnUiThread { android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_SHORT).show(); web.evaluateJavascript("window.paint&&paint()", null) } }

    inner class Bridge {
        private val c get() = this@MainActivity
        @JavascriptInterface fun state(): String = Gluco.state(c).put("update", GlucoUpdate.json(c))
            .put("albatross", try { c.packageManager.getPackageInfo("io.github.albatrossassistent.app", 0); true } catch (_: Exception) { false }).toString()
        @JavascriptInterface fun set(json: String) { try { Glucose.set(c, JSONObject(json)); Glucose.resume(c) } catch (_: Exception) {} }
        @JavascriptInterface fun ask(what: String) { runOnUiThread { startActivity(Intent(c, AskActivity::class.java).putExtra("what", what)) } }
        @JavascriptInterface fun test(low: Boolean) { Glucose.test(c, low) }
        @JavascriptInterface fun stop() { Glucose.stop(c) }
        @JavascriptInterface fun preview() { GlucoseHost.changed(c, preview = true) }
        @JavascriptInterface fun captureChart() { runOnUiThread { CamapsScreen.arm(); web.evaluateJavascript("paint()", null) } }
        @JavascriptInterface fun chartImage() = CamapsScreen.preview()
        @JavascriptInterface fun camapsCompanion(on: Boolean) { CamapsScreen.companion(c, on) }
        // phone to phone (CamapsPeer): the spare phone shows a QR code and 16 digits; the patient's phone scans and types them
        @JavascriptInterface fun peerScan() { runOnUiThread {
            try {
                com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(c).startScan()
                    .addOnSuccessListener { b -> if (CamapsPeer.scanned(c, b.rawValue ?: "")) { say("Scanned. Now type the 16 digits"); web.evaluateJavascript("paint()", null) } else say("That isn't the code from the spare phone") }
                    .addOnFailureListener { say("Couldn't scan: " + (it.message ?: "")) }
            } catch (e: Exception) { say("Couldn't scan: " + (e.message ?: "")) }
        } }
        @JavascriptInterface fun peerCode(digits: String) { Thread {
            val err = CamapsPeer.finish(c, digits)
            runOnUiThread { say(err ?: "Connected to the spare phone"); web.evaluateJavascript("paint()", null) }
        }.start() }
        // wake the spare phone: its screen turns on and CamAPS opens (if it isn't locked with a PIN)
        @JavascriptInterface fun peerWake() { Thread {
            val msg = try { when (CamapsPeer.sendNow(c, "wake")) { "opened" -> "The spare phone opened CamAPS"; "locked" -> "The spare phone is locked: unlock it once, then it starts by itself"; else -> "The spare phone got it" } }
                catch (e: Exception) { CamapsPeer.failed(c, e); "Couldn't reach the spare phone: " + (e.message ?: "") }
            say(msg)
        }.start() }
        // the full-screen graph: readings between two times (up to 14 days back)
        @JavascriptInterface fun history(from: Double, to: Double): String =
            org.json.JSONArray(GlucoHistory.read(c, from.toLong(), to.toLong()).map { org.json.JSONArray().put(it.first).put(it.second) }).toString()
        // "Use where I am now" for an alarm that depends on the place
        @JavascriptInterface fun here(): String = Places.json(c).toString()
        // shows an alarm screen as designed (not saved yet), without sound
        @JavascriptInterface fun previewLook(key: String, look: String) { runOnUiThread {
            startActivity(Intent(c, io.github.albatrossassistent.app.AlarmActivity::class.java).putExtra("preview", true).putExtra("key", key).putExtra("look", look)
                .putExtra("low", key == "low" || key == "urgent").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } }
        @JavascriptInterface fun forecastSet(isf: Double, cr: Double) { Forecast.set(c, isf, cr) }
        @JavascriptInterface fun peerForget() { CamapsPeer.forget(c); runOnUiThread { web.evaluateJavascript("paint()", null) } }
        @JavascriptInterface fun peerRenew() { CamapsPeer.renew(c); runOnUiThread { web.evaluateJavascript("paint()", null) } }
        @JavascriptInterface fun adbWifi(on: Boolean) { val err = AdbWifi.set(c, on); runOnUiThread { if (err != null) say(err); web.evaluateJavascript("paint()", null) } }
        @JavascriptInterface fun camapsSignal(on: Boolean) { CamapsScreen.signal(c, on) }
        @JavascriptInterface fun camapsBlackout(on: Boolean) { CamapsScreen.blackout(c, on) }
        @JavascriptInterface fun clearChart() { runOnUiThread { CamapsScreen.clearChart(); web.evaluateJavascript("paint()", null) } }
        @JavascriptInterface fun shareScreen(on: Boolean) {
            setObservationSharing("screenShareHook", on)
        }
        @JavascriptInterface fun shareNotifications(on: Boolean) {
            setObservationSharing("notificationShareHook", on)
        }
        private fun setObservationSharing(key: String, on: Boolean) {
            val p = Glucose.prefs(c)
            p.edit().putString(key, if (on) p.getString("hook", "") else "").apply()
            GlucoseHost.pushNow(c)
        }
        // the PC: scan the code Albatross shows on the PC (Shortcuts → Albatross Gluco); it holds that PC's link
        @JavascriptInterface fun scanPc() { runOnUiThread {
            try {
                com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(c).startScan()
                    .addOnSuccessListener { b ->
                        val raw = (b.rawValue ?: "").trim(); val hook = raw.removePrefix("albatross-gluco:")
                        if (raw.startsWith("albatross-gluco:") && Regex("^https://[^/]+/hook/[A-Za-z0-9-]+/[A-Za-z0-9_-]{20,}$").matches(hook)) {
                            Glucose.set(c, JSONObject().put("hook", hook)); GlucoseHost.pushNow(c); say("Connected to your PC")
                        } else say("That isn't the Albatross Gluco code from the PC")
                    }
                    .addOnFailureListener { say("Couldn't scan: " + (it.message ?: "")) }
            } catch (e: Exception) { say("Couldn't scan: " + (e.message ?: "")) }
        } }
        @JavascriptInterface fun disconnectPc() { Glucose.prefs(c).edit().remove("screenShareHook").remove("notificationShareHook").apply(); Glucose.set(c, JSONObject().put("hook", "")); }
        @JavascriptInterface fun update() { runOnUiThread { GlucoUpdate.install(c) } }
        @JavascriptInterface fun checkUpdate() { GlucoUpdate.check(c, force = true) }
        @JavascriptInterface fun albatross() { runOnUiThread { packageManager.getLaunchIntentForPackage("io.github.albatrossassistent.app")?.let { startActivity(it) } } }
    }
}

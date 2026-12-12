package io.github.albatrossassistent.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedDispatcher
import org.json.JSONObject

// The Albatross website in a window of its own. The page talks to the phone through window.AlbatrossAndroid (Bridge below): it
// hands over the places, rules and lists (Engine keeps them and works with them in the background), and asks for permissions.
class MainActivity : Activity() {
    companion object {
        const val SITE = "https://albatrossassistent.github.io/public/"
        private const val HOST = "albatrossassistent.github.io"
    }
    private lateinit var web: WebView
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var geoAsk: Pair<String, GeolocationPermissions.Callback>? = null
    private var mediaAsk: PermissionRequest? = null
    private fun grantMedia(r: PermissionRequest) {
        val ok = r.resources.filter {
            (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) ||
            (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        }
        if (ok.isEmpty()) r.deny() else r.grant(ok.toTypedArray())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        UpdateNotice.start(this)    // "update ready" notifications
        web = WebView(this)
        // the WebView sits in a frame: padding on the WebView itself moves where taps land but not what is drawn,
        // so the buttons at the top missed. The frame takes the padding and the WebView fills what is left.
        val frame = android.widget.FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        frame.addView(web, android.widget.FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)
        // Android 15 draws apps behind the status bar, the navigation bar and the keyboard: keep the page clear of them
        if (Build.VERSION.SDK_INT >= 30) frame.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); android.view.WindowInsets.CONSUMED
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setGeolocationEnabled(true)
            userAgentString = "$userAgentString AlbatrossAndroid/${BuildConfigLite.version(this@MainActivity)}"
        }
        web.addJavascriptInterface(Bridge(), "AlbatrossAndroid")
        web.webViewClient = object : WebViewClient() {
            // the Albatross pages stay in here; anything else (a link in a chat) opens in the browser
            override fun onPageFinished(view: WebView, url: String) { deliverSignin() }
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url
                if (u.host == HOST || u.host == "127.0.0.1" || u.host == "localhost") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                if (hasLocation()) callback.invoke(origin, true, false)
                else { geoAsk = origin to callback; requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1) }
            }
            // the microphone and the camera (QR codes, AI games): Android asks first, then the page gets them
            override fun onPermissionRequest(request: PermissionRequest) {
                if (Uri.parse(request.origin.toString()).host != HOST) return request.deny()
                val need = mutableListOf<String>()
                if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
                if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.CAMERA)
                if (need.isNotEmpty()) { mediaAsk?.deny(); mediaAsk = request; requestPermissions(need.toTypedArray(), 2); return }
                grantMedia(request)
            }
            // the pages' full-screen buttons (remote desktop, video, games): a WebView only goes full screen when the app shows it
            override fun onShowCustomView(view: android.view.View, cb: CustomViewCallback) {
                if (fullView != null) { cb.onCustomViewHidden(); return }
                fullView = view; fullCb = cb
                (window.decorView as android.widget.FrameLayout).addView(view, android.widget.FrameLayout.LayoutParams(-1, -1))
                bars(false)
            }
            override fun onHideCustomView() { leaveFull() }
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null); fileCb = cb
                return try { startActivityForResult(params.createIntent(), 9); true } catch (_: Exception) { fileCb = null; false }
            }
        }
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { if (fullView != null) leaveFull() else if (web.canGoBack()) web.goBack() else finish() }
        web.loadUrl(intent?.getStringExtra("url") ?: SITE)
        signinBack(intent)
        updateNow(intent)
        Engine.start(this)
    }

    private var fullView: android.view.View? = null
    private var fullCb: WebChromeClient.CustomViewCallback? = null
    private fun leaveFull() {
        val v = fullView ?: return; fullView = null
        (window.decorView as android.widget.FrameLayout).removeView(v)
        bars(true); fullCb?.onCustomViewHidden(); fullCb = null
    }
    // the status and navigation bars: hidden in full screen (a swipe from the edge shows them for a moment)
    private fun bars(show: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.let { c ->
            if (show) c.show(android.view.WindowInsets.Type.systemBars())
            else { c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; c.hide(android.view.WindowInsets.Type.systemBars()) }
        } else @Suppress("DEPRECATION") { window.decorView.systemUiVisibility = if (show) 0 else (android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (fullView != null) { leaveFull(); return }; if (web.canGoBack()) web.goBack() else @Suppress("DEPRECATION") super.onBackPressed() }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); intent.getStringExtra("url")?.let { web.loadUrl(it) }; signinBack(intent); updateNow(intent) }
    // "Update now" / a tap on the "update ready" notification: the download starts at once, then Android asks to confirm
    private fun updateNow(i: Intent?) {
        if (i?.getBooleanExtra(UpdateNotice.EXTRA, false) != true) return
        i.removeExtra(UpdateNotice.EXTRA); UpdateNotice.clear(this); Updater.visible = true; Updater.install(this)
    }

    // Google sign-in: Google refuses this window, so it happens in the phone's browser (public/signin-android.html) under a one-time
    // code made here; the browser comes back with albatross://signin?s=…&id=…&at=…, and only the code we made is taken
    // the one-time code survives Android closing the app while you are in the browser (15 minutes)
    private var signinState: String
        get() = getSharedPreferences("signin", MODE_PRIVATE).let { p -> if (System.currentTimeMillis() - p.getLong("at", 0) < 15 * 60_000) p.getString("s", "") ?: "" else "" }
        set(v) { getSharedPreferences("signin", MODE_PRIVATE).edit().putString("s", v).putLong("at", System.currentTimeMillis()).apply() }
    private var signinPending: String? = null
    private fun signinBack(i: Intent?) {
        val u = i?.data ?: return
        if (u.scheme != "albatross" || u.host != "signin") return
        val s = u.getQueryParameter("s") ?: ""; val want = signinState
        if (want.isEmpty() || s != want) return
        signinState = ""
        signinPending = JSONObject().put("idToken", u.getQueryParameter("id") ?: "").put("accessToken", u.getQueryParameter("at") ?: "").toString()
        deliverSignin()
    }
    fun offerUpdate(j: String, done: (Boolean) -> Unit) {
        if (Uri.parse(web.url ?: "").host != HOST) return done(false)
        web.evaluateJavascript("(function(){try{return !!(window.albatrossAndroidUpdate&&window.albatrossAndroidUpdate($j))}catch(e){return false}})()") { r -> done(r == "true") }
    }
    private fun deliverSignin() {
        val c = signinPending ?: return
        if (Uri.parse(web.url ?: "").host != HOST) return
        signinPending = null
        web.evaluateJavascript("window.__albSignin=$c;window.albatrossAndroidSignin&&window.albatrossAndroidSignin(window.__albSignin);", null)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(req, res, data)
        if (req == 9) { fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data)); fileCb = null }
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(req, perms, results)
        geoAsk?.let { (o, cb) -> cb.invoke(o, hasLocation(), false); geoAsk = null }
        if (req == 2) mediaAsk?.let { grantMedia(it); mediaAsk = null }
        Engine.start(this)
    }

    override fun onResume() { super.onResume(); io.github.albatrossassistent.app.UpdateNotice.visible(this); Updater.visible = true; Engine.start(this); Updater.check(this, false); Updater.resume(this); GlucoseListener.rebind(this); GlucoseLive.refresh(this); Thread { GlucoLink.sync(this) }.start(); askStop() }
    override fun onPause() { Updater.visible = false; super.onPause() }

    // the diabetes alarm rings: opening the app asks to stop it
    private var stopAsk: android.app.AlertDialog? = null
    private fun askStop() {
        if (!Glucose.alarming(this) || stopAsk?.isShowing == true) return
        val v = Glucose.prefs(this).getInt("last", 0)
        stopAsk = android.app.AlertDialog.Builder(this).setTitle("Glucose alarm").setMessage("Glucose is $v mg/dL. Stop the alarm? It stays quiet for ${Glucose.QUIET_MIN} minutes.")
            .setPositiveButton("Stop alarm") { _, _ -> Glucose.stop(this) }.setNegativeButton("Not yet", null).setCancelable(false).show()
    }

    private fun hasLocation() = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    // window.AlbatrossAndroid: only for the Albatross pages
    inner class Bridge {
        // calls come on a background thread; the page's address can only be read on the main one
        private fun ours(): Boolean {
            val done = java.util.concurrent.CountDownLatch(1); var ok = false
            runOnUiThread { ok = Uri.parse(web.url ?: "").host == HOST; done.countDown() }
            done.await(2, java.util.concurrent.TimeUnit.SECONDS)
            return ok
        }

        @JavascriptInterface fun version(): String = BuildConfigLite.version(this@MainActivity)

        @JavascriptInterface fun glucoseLive(): String = (if (GlucoLink.engine(this@MainActivity)) GlucoLink.call(this@MainActivity, "live") else null) ?: GlucoseLive.status(this@MainActivity).toString()
        @JavascriptInterface fun permissions(): String = Actions.permissions(this@MainActivity).toString()

        @JavascriptInterface fun state(): String = JSONObject().put("text", Engine.stateText(this@MainActivity)).toString()

        @JavascriptInterface fun setRules(json: String) {
            if (!ours() || json.length > 2_000_000) return
            Store.saveRules(this@MainActivity, json)
            runOnUiThread { Engine.start(this@MainActivity) }
        }

        // updates (Updater.kt): the state as JSON, look now, install the newer version, and automatic checks on/off
        @JavascriptInterface fun update(): String = Updater.json(this@MainActivity)
        @JavascriptInterface fun checkUpdate() { if (ours()) runOnUiThread { Updater.check(this@MainActivity, true) } }
        @JavascriptInterface fun installUpdate() { if (ours()) runOnUiThread { Updater.install(this@MainActivity) } }
        @JavascriptInterface fun glucoInstall() { if (ours()) runOnUiThread { Updater.install(this@MainActivity, gluco = true) } }
        @JavascriptInterface fun glucoCheck() { if (ours()) GlucoLink.check(this@MainActivity) }
        @JavascriptInterface fun skipUpdate() { if (ours()) Updater.skip(this@MainActivity) }
        @JavascriptInterface fun autoUpdate(on: Boolean) { if (ours()) Updater.setAuto(this@MainActivity, on) }

        // the diabetes alarm: with Albatross Gluco 1.1+ installed it runs there and this mirrors it (GlucoLink); otherwise the
        // copy in this app (android/glucose). Settings go to both, so this copy matches while Gluco is being set up.
        private val me get() = this@MainActivity
        @JavascriptInterface fun glucose(): String {
            val g = if (GlucoLink.engine(me)) GlucoLink.state(me) else null
            return (g ?: Glucose.state(me)).put("gluco", GlucoLink.status(me)).put("via", if (g != null) "gluco" else "albatross").toString()
        }
        @JavascriptInterface fun glucoseSet(json: String) {
            if (!ours()) return
            // a sound to listen to plays once: in Albatross Gluco when it runs the alarm, else here
            try { Glucose.set(me, JSONObject(json).apply { if (GlucoLink.engine(me)) { remove("soundPreview"); remove("testFall") } }); Glucose.resume(me) } catch (_: Exception) {}
            if (GlucoLink.engine(me)) GlucoLink.call(me, "set", json)
        }
        @JavascriptInterface fun glucoseTest() { if (ours()) { if (GlucoLink.engine(me)) GlucoLink.call(me, "test") else Glucose.test(me) } }
        @JavascriptInterface fun glucoseTestLow() { if (ours()) { if (GlucoLink.engine(me)) GlucoLink.call(me, "testLow") else Glucose.test(me, low = true) } }
        @JavascriptInterface fun glucoseStop() { if (ours()) { Glucose.stop(me); if (GlucoLink.engine(me)) GlucoLink.call(me, "stop") } }
        @JavascriptInterface fun glucoAsk(what: String) { if (ours()) runOnUiThread { GlucoLink.ask(me, what) } }

        @JavascriptInterface fun googleSignIn() {
            if (!ours()) return
            runOnUiThread {
                signinState = java.security.SecureRandom().let { r -> ByteArray(24).also { r.nextBytes(it) } }.joinToString("") { "%02x".format(it) }
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SITE + "signin-android.html?s=" + signinState))) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface fun test() { Actions.notify(this@MainActivity, "Albatross", "Notifications from Albatross arrive like this.", 1) }

        @JavascriptInterface fun askPermission(what: String) {
            if (!ours()) return
            runOnUiThread {
                val pkg = Uri.parse("package:$packageName")
                try {
                    when (what) {
                        "location" -> requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 3)
                        // "all the time" can only be picked in the app's settings on Android 11 and newer; asking opens that page
                        "background" -> if (!hasLocation()) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 3)
                            else requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 4)
                        "notifications" -> if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 5)
                            else startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                        "dnd" -> startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                        "settings" -> startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkg))
                        "battery" -> startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
                        "notifaccess" -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        "fullscreen" -> startActivity(if (Build.VERSION.SDK_INT >= 34) Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg) else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                        "overlay" -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg))
                        "exact" -> startActivity(if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg) else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
                        "appinfo" -> startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
                        "aod" -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        "gluco" -> packageManager.getLaunchIntentForPackage(GlucoLink.PKG)?.let { GlucoLink.sync(this@MainActivity); startActivity(it) }
                        // the glucose notification's own channel (its importance, lock screen, sound)
                        "livechannel" -> { GlucoseLive.refresh(this@MainActivity); startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName).putExtra(Settings.EXTRA_CHANNEL_ID, "glucose_live")) }
                        // Android 16 "Live updates" for this app; older names of the page, then the app's notification page
                        "promoted" -> { val tries = listOf("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS", "android.settings.MANAGE_APP_PROMOTED_NOTIFICATIONS")
                            if (tries.none { a -> try { startActivity(Intent(a).putExtra(Settings.EXTRA_APP_PACKAGE, packageName).setData(pkg)); true } catch (_: Exception) { false } })
                                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }
                    }
                } catch (_: Exception) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) }
            }
        }
    }
}

object BuildConfigLite {
    fun version(a: android.content.Context): String = try { a.packageManager.getPackageInfo(a.packageName, 0).versionName ?: "" } catch (_: Exception) { "" }
}

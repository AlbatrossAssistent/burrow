package io.github.albatrossassistent.gluco

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import io.github.albatrossassistent.app.Glucose
import io.github.albatrossassistent.app.R
import org.json.JSONObject

class CamapsScreen : AccessibilityService() {
    private val packages by lazy { getString(R.string.camaps_packages).split(',').toSet() }
    private val handler = Handler(Looper.getMainLooper())
    private var lastWindow = -1
    private fun screenReadable() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private val rescan = object : Runnable {
        override fun run() {
            var visible = false
            try {
                if (screenReadable()) {
                    val root = rootInActiveWindow
                    if (root != null && root.packageName?.toString() in packages) {
                        inspect(root)
                        visible = true
                        companionCycle()
                        passiveGraph(root)
                    } else {
                        root?.recycle()
                        if (lastWindow >= 0) windowRoot(lastWindow)?.let {
                            if (it.packageName?.toString() in packages) { inspect(it); visible = true } else it.recycle()
                        }
                    }
                }
                if (!visible) lastWindow = -1
            } catch (_: IllegalStateException) {
                lastWindow = -1 // Android can replace a window between lookup and refresh.
            } finally {
                camapsShown = visible
                blackout()
                // none of this may ever stop the loop
                try { CamapsEntries.tick(this@CamapsScreen, System.currentTimeMillis()); signalTick(visible) } catch (_: RuntimeException) {}
                // while numbers are being typed the screen is read twice a second
                handler.postDelayed(this, if (entering()) 500L else if (visible || black != null) 2000L else 10000L)
            }
        }
    }

    // ---- two phones: the patient's phone says when CamAPS is open there, the spare phone then looks more often ----
    @Volatile private var enteringAt = -60_000L
    private fun entering() = SystemClock.elapsedRealtime() - enteringAt < 10_000L
    private var sigState = "closed"
    private var sigSentAt = 0L
    private var closedSince = 0L
    // the patient's phone: tell the paired spare phone (CamapsPeer) what CamAPS is doing here
    private fun signalTick(visible: Boolean) {
        val p = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (p.getBoolean("companion", false) || !p.getBoolean("signal", true) || !CamapsPeer.paired(this)) return
        val now = SystemClock.elapsedRealtime()
        var state = if (!visible) "closed" else if (entering()) "entering" else "open"
        if (state == "closed") { if (closedSince == 0L) closedSince = now; if (now - closedSince < 5_000L) state = sigState } else closedSince = 0L
        if (state == sigState && (state == "closed" || now - sigSentAt < 15_000L)) return
        sigState = state; sigSentAt = now
        Thread { try { CamapsPeer.sendNow(this, state) } catch (e: Exception) { sigSentAt = 0; CamapsPeer.failed(this, e) } }.start()
    }

    // the spare phone: what the patient's phone last said, and when
    @Volatile private var peerState = "closed"
    @Volatile private var peerSeenAt = -3_600_000L
    private fun boosted() = peerState != "closed" && SystemClock.elapsedRealtime() - peerSeenAt < 45_000L
    private var peerServer: CamapsPeer.Server? = null
    private fun peerListen() {
        val on = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("companion", false)
        if (on && peerServer == null) peerServer = CamapsPeer.Server(this) { state ->
            if (state == "wake") return@Server wake()
            if (state != "hello") {
                val before = peerState
                peerState = state; peerSeenAt = SystemClock.elapsedRealtime()
                // typing is over or CamAPS was closed: read once more after the pump has had a few seconds
                if (before != state && (before == "entering" || state == "closed"))
                    handler.postDelayed({ infoAt = 0; chartAt = 0 }, 6_000L)
            }
            null
        }.also { it.start() }
        if (!on) { peerServer?.stop(); peerServer = null }
    }
    private val peerCheck = object : Runnable {
        override fun run() { try { peerListen() } catch (_: RuntimeException) {} finally { handler.postDelayed(this, 10_000L) } }
    }

    // Companion phones only (opt-in): open the Information dialog every 5 min and the side menu every 15 min, read
    // them, and close them again. Only these controls (and the graph's rotate button) are ever pressed; nothing that could change therapy.
    private var infoAt = 0L
    private var menuAt = 0L
    private var chartAt = 0L
    private var backAt = 0L
    private var cycling = false
    private fun companionCycle() {
        if (cycling || !getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("companion", false)) return
        val now = SystemClock.elapsedRealtime()
        val root = rootInActiveWindow ?: return
        val home = root.packageName?.toString() in packages && find(root, setOf("Auto mode")) != null
        if (!home) {
            // left in the landscape graph (a turn-back that did not take): on a companion phone, go back to the main screen
            val b = Rect().also(root::getBoundsInScreen)
            if (!charting && b.width() > b.height() && now - backAt >= 8_000L && root.packageName?.toString() in packages) { backAt = now; forcePortrait(4000L); press(root, ROTATE) }
            return
        }
        // the graph every 30 s; the Information panel (5 min) and menu (15 min) go first when they are due
        val (open, close) = when {
            now - infoAt >= (if (!boosted()) 5 * 60_000L else if (peerState == "entering") 30_000L else 60_000L) -> { infoAt = now; OPEN_INFO to CLOSE_INFO }
            now - menuAt >= 15 * 60_000L -> { menuAt = now; OPEN_MENU to CLOSE_MENU }
            Build.VERSION.SDK_INT >= 30 && now - chartAt >= (if (boosted()) 12_000L else 30_000L) && now - infoAt >= 12_000L && now - menuAt >= 12_000L &&
                find(root, ROTATE) != null -> { chartAt = now; chartCycle(); return }
            else -> return
        }
        if (!press(root, open)) return
        cycling = true
        handler.postDelayed({
            try { rootInActiveWindow?.let { if (it.packageName?.toString() in packages) press(it, close) } }
            catch (_: IllegalStateException) {}
            cycling = false
        }, 3000L)
    }

    // The landscape graph, every 15 minutes: hold the screen in landscape with an invisible window (CamAPS only offers its
    // rotate button's wide view when the phone may turn), press "Bildschirm drehen", take a screenshot, read it, press the
    // button again and let the phone turn back. Anything that does not go to plan ends it within 20 seconds.
    private var charting = false
    // holds the phone upright for a few seconds: after CamAPS's graph the sensor alone may leave it lying in landscape
    private fun forcePortrait(ms: Long) {
        val wm = getSystemService(WindowManager::class.java)
        val v = View(this)
        val lp = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.START; screenOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        try { wm.addView(v, lp) } catch (_: RuntimeException) { return }
        handler.postDelayed({ try { wm.removeView(v) } catch (_: RuntimeException) {} }, ms)
    }
    @android.annotation.TargetApi(30)
    private fun chartCycle() {
        cycling = true; charting = true; blackout()
        val wm = getSystemService(WindowManager::class.java)
        val lock = View(this)
        val lp = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT)
            .apply { gravity = Gravity.TOP or Gravity.START; screenOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        try { wm.addView(lock, lp) } catch (e: RuntimeException) { cycling = false; charting = false; CamapsWide.status(this, "Could not turn the screen."); return }
        var finished = false
        lateinit var timeout: Runnable
        fun finish(status: String) {
            if (finished) return
            finished = true
            handler.removeCallbacks(timeout)
            CamapsWide.status(this, status)
            try { wm.removeView(lock) } catch (_: RuntimeException) {}
            // CamAPS's graph keeps the phone in landscape until its rotate button is pressed again
            handler.postDelayed({
                try {
                    forcePortrait(4000L)
                    rootInActiveWindow?.let { r -> if (r.packageName?.toString() in packages && find(r, setOf("Auto mode")) == null) press(r, ROTATE) }
                } catch (_: IllegalStateException) {}
                handler.postDelayed({ cycling = false; charting = false; blackout() }, 1500L)
            }, 1000L)
        }
        timeout = Runnable { finish("Timed out reading the graph.") }
        handler.postDelayed(timeout, 20_000L)
        handler.postDelayed({
            if (finished) return@postDelayed
            val r = try { rootInActiveWindow } catch (_: IllegalStateException) { null }
            if (r == null || r.packageName?.toString() !in packages) { finish("CamAPS was not on screen."); return@postDelayed }
            // turned to landscape, CamAPS usually shows the graph by itself; otherwise its rotate button does
            val graphShown = find(r, setOf("Auto mode")) == null
            if (!graphShown) {
                if (!press(r, ROTATE)) { finish("CamAPS's rotate button was not found."); return@postDelayed }
            }
            handler.postDelayed({
                if (finished) return@postDelayed
                // the picture is read after CamAPS has been turned back: nothing waits for the text recognition
                shoot({ bitmap, takenAt -> finish("Reading the graph…"); CamapsWide.read(this@CamapsScreen, bitmap, takenAt) { CamapsWide.status(this@CamapsScreen, it) } }, { finish(it) })
            }, if (graphShown) 1500L else 3000L)
        }, 2000L)
    }

    @android.annotation.TargetApi(30)
    private fun shoot(onBitmap: (Bitmap, Long) -> Unit, onFail: (String) -> Unit) {
        val takenAt = System.currentTimeMillis()
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bitmap = result.hardwareBuffer.use { buffer ->
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        hardware?.copy(Bitmap.Config.ARGB_8888, false).also { hardware?.recycle() }
                    }
                    if (bitmap == null) onFail("Android gave no picture.") else onBitmap(bitmap, takenAt)
                }
                override fun onFailure(errorCode: Int) { onFail("Android could not take the screenshot (code $errorCode).") }
            })
        } catch (e: RuntimeException) { onFail("Android blocked the screenshot.") }
    }

    // The patient's phone (companion switch off): nothing is ever pressed or turned. When the person opens the landscape
    // graph themselves, it is read every 2 seconds for 3 minutes, then not again until they leave and reopen it.
    private var passiveUntil = 0L
    private var passiveSeen = false
    private var passiveBusy = false
    private fun passiveGraph(root: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < 30 || charting || getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("companion", false)) return
        val b = Rect().also(root::getBoundsInScreen)
        val graph = b.width() > b.height() && find(root, setOf("Auto mode")) == null
        val now = SystemClock.elapsedRealtime()
        if (!graph) { passiveSeen = false; return }
        if (!passiveSeen) { passiveSeen = true; passiveUntil = now + 3 * 60_000L }
        if (now >= passiveUntil || passiveBusy) return
        passiveBusy = true
        shoot({ bitmap, takenAt -> CamapsWide.read(this, bitmap, takenAt) { CamapsWide.status(this, it); passiveBusy = false } },
            { CamapsWide.status(this, it); passiveBusy = false })
        handler.postDelayed({ passiveBusy = false }, 10_000L)
    }

    // Burn-in guard: a pitch-black window over CamAPS that keeps the screen on. Tap it to look for a minute. It steps
    // aside whenever a glucose alarm is on and while the graph is read.
    private var black: View? = null
    private var camapsShown = false
    private var peekUntil = 0L
    private fun blackout() {
        val want = camapsShown && !charting && screenReadable() && !Glucose.alarming(this) &&
            SystemClock.elapsedRealtime() >= peekUntil && getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("blackout", false)
        val wm = getSystemService(WindowManager::class.java)
        if (!want) { black?.let { try { wm.removeView(it) } catch (_: RuntimeException) {} }; black = null; return }
        if (black != null) return
        val v = View(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnClickListener { peekUntil = SystemClock.elapsedRealtime() + 60_000L; blackout() }
        }
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE).apply {
            screenBrightness = 0.01f
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= 30) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        try { wm.addView(v, lp); black = v } catch (_: RuntimeException) {}
    }

    private fun find(node: AccessibilityNodeInfo, names: Set<String>, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > 30) return null
        if (node.isVisibleToUser && (node.text?.toString()?.trim() in names || node.contentDescription?.toString()?.trim() in names)) return node
        for (i in 0 until node.childCount) { val hit = node.getChild(i)?.let { find(it, names, depth + 1) }; if (hit != null) return hit }
        return null
    }

    private fun press(root: AccessibilityNodeInfo, names: Set<String>): Boolean {
        var node = find(root, names)
        while (node != null && !node.isClickable) node = node.parent
        return node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    // The patient's phone asked the spare to wake up (Two phones → Wake): the screen turns on and CamAPS opens, so reading goes on.
    // A phone locked with a PIN stays locked: Gluco can't and won't get past that. It answers "locked" so the other phone can say so.
    private fun locked() = getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
    private fun wake(): String {
        @Suppress("DEPRECATION") runCatching { getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "gluco:wake").acquire(10_000L) }
        if (locked()) return "locked"
        handler.post { openCamaps() }
        return "opened"
    }
    private fun openCamaps() {
        if (locked()) return
        val pkg = packages.firstOrNull { packageManager.getLaunchIntentForPackage(it) != null } ?: return
        try { startActivity(packageManager.getLaunchIntentForPackage(pkg)!!.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
        infoAt = 0; chartAt = 0
    }
    // a spare phone (companion on): once it is unlocked (also after a restart), CamAPS comes up by itself and reading starts
    private val unlocked = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: android.content.Intent) {
            if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("companion", false)) handler.postDelayed({ openCamaps() }, 1_500L)
        }
    }
    private var unlockWatch = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (!unlockWatch) { unlockWatch = true; registerReceiver(unlocked, android.content.IntentFilter(android.content.Intent.ACTION_USER_PRESENT)) }
        if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("companion", false)) handler.postDelayed({ openCamaps() }, 3_000L)
        handler.removeCallbacks(rescan)
        handler.post(rescan)
        handler.removeCallbacks(peerCheck)
        handler.post(peerCheck)
    }
    override fun onInterrupt() {}
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg !in packages || !screenReadable()) return
        lastWindow = event.windowId
        val root = eventRoot(event) ?: return
        if (root.packageName?.toString() != pkg) { root.recycle(); return }
        inspect(root)
    }

    private fun inspect(root: AccessibilityNodeInfo) {
        val pkg = root.packageName?.toString()
        lastWindow = root.windowId
        if (!root.refresh()) { root.recycle(); return }
        val bounds = Rect().also(root::getBoundsInScreen)
        if (Build.VERSION.SDK_INT >= 34 && armedUntil > SystemClock.elapsedRealtime() && bounds.width() > bounds.height())
            captureLandscape(root.windowId)
        val rows = mutableSetOf<String>()
        val labels = mutableListOf<FormLabel>()
        var visited = 0
        fun collect(node: AccessibilityNodeInfo, depth: Int, checkedParent: Boolean = false): String? {
            if (++visited > 500 || depth > 30 || node.packageName?.toString() != pkg ||
                !node.isVisibleToUser || node.isPassword) return null
            val rect = Rect().also(node::getBoundsInScreen)
            if (node.isEditable) {
                val number = node.text?.toString()?.trim().orEmpty()
                if (CamapsForms.numeric.matches(number) && !rect.isEmpty)
                    labels.add(FormLabel(number, rect.left, rect.top, rect.right, rect.bottom))
                return null
            }
            val text = listOfNotNull(node.text, node.contentDescription).filter { it.length in 1..2000 }.map { it.toString() }.distinct()
            val checked = if (node.isCheckable) node.isChecked else checkedParent
            if (!rect.isEmpty) for (value in text)
                labels.add(FormLabel(value.trim(), rect.left, rect.top, rect.right, rect.bottom, checked))
            rows.addAll(text)
            val children = mutableListOf<String>()
            for (i in 0 until node.childCount) {
                if (visited >= 500) break
                val child = node.getChild(i) ?: continue
                try { collect(child, depth + 1, checked)?.let(children::add) } finally { child.recycle() }
            }
            if (node.childCount in 2..3 && children.size == node.childCount) rows.add(children.joinToString(" "))
            return if (node.childCount == 0) text.firstOrNull() else null
        }
        try { collect(root, 0) } finally { root.recycle() }
        val found = ScreenFields.read(rows) + CamapsForms.read(labels) + CamapsInfo.read(labels)
        val texts = CamapsInfo.texts(labels)
        val p = getSharedPreferences(PREFS, MODE_PRIVATE)
        val now = System.currentTimeMillis()
        // meal and bolus screens: every change of a number is followed, so what was typed, corrected and added is known
        if (CamapsForms.entering(labels) || found.keys.any { it in EntryLog.keys }) enteringAt = SystemClock.elapsedRealtime()
        CamapsEntries.feed(this, now, found.filterKeys { EntryLog.wanted(it) }, found["lastBolusUnits"])
        val changed = (found.filterKeys { ':' !in it }.mapValues { it.value.toString() } + texts).filter { (key, value) ->
            p.getString(key, null) != value || now - p.getLong(key + "At", 0) !in 0L until 60_000L
        }
        if (changed.isEmpty() && now - p.getLong("inspected", 0) in 0L until 60_000L) return
        val edit = p.edit().putLong("inspected", now)
        for ((key, value) in changed) edit.putString(key, value).putLong(key + "At", now)
        edit.apply()
    }

    // A CamAPS update can come from the unfocused pane in split screen.
    private fun eventRoot(event: AccessibilityEvent): AccessibilityNodeInfo? {
        val focused = rootInActiveWindow
        if (focused != null && focused.windowId == event.windowId) return focused
        focused?.recycle()
        return windowRoot(event.windowId)
    }

    private fun windowRoot(id: Int): AccessibilityNodeInfo? {
        val panes = windows
        try { return panes.firstOrNull { it.id == id }?.root }
        finally { panes.forEach { it.recycle() } }
    }

    @android.annotation.TargetApi(34)
    private fun captureLandscape(window: Int) {
        armedUntil = 0
        val request = generation
        chartStatus = "Capturing the CamAPS window…"
        try {
            takeScreenshotOfWindow(window, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    result.hardwareBuffer.use { buffer ->
                        if (request != generation) return
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        val bitmap = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        hardware?.recycle()
                        if (bitmap == null) { chartStatus = "CamAPS did not provide an image."; return }
                        try {
                            val bytes = java.io.ByteArrayOutputStream()
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                            chart = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
                            capturedAt = System.currentTimeMillis()
                            chartStatus = "Captured the visible CamAPS window."
                        } finally { bitmap.recycle() }
                    }
                }
                override fun onFailure(errorCode: Int) {
                    if (request == generation) chartStatus = "Android could not capture that window (code $errorCode)."
                }
            })
        } catch (_: SecurityException) { chartStatus = "Android blocked this capture." }
    }

    override fun onDestroy() {
        handler.removeCallbacks(rescan); handler.removeCallbacks(peerCheck); peerServer?.stop(); clearChart()
        black?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: RuntimeException) {} }; black = null
        super.onDestroy()
    }

    companion object {
        private const val PREFS = "camaps_visible"
        private val OPEN_INFO = setOf("Hilfe", "Help", "Information")
        private val CLOSE_INFO = setOf("Quittieren und ablehnen", "Acknowledge and dismiss", "Dismiss", "Close")
        private val OPEN_MENU = setOf("offene Optionen", "Open options", "Open navigation drawer")
        private val CLOSE_MENU = setOf("geschlossene Optionen", "Close options", "Close navigation drawer")
        private val ROTATE = setOf("Bildschirm drehen", "Rotate screen", "Rotate")
        fun blackout(c: Context, on: Boolean) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("blackout", on).apply()
        fun signal(c: Context, on: Boolean) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("signal", on).apply()
        fun companion(c: Context, on: Boolean) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("companion", on).apply()
        private const val NOTICES = "camaps_notification_fields"
        private const val DAY = 86_400_000L
        fun observeNotification(c: Context, pkg: String, postedAt: Long, rows: () -> List<String>): Map<String, Double> {
            if (System.currentTimeMillis() - postedAt !in 0L until DAY ||
                pkg !in c.getString(R.string.camaps_packages).split(',')) return emptyMap()
            val p = c.getSharedPreferences(NOTICES, Context.MODE_PRIVATE)
            val fields = ScreenFields.read(rows())
            val edit = p.edit()
            if (postedAt > p.getLong("inspected", 0)) edit.putLong("inspected", postedAt)
            for ((key, value) in fields) {
                if (postedAt > p.getLong(key + "At", 0))
                    edit.putString(key, value.toString()).putLong(key + "At", postedAt)
            }
            edit.apply()
            return fields
        }
        @Volatile private var armedUntil = 0L
        @Volatile private var generation = 0
        @Volatile private var chart = ""
        @Volatile private var chartStatus = ""
        @Volatile private var capturedAt = 0L
        fun clearChart() { generation++; armedUntil = 0; chart = ""; capturedAt = 0; chartStatus = "" }
        fun arm() {
            clearChart()
            armedUntil = SystemClock.elapsedRealtime() + 60_000
            chartStatus = "Open the CamAPS landscape graph within one minute."
        }
        fun preview() = chart
        fun enabled(c: Context): Boolean = c.getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { ComponentName.unflattenFromString(it.id) == ComponentName(c, CamapsScreen::class.java) }
        private fun readings(p: android.content.SharedPreferences): JSONObject {
            val readings = JSONObject()
            for (key in listOf("activeInsulin", "infusionRate", "carbsShown", "bolusDelivered") + CamapsForms.keys + CamapsInfo.keys) {
                val value = p.getString(key, null)?.toDoubleOrNull() ?: continue
                val at = p.getLong(key + "At", 0)
                if (System.currentTimeMillis() - at in 0L until DAY)
                    readings.put(key, JSONObject().put("value", value).put("seenAt", at))
            }
            return readings
        }
        /** One value read from CamAPS right now, for the alarms (null: not known or too old). Times that were counted when read are counted on. */
        fun current(c: Context, key: String): Double? {
            val now = System.currentTimeMillis()
            if (key == "basalCutMinutes" || key == "basalBoostMinutes")
                return CamapsBasal.runningMinutes(CamapsWide.changes(c), if (key == "basalCutMinutes") setOf("less", "off") else setOf("more"), now).toDouble()
            val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val value = p.getString(key, null)?.toDoubleOrNull() ?: return null
            val age = (now - p.getLong(key + "At", 0)) / 60_000.0
            if (age < 0 || age > 1440) return null
            return when (key) {
                "sensorEndsInMinutes" -> value - age
                "pumpContactMinutesAgo" -> value + age
                else -> value
            }
        }
        private fun texts(p: android.content.SharedPreferences): JSONObject {
            val texts = JSONObject()
            for (key in CamapsInfo.textKeys) {
                val value = p.getString(key, null) ?: continue
                val at = p.getLong(key + "At", 0)
                if (System.currentTimeMillis() - at in 0L until DAY) texts.put(key, JSONObject().put("value", value).put("seenAt", at))
            }
            return texts
        }
        fun state(c: Context): JSONObject {
            val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val notices = c.getSharedPreferences(NOTICES, Context.MODE_PRIVATE)
            val expired = armedUntil > 0 && armedUntil <= SystemClock.elapsedRealtime()
            return JSONObject().put("enabled", enabled(c)).put("inspected", p.getLong("inspected", 0)).put("readings", readings(p)).put("texts", texts(p))
                .put("companion", p.getBoolean("companion", false)).put("blackout", p.getBoolean("blackout", false))
                .put("wide", CamapsWide.state(c)).put("signal", p.getBoolean("signal", true))
                .put("entries", CamapsEntries.state(c)).put("peer", CamapsPeer.state(c, p.getBoolean("companion", false))).put("adbWifi", AdbWifi.state(c))
                .put("notificationReadings", readings(notices)).put("notificationAt", notices.getLong("inspected", 0))
                .put("canCapture", Build.VERSION.SDK_INT >= 34).put("capturedAt", capturedAt)
                .put("chartStatus", if (expired) "Timed out waiting for CamAPS in landscape." else chartStatus)
        }
    }
}

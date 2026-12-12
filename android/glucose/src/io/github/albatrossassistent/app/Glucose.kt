package io.github.albatrossassistent.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

// The diabetes alarm: a backup for high glucose, from the readings CamAPS FX shows in its notifications (GlucoseListener reads them).
// It rings when glucose has been above 250 mg/dL for 2 hours and hasn't come down by 27 mg/dL in the last 30 minutes:
// five rising notes twice, three vibrations, every 5 minutes, through silent mode (and Do not disturb when allowed), with a
// full-screen "Stop alarm" over the lock screen. After Stop it is quiet for an hour. While it stays above 180 the high counts as
// the same one (after the quiet hour it rings again right away if it is still above 250); once it has been under 180, a new high
// has to last 2 hours again. No reading for 20 minutes gives a (silent) warning. It is not a medical device.
// Low too: under 70 mg/dL for an hour rings the same way, and the full-screen page blinks red over the lock screen. Back at 70 or
// above it stops by itself; after Stop it is quiet for an hour, then rings again if it is still under 70.
// Under 55 it rings at once (urgent low); after Stop that one is quiet for 15 minutes.
object Glucose {
    const val DROP = 27; const val DROP_MIN = 30
    const val STALE_MIN = 20; const val URGENT_QUIET_MIN = 15
    // settable (Gluco's settings): quiet after Stop (default an hour), ring again every 5 minutes; kept in prefs as tQuiet, tRepeat
    const val DEF_QUIET = 60; const val DEF_REPEAT = 5
    @Volatile var QUIET_MIN = DEF_QUIET; private set
    @Volatile var REPEAT_MIN = DEF_REPEAT; private set
    // The levels it rings at. These are the defaults; the user can set their own (Albatross → This phone → Diabetes alarm → When it
    // rings), kept in prefs as t*. prefs() reads them, so they are current wherever the engine runs.
    const val DEF_HIGH = 250; const val DEF_HOLD = 120         // high: above 250 mg/dL for 2 hours
    const val DEF_UNDER = 70; const val DEF_UNDER_MIN = 60     // low: under 70 mg/dL for an hour
    const val DEF_URGENT = 55                                  // urgent low: under 55 rings at once
    const val DEF_NODATA = 120                                 // no sensor: no reading from CamAPS for 2 hours rings
    @Volatile var HIGH = DEF_HIGH; private set
    @Volatile var HOLD_MIN = DEF_HOLD; private set
    @Volatile var UNDER = DEF_UNDER; private set
    @Volatile var UNDER_MIN = DEF_UNDER_MIN; private set
    @Volatile var URGENT = DEF_URGENT; private set
    @Volatile var NODATA_MIN = DEF_NODATA; private set
    val LOW: Int get() = minOf(180, HIGH - 30)                 // under this a high is over (a new one has to last the full time again)
    private val LEVEL_KEYS = listOf("tHigh", "tHold", "tUnder", "tUnderMin", "tUrgent", "tNodata")
    private const val CH = "glucose_alarm"; private const val CH_INFO = "glucose_info"
    const val NOTE_ALARM = 7701; private const val NOTE_STALE = 7702
    private const val MIN = 60_000L

    // mg/dL (as CamAPS sends it here) or mmol/L, only for showing it
    fun unit(c: Context) = prefs(c).getString("unit", "mgdl") ?: "mgdl"
    fun unitName(c: Context) = if (unit(c) == "mmol") "mmol/L" else "mg/dL"
    fun fmt(c: Context, v: Int) = if (unit(c) == "mmol") String.format(java.util.Locale.ROOT, "%.1f", v / 18.0) else v.toString()
    fun prefs(c: Context): SharedPreferences {
        val p = c.getSharedPreferences("glucose", Context.MODE_PRIVATE)
        HIGH = p.getInt("tHigh", DEF_HIGH); HOLD_MIN = p.getInt("tHold", DEF_HOLD); UNDER = p.getInt("tUnder", DEF_UNDER)
        UNDER_MIN = p.getInt("tUnderMin", DEF_UNDER_MIN); URGENT = p.getInt("tUrgent", DEF_URGENT); NODATA_MIN = p.getInt("tNodata", DEF_NODATA)
        QUIET_MIN = p.getInt("tQuiet", DEF_QUIET); REPEAT_MIN = p.getInt("tRepeat", DEF_REPEAT)
        return p
    }
    // durations for the texts: "2 h", "1 h 30 min", "45 min", "at once"
    fun dur(m: Int) = if (m <= 0) "at once" else if (m < 60) "$m min" else if (m % 60 == 0) "${m / 60} h" else "${m / 60} h ${m % 60} min"
    fun on(c: Context) = prefs(c).getBoolean("on", false)
    private val scheduledKinds = setOf("high", "low", "urgent", "nodata", "fall")
    private fun hours(c: Context, key: String): AlarmHours? {
        val p = prefs(c)
        val start = p.getInt("hoursStart_$key", -1)
        val end = p.getInt("hoursEnd_$key", -1)
        return if (start in 0..1439 && end in 0..1439 && start != end) AlarmHours(start, end) else null
    }
    private fun defaultMode(c: Context, key: String) = if (key == "fall" ||
        (key.startsWith("custom_") && owns(c).any { "custom_" + it.id == key && it.popup })) "popup" else "sound"
    private fun configuredMode(c: Context, key: String, inside: Boolean): String {
        val fallback = if (inside) defaultMode(c, key) else "off"
        val saved = prefs(c).getString((if (inside) "modeIn_" else "modeOut_") + key, null)
        return when (saved) {
            "sound", "off", "silent" -> saved
            "popup" -> if (defaultMode(c, key) == "popup") saved else fallback
            else -> fallback
        }
    }
    private fun mode(c: Context, key: String, now: Long) = configuredMode(c, key, hours(c, key)?.allows(now) != false)
    private fun allowed(c: Context, key: String, now: Long) = mode(c, key, now) != "off"
    private fun modesJson(c: Context) = JSONObject().apply {
        for (key in alarmKeys(c)) put(key, JSONArray().put(configuredMode(c, key, true)).put(configuredMode(c, key, false)))
    }
    private fun alarmKeys(c: Context) = scheduledKinds + owns(c).map { "custom_" + it.id }
    fun ringingKey(c: Context): String {
        val p = prefs(c)
        val custom = p.getString("customId", "").orEmpty()
        return if (custom.isNotEmpty()) "custom_$custom" else if (urgent(c)) "urgent" else p.getString("kind", "high") ?: "high"
    }
    private fun hoursJson(c: Context) = JSONObject().apply {
        for (key in alarmKeys(c)) hours(c, key)?.let { put(key, JSONArray().put(it.start).put(it.end)) }
    }
    private fun planHours(c: Context, now: Long) {
        val next = if (on(c)) alarmKeys(c).mapNotNull { hours(c, it) }.distinct().minOfOrNull { it.nextChange(now) } else null
        if (next != null) schedule(c, "hours", next) else cancel(c, "hours")
    }
    private fun applyCurrentMode(c: Context, now: Long) {
        if (!alarming(c)) return
        val nextMode = mode(c, ringingKey(c), now)
        if (nextMode == "off" || nextMode == "popup") stop(c, quiet = false)
        else if ((nextMode == "silent") != silentAlarmActive(c)) ringNow(c)
    }

    @Synchronized fun hoursChanged(c: Context) {
        if (!GlucoseHost.active(c) || !on(c)) { cancel(c, "hours"); return }
        val now = System.currentTimeMillis()
        applyCurrentMode(c, now)
        val lastAt = prefs(c).getLong("lastAt", 0)
        if (now - lastAt in 0 until STALE_MIN * MIN) {
            val l = readings(c)
            evaluate(c, l, now)
            if (l.isNotEmpty()) checkFall(c, l, now)
        } else if (lastAt > 0) stale(c)
        planHours(c, now)
    }
    fun alarming(c: Context) = prefs(c).getBoolean("alarming", false)
    // the newest value as the alarm shows it, in the chosen unit with the trend arrow: "62 mg/dL ↓"
    fun nowText(c: Context): String {
        val p = prefs(c); val v = p.getInt("last", p.getInt("alarmV", 0)); if (v <= 0) return ""
        return "${fmt(c, v)} ${unitName(c)} ${GlucoseLive.trend(readings(c))}".trim()
    }
    const val ALARM_UPDATE = "io.github.albatrossassistent.app.ALARM_UPDATE"
    fun low(c: Context) = prefs(c).getString("kind", "high") == "low"     // which alarm rings (or rang last)
    fun falling(c: Context) = prefs(c).getString("kind", "") == "fall"
    fun nodata(c: Context) = prefs(c).getString("kind", "high") == "nodata"

    // insulin CamAPS FX says it gave (its "insulin given" notification): kept 24 hours, shown on the graph. Not used by the alarms.
    fun insulinDoses(c: Context): List<Pair<Long, Double>> = try {
        val a = JSONArray(prefs(c).getString("insulin", "[]")); (0 until a.length()).map { val x = a.getJSONArray(it); x.getLong(0) to x.getDouble(1) }
    } catch (_: Exception) { emptyList() }
    @Synchronized fun insulin(c: Context, units: Double, at: Long) {
        if (!GlucoseHost.active(c) || units <= 0 || units > 50) return
        val now = System.currentTimeMillis()
        val l = insulinDoses(c).filter { now - it.first < 24 * 60 * MIN }.toMutableList()
        if (l.any { abs(it.first - at) < 3 * MIN && abs(it.second - units) < 0.01 }) return   // the same notification again
        l.add(at to units); l.sortBy { it.first }
        prefs(c).edit().putString("insulin", JSONArray(l.map { JSONArray().put(it.first).put(it.second) }).toString()).apply()
        GlucoseHost.changed(c, false)
    }
    fun urgent(c: Context) = low(c) && prefs(c).getBoolean("urgent", false)

    fun readings(c: Context): MutableList<Pair<Long, Int>> {
        val out = mutableListOf<Pair<Long, Int>>()
        try { val a = JSONArray(prefs(c).getString("readings", "[]")); for (i in 0 until a.length()) { val r = a.getJSONArray(i); out.add(r.getLong(0) to r.getInt(1)) } } catch (_: Exception) {}
        return out
    }
    private fun saveReadings(c: Context, l: List<Pair<Long, Int>>) =
        prefs(c).edit().putString("readings", JSONArray(l.map { JSONArray().put(it.first).put(it.second) }).toString()).apply()

    // a value from CamAPS (mg/dL)
    @Synchronized fun reading(c: Context, v: Int, raw: String) {
        UpdateNotice.start(c)    // keeps the "update ready" check set up (cleared by updates)
        if (v < 20 || v > 600) return
        // Albatross hands the alarm to Albatross Gluco once Gluco reads CamAPS itself: then this copy stays out of the way
        if (!GlucoseHost.active(c)) { GlucoseLive.hide(c); if (alarming(c)) stop(c, quiet = false); return }
        val now = System.currentTimeMillis()
        val l = readings(c).filter { now - it.first < 5 * 60 * MIN }.toMutableList()
        // the same notification is updated often: one reading per minute at most
        if (l.isNotEmpty() && now - l.last().first < MIN) l[l.size - 1] = now to v else l.add(now to v)
        saveReadings(c, l)
        prefs(c).edit().putLong("lastAt", now).putInt("last", v).putString("raw", raw.take(160)).apply()
        try { GlucoseHost.reading(c, now, v) } catch (_: Exception) {}
        NotificationManagerCompat.from(c).cancel(NOTE_STALE)
        schedule(c, "stale", now + STALE_MIN * MIN)
        GlucoseLive.show(c, v, l, now)
        evaluate(c, l, now)
        checkFall(c, l, now)
        if (alarming(c)) { showAlarm(c, quietly = true); c.sendBroadcast(Intent(ALARM_UPDATE).setPackage(c.packageName)) }    // the alarm shows the newest value
    }
    // The falling alert defaults to a short heads-up. Its scheduled mode can also start a sustained alarm.
    const val NOTE_FALL = 7705; private const val CH_FALL = "glucose_fall"
    fun fallOn(c: Context) = prefs(c).getBoolean("fallOn", true)
    fun fallRate(c: Context) = prefs(c).getInt("fallRate", 2)
    // mg/dL a minute (negative = falling), from the newest reading and the newest one at least 10 minutes older
    fun perMin(l: List<Pair<Long, Int>>): Double? {
        if (l.size < 2) return null
        val last = l.last(); val ref = l.lastOrNull { last.first - it.first >= 10 * MIN } ?: return null
        if (last.first - ref.first > 25 * MIN) return null
        return (last.second - ref.second).toDouble() / ((last.first - ref.first).toDouble() / MIN)
    }
    private fun checkFall(c: Context, l: List<Pair<Long, Int>>, now: Long) {
        if (!on(c) || !fallOn(c) || alarming(c) || !allowed(c, "fall", now)) return
        val r = perMin(l) ?: return
        val p = prefs(c)
        if (r > -fallRate(c) || now < p.getLong("fallQuietUntil", 0)) return
        p.edit().putLong("fallQuietUntil", now + 30 * MIN).apply()
        if (mode(c, "fall", now) == "popup") fallAlert(c, l.last().second, r)
        else start(c, l.last().second, now, fall = true)
    }
    fun rateText(c: Context, r: Double) = if (unit(c) == "mmol") String.format(java.util.Locale.ROOT, "%.2f mmol/L", abs(r) / 18.0) else "${Math.round(abs(r))} mg/dL"
    fun fallAlert(c: Context, v: Int, r: Double, test: Boolean = false) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH_FALL) == null) nm.createNotificationChannel(NotificationChannel(CH_FALL, "Glucose falling quickly", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "A heads-up, not an alarm: glucose is dropping fast"; setSound(null, null); enableVibration(true); vibrationPattern = longArrayOf(0, 250, 150, 250)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        })
        val title = (if (test) "Test: " else "") + "Falling quickly: ${fmt(c, v)} ${unitName(c)} " + GlucoseLive.trend(readings(c))
        val eat = eatText(c, v)
        val text = "Down about ${rateText(c, r)} a minute." + (if (eat.isNotEmpty()) " $eat" else "")
        val full = PendingIntent.getActivity(c, 5, Intent(c, FallActivity::class.java).putExtra("v", v).putExtra("r", r).putExtra("test", test)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val screenOn = c.getSystemService(android.os.PowerManager::class.java).isInteractive
        val b = NotificationCompat.Builder(c, CH_FALL).setSmallIcon(R.drawable.ic_stat).setContentTitle(title.trim()).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setPriority(NotificationCompat.PRIORITY_HIGH).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_REMINDER).setAutoCancel(true).setTimeoutAfter(30 * MIN)
            .setContentIntent(PendingIntent.getActivity(c, 6, GlucoseHost.openIntent(c), PendingIntent.FLAG_IMMUTABLE))
        // screen off: the blue page (Android opens a full-screen intent right away on a dark screen); in use: just the notification
        if (!screenOn) b.setFullScreenIntent(full, true)
        try { NotificationManagerCompat.from(c).notify(NOTE_FALL, b.build()) } catch (_: SecurityException) {}
        if (test) try { c.startActivity(Intent(c, FallActivity::class.java).putExtra("v", v).putExtra("r", r).putExtra("test", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }

    // ---------- sugar to eat ----------
    // When glucose is under the level you want: (wanted - now) / how much 1 g of sugar raises you, plus extra while doing sports.
    // Your own numbers (eatTarget mg/dL, eatPerG mg/dL a gram, eatSport % extra); exact to 0.5 g or rounded up to whole grams.
    // "Doing sports now" turns itself off after the time chosen (sportUntil). Only a rule of thumb: the user sets the numbers.
    fun eatTarget(c: Context) = prefs(c).getInt("eatTarget", 100)
    fun eatPerG(c: Context) = prefs(c).getFloat("eatPerG", 3f)
    fun sporting(c: Context) = System.currentTimeMillis() < prefs(c).getLong("sportUntil", 0)
    fun eatGrams(c: Context, v: Int): Double? {
        val t = eatTarget(c); if (v <= 0 || v >= t) return null
        val g = (t - v) / eatPerG(c).toDouble() * (if (sporting(c)) 1 + prefs(c).getInt("eatSport", 50) / 100.0 else 1.0)
        return if (prefs(c).getBoolean("eatRound", true)) Math.ceil(g) else Math.round(g * 2) / 2.0
    }
    fun gramsText(g: Double) = if (g % 1.0 == 0.0) "${g.toInt()} g" else String.format(java.util.Locale.ROOT, "%.1f g", g)
    fun eatText(c: Context, v: Int): String {
        val g = eatGrams(c, v) ?: return ""
        return "Eat about ${gramsText(g)} of sugar to get to ${fmt(c, eatTarget(c))}" + (if (sporting(c)) " (with the extra for sports)." else ".")
    }

    // names (only) of apps with ongoing notifications that aren't CamAPS: shows CamAPS under another name if it has one
    fun otherApp(c: Context, pkg: String) {
        val l = (prefs(c).getString("others", "") ?: "").split(",").filter { it.isNotEmpty() && it != pkg }.toMutableList()
        l.add(0, pkg); prefs(c).edit().putString("others", l.take(8).joinToString(",")).apply()
    }
    // the last few CamAPS notifications as seen (for Settings → This phone: shows whether and what it reads)
    fun seen(c: Context, pkg: String, raw: String, v: Int?) {
        val a = try { JSONArray(prefs(c).getString("seen", "[]")) } catch (_: Exception) { JSONArray() }
        val l = (0 until a.length()).map { a.getJSONObject(it) }.toMutableList()
        l.add(JSONObject().put("t", System.currentTimeMillis()).put("pkg", pkg).put("raw", raw.take(200)).put("v", v ?: JSONObject.NULL))
        prefs(c).edit().putString("seen", JSONArray(l.takeLast(6)).toString()).apply()
    }
    // a CamAPS notification without a number we could read (shown in the settings, to see what went wrong)
    fun unreadable(c: Context, raw: String) = prefs(c).edit().putString("raw", raw.take(160)).putLong("rawAt", System.currentTimeMillis()).apply()

    // since when the readings have been above 250 without a break (null when the newest isn't)
    private fun highSince(l: List<Pair<Long, Int>>): Long? {
        if (l.isEmpty() || l.last().second <= HIGH) return null
        var t = l.last().first
        for (i in l.indices.reversed()) { if (l[i].second > HIGH) t = l[i].first else break }
        return t
    }
    // since when the readings have been under 70 without a break (null when the newest isn't)
    private fun lowSince(l: List<Pair<Long, Int>>): Long? {
        if (l.isEmpty() || l.last().second >= UNDER) return null
        var t = l.last().first
        for (i in l.indices.reversed()) { if (l[i].second < UNDER) t = l[i].first else break }
        return t
    }
    // ---------- your own alarms ----------
    // Alarms the user adds (Gluco → Your own alarms): a name, under or over a level, for some minutes (0 = at once), with its own sound.
    // They ring like the others (full screen, every few minutes, through silent mode) and stop by themselves when the value is back;
    // after Stop that alarm is quiet for the quiet time. Kept in prefs as "custom" (a JSON list, at most 10).
    // kind: level (under/over a level, for min minutes), fall, rise (value mg/dL a minute), predict (heading under level within min minutes),
    // flat (no change for min minutes: a stuck sensor), and from CamAPS FX's own data: reservoir (under value U), battery (pump under value %),
    // sensor (session ends in under value hours), pump (no pump contact for value minutes), dayins (insulin today over value U),
    // basalcut / basalboost (CamAPS has held back / added insulin for min minutes). quiet: minutes quiet after Stop (0 = the general time).
    data class Own(val id: String, val name: String, val below: Boolean, val level: Int, val min: Int,
                   val sound: String, val on: Boolean, val fallRate: Int, val popup: Boolean, val message: String, val screen: String,
                   val kind: String = if (fallRate > 0) "fall" else "level", val value: Double = 0.0, val quiet: Int = 0,
                   // where: "" everywhere, "at" only within placeR metres of the place, "away" only farther than that
                   val placeMode: String = "", val placeLat: Double = 0.0, val placeLon: Double = 0.0, val placeR: Int = 300, val placeName: String = "")
    val OWN_KINDS = listOf("level", "fall", "rise", "predict", "flat", "reservoir", "battery", "sensor", "pump", "dayins", "basalcut", "basalboost")
    private val DURATION_KINDS = setOf("level", "flat", "basalcut", "basalboost")
    private fun readOwn(o: JSONObject, id: String) = Own(id, o.optString("name", "My alarm").trim().ifEmpty { "My alarm" }.take(40),
        o.optBoolean("below"), o.optInt("level", 100).coerceIn(40, 400), o.optInt("min", 0).coerceIn(0, 240),
        o.optString("sound").takeIf { it in SOUNDS } ?: "trill", o.optBoolean("on", true),
        o.optInt("fallRate").coerceIn(0, 5), o.optBoolean("popup"), o.optString("message").trim().take(160),
        o.optString("screen").takeIf { it == "blue" || it == "dark" } ?: "standard",
        o.optString("kind").takeIf { it in OWN_KINDS } ?: if (o.optInt("fallRate") > 0) "fall" else "level",
        o.optDouble("value", 0.0).let { if (it.isNaN()) 0.0 else it }.coerceIn(0.0, 5000.0), o.optInt("quiet", 0).coerceIn(0, 720),
        o.optString("placeMode").takeIf { it == "at" || it == "away" } ?: "", o.optDouble("placeLat", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-90.0, 90.0) },
        o.optDouble("placeLon", 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(-180.0, 180.0) }, o.optInt("placeR", 300).coerceIn(50, 50_000), o.optString("placeName").trim().take(40))
    fun owns(c: Context): List<Own> = try {
        val a = JSONArray(prefs(c).getString("custom", "[]"))
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { readOwn(it, it.optString("id")) }.filter { it.id.isNotEmpty() }
    } catch (_: Exception) { emptyList() }
    private fun ownsJson(l: List<Own>) = JSONArray(l.map { JSONObject().put("id", it.id).put("name", it.name).put("below", it.below)
        .put("level", it.level).put("min", it.min).put("sound", it.sound).put("on", it.on).put("fallRate", it.fallRate)
        .put("popup", it.popup).put("message", it.message).put("screen", it.screen).put("kind", it.kind).put("value", it.value).put("quiet", it.quiet)
        .put("placeMode", it.placeMode).put("placeLat", it.placeLat).put("placeLon", it.placeLon).put("placeR", it.placeR).put("placeName", it.placeName) })
    // the own alarm that rings now (or null)
    fun ownNow(c: Context): Own? { val id = prefs(c).getString("customId", "") ?: ""; return if (id.isEmpty()) null else owns(c).find { it.id == id } }
    // since when the readings have been under (or over) a level without a break
    private fun since(l: List<Pair<Long, Int>>, below: Boolean, level: Int): Long? {
        val hit = { v: Int -> if (below) v < level else v > level }
        if (l.isEmpty() || !hit(l.last().second)) return null
        var t = l.last().first
        for (i in l.indices.reversed()) { if (hit(l[i].second)) t = l[i].first else break }
        return t
    }
    private fun checkOwn(c: Context, l: List<Pair<Long, Int>>, now: Long): Boolean {
        val p = prefs(c)
        for (o in owns(c)) {
            if (!o.on || !allowed(c, "custom_" + o.id, now) || !placeOk(c, o)) continue
            val s = ownSince(c, o, l) ?: continue
            if ((o.kind in DURATION_KINDS && now - s < o.min * MIN) || now < p.getLong("cq_" + o.id, 0)) continue
            if (mode(c, "custom_" + o.id, now) == "popup") {
                val channel = "custom_glucose_alerts"
                val nm = c.getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(NotificationChannel(channel, "Custom glucose alerts", NotificationManager.IMPORTANCE_HIGH))
                val alert = NotificationCompat.Builder(c, channel).setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(o.name).setContentText(listOf(ownText(c, o), o.message).filter { it.isNotBlank() }.joinToString(". "))
                    .setContentIntent(PendingIntent.getActivity(c, 6, GlucoseHost.openIntent(c), PendingIntent.FLAG_IMMUTABLE))
                    .setAutoCancel(true).build()
                try { NotificationManagerCompat.from(c).notify(o.id, NOTE_FALL, alert) } catch (_: SecurityException) {}
                p.edit().putLong("cq_" + o.id, now + ownQuiet(o) * MIN).apply()
                continue
            }
            start(c, l.last().second, s, low = (o.kind == "level" && o.below) || o.kind == "predict", own = o.id)
            return true
        }
        return false
    }
    // the place rule of an own alarm: when where the phone is isn't known, it counts as met (an alarm rather rings than not)
    private fun placeOk(c: Context, o: Own): Boolean {
        if (o.placeMode.isEmpty()) return true
        val here = GlucoseHost.where(c) ?: return true
        val d = FloatArray(1); android.location.Location.distanceBetween(here[0], here[1], o.placeLat, o.placeLon, d)
        return if (o.placeMode == "at") d[0] <= o.placeR else d[0] > o.placeR
    }
    private fun ownQuiet(o: Own) = if (o.quiet > 0) o.quiet else QUIET_MIN
    // since when the condition of an own alarm holds (null: it doesn't). The ones that need a minimum time return when it began.
    private fun ownSince(c: Context, o: Own, l: List<Pair<Long, Int>>): Long? {
        val now = System.currentTimeMillis()
        val fresh = l.isNotEmpty() && now - l.last().first <= 15 * MIN
        return when (o.kind) {
            "fall" -> { val rate = perMin(l) ?: return null; l.last().first.takeIf { rate <= -o.fallRate } }
            "rise" -> { val rate = perMin(l) ?: return null; l.last().first.takeIf { fresh && rate >= o.value } }
            "predict" -> {
                // the forecast (insulin, carbs, the loop's changes) when there is one, else the straight line of the last minutes
                val v = l.last().second
                val ahead = GlucoseHost.predict(c, o.min) ?: perMin(l)?.let { v + it * o.min } ?: return null
                l.last().first.takeIf { fresh && v > o.level && ahead <= o.level }
            }
            "flat" -> {
                if (!fresh) return null
                val v = l.last().second; var t = l.last().first
                for (i in l.indices.reversed()) { if (abs(l[i].second - v) <= 3) t = l[i].first else break }
                t.takeIf { now - it >= 0 && t < l.last().first }
            }
            "reservoir" -> GlucoseHost.camaps(c, "reservoirUnits")?.takeIf { it < o.value }?.let { now }
            "battery" -> GlucoseHost.camaps(c, "pumpBatteryPercent")?.takeIf { it < o.value }?.let { now }
            "sensor" -> GlucoseHost.camaps(c, "sensorEndsInMinutes")?.takeIf { it < o.value * 60 }?.let { now }
            "pump" -> GlucoseHost.camaps(c, "pumpContactMinutesAgo")?.takeIf { it >= o.value }?.let { now }
            "dayins" -> GlucoseHost.camaps(c, "insulinToday")?.takeIf { it > o.value }?.let { now }
            "basalcut" -> GlucoseHost.camaps(c, "basalCutMinutes")?.takeIf { it > 0 }?.let { now - it.toLong() * MIN }
            "basalboost" -> GlucoseHost.camaps(c, "basalBoostMinutes")?.takeIf { it > 0 }?.let { now - it.toLong() * MIN }
            else -> since(l, o.below, o.level)
        }
    }
    private fun num(v: Double) = if (v % 1.0 == 0.0) v.toLong().toString() else String.format(java.util.Locale.ROOT, "%.1f", v)
    fun ownText(c: Context, o: Own) = when (o.kind) {
        "fall" -> "Falling at least ${rateText(c, o.fallRate.toDouble())} per minute"
        "rise" -> "Rising at least ${rateText(c, o.value)} per minute"
        "predict" -> "Heading under ${fmt(c, o.level)} ${unitName(c)} within ${dur(o.min)}" + (GlucoseHost.predict(c, o.min)?.let { " (forecast ${fmt(c, it.toInt())})" } ?: "")
        "flat" -> "No change in the reading for ${dur(o.min)}: check the sensor"
        "reservoir" -> "Pump reservoir under ${num(o.value)} U"
        "battery" -> "Pump battery under ${num(o.value)} %"
        "sensor" -> "Sensor session ends in under ${num(o.value)} h"
        "pump" -> "No contact with the pump for ${dur(o.value.toInt())}"
        "dayins" -> "Insulin today over ${num(o.value)} U"
        "basalcut" -> "CamAPS has held back insulin for ${dur(o.min)}"
        "basalboost" -> "CamAPS has added insulin for ${dur(o.min)}"
        else -> (if (o.below) "Under " else "Over ") + "${fmt(c, o.level)} ${unitName(c)}" + if (o.min > 0) " for ${dur(o.min)}" else ""
    }

    // the reading about 30 minutes ago (20 to 40 minutes back), if there is one
    private fun ago(l: List<Pair<Long, Int>>, now: Long): Int? =
        l.filter { now - it.first in (DROP_MIN - 10) * MIN..(DROP_MIN + 10) * MIN }.minByOrNull { abs(now - it.first - DROP_MIN * MIN) }?.second

    private fun evaluate(c: Context, l: List<Pair<Long, Int>>, now: Long) {
        if (!on(c) || l.isEmpty()) return
        val p = prefs(c); val v = l.last().second
        applyCurrentMode(c, now)
        if (v < LOW) p.edit().putBoolean("episode", false).apply()
        if (alarming(c) && nodata(c)) finishRecovered(c, "Sensor readings are back", "Glucose is ${fmt(c, v)} ${unitName(c)} now.")
        val urgentDue = v < URGENT && now >= p.getLong("urgentQuietUntil", 0) && allowed(c, "urgent", now)
        val under = lowSince(l)
        val lowDue = under != null && now - under >= UNDER_MIN * MIN && now >= p.getLong("lowQuietUntil", 0) && allowed(c, "low", now)
        if (alarming(c)) {
            val own = ownNow(c)
            if ((urgentDue && !urgent(c)) || ((own != null || falling(c)) && lowDue)) {
                stop(c, quiet = false)
            } else {
                val recovered = if (falling(c)) (perMin(l) ?: 0.0) > -fallRate(c) else if (own != null) ownSince(c, own, l) == null else if (low(c)) v >= UNDER else v <= HIGH
                if (recovered) finishRecovered(c, "Glucose alarm stopped", "Glucose is ${fmt(c, v)} ${unitName(c)} now.")
                return
            }
        }
        if (urgentDue) { start(c, v, under ?: now, low = true, urgent = true); return }
        if (under != null && lowDue) { start(c, v, under, low = true); return }
        if (checkOwn(c, l, now)) return
        if (!p.getBoolean("alarmHigh", true) || v <= HIGH || now < p.getLong("quietUntil", 0) || !allowed(c, "high", now)) return
        val since = highSince(l) ?: return
        val long = p.getBoolean("episode", false) || now - since >= HOLD_MIN * MIN
        val before = ago(l, now)
        val dropping = before != null && before - v >= DROP
        if (long && !dropping) start(c, v, since)
    }

    // "Display over other apps": with it Android lets the alarm page open over whatever app is in use, not just as a banner
    private val COLOR = Regex("^#[0-9A-Fa-f]{6}$")
    // only known fields, sensible values: the alarm screen must always work, whatever was saved
    private fun cleanLook(o: JSONObject): JSONObject {
        val out = JSONObject()
        for (k in listOf("bg", "bg2", "fg", "button", "buttonText")) o.optString(k).takeIf { COLOR.matches(it) }?.let { out.put(k, it) }
        o.optString("blink").takeIf { it in listOf("none", "slow", "fast", "pulse") }?.let { out.put("blink", it) }
        o.optString("size").takeIf { it in listOf("s", "m", "l", "xl") }?.let { out.put("size", it) }
        for (k in listOf("title", "message", "stopText")) o.optString(k).trim().take(if (k == "message") 200 else 40).takeIf { it.isNotEmpty() }?.let { out.put(k, it) }
        for (k in listOf("showRule", "showEat", "showAgo", "showTrend", "showOpen", "showHint")) if (o.has(k)) out.put(k, o.optBoolean(k, true))
        o.optJSONArray("snooze")?.let { a -> out.put("snooze", JSONArray((0 until minOf(a.length(), 4)).map { a.optInt(it) }.filter { it in 1..720 }.distinct())) }
        return out
    }
    fun canOverlay(c: Context) = android.provider.Settings.canDrawOverlays(c)
    fun state(c: Context): JSONObject {
        val p = prefs(c); val l = readings(c); val now = System.currentTimeMillis()
        return JSONObject().put("on", on(c)).put("alarming", alarming(c) || testKey != null).put("dnd", p.getBoolean("dnd", true))
            .put("last", if (p.contains("last")) p.getInt("last", 0) else JSONObject.NULL).put("lastAt", p.getLong("lastAt", 0))
            .put("highSince", highSince(l) ?: JSONObject.NULL).put("lowSince", lowSince(l) ?: JSONObject.NULL)
            .put("lowQuietUntil", p.getLong("lowQuietUntil", 0)).put("kind", p.getString("kind", "high")).put("quietUntil", p.getLong("quietUntil", 0)).put("episode", p.getBoolean("episode", false))
            .put("raw", p.getString("raw", "")).put("rawAt", p.getLong("rawAt", 0)).put("listening", GlucoseListener.allowed(c)).put("now", now)
            .put("readings", JSONArray(l.filter { now - it.first < 5 * 60 * MIN }.map { JSONArray().put(it.first).put(it.second) }))
            .put("ago30", ago(l, now) ?: JSONObject.NULL)
            .put("seen", try { JSONArray(p.getString("seen", "[]")) } catch (_: Exception) { JSONArray() })
            .put("connectedAt", p.getLong("connectedAt", 0))
            .put("others", JSONArray((p.getString("others", "") ?: "").split(",").filter { it.isNotEmpty() }))
            .put("rules", JSONObject().put("high", HIGH).put("hold", HOLD_MIN).put("drop", DROP).put("dropMin", DROP_MIN).put("quiet", QUIET_MIN).put("low", LOW).put("under", UNDER).put("underMin", UNDER_MIN).put("urgent", URGENT).put("urgentQuiet", URGENT_QUIET_MIN).put("nodata", NODATA_MIN))
            .put("defaults", JSONObject().put("high", DEF_HIGH).put("hold", DEF_HOLD).put("under", DEF_UNDER).put("underMin", DEF_UNDER_MIN).put("urgent", DEF_URGENT).put("nodata", DEF_NODATA))
            .put("ownLevels", LEVEL_KEYS.any { p.contains(it) })
            .put("alarmHigh", p.getBoolean("alarmHigh", true)).put("alarmNodata", p.getBoolean("alarmNodata", true)).put("vibrate", p.getBoolean("vibrate", true)).put("keyStop", p.getBoolean("keyStop", true))
            .put("repeat", REPEAT_MIN).put("quiet", QUIET_MIN)
            .put("custom", ownsJson(owns(c))).put("looks", try { JSONObject(p.getString("looks", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }).put("customNow", ownNow(c)?.takeIf { alarming(c) }?.id ?: JSONObject.NULL)
            .put("alarmHours", hoursJson(c)).put("alarmModes", modesJson(c))
            .put("fallOn", fallOn(c)).put("fallRate", fallRate(c)).put("perMin", perMin(l) ?: JSONObject.NULL)
            .put("sugarEatenAt", p.getLong("sugarEatenAt", 0)).put("eatTarget", eatTarget(c)).put("eatPerG", eatPerG(c).toDouble()).put("eatSport", p.getInt("eatSport", 50)).put("eatRound", p.getBoolean("eatRound", true))
            .put("sportUntil", p.getLong("sportUntil", 0)).put("sportLen", p.getInt("sportLen", 60)).put("eatG", if (p.contains("last")) eatGrams(c, p.getInt("last", 0)) ?: JSONObject.NULL else JSONObject.NULL)
            .put("soundHigh", sound(c, false)).put("soundLow", sound(c, true)).put("volHigh", volume(c, false)).put("volLow", volume(c, true)).put("sounds", JSONObject(SOUNDS as Map<*, *>))
            .put("insulin", JSONArray(insulinDoses(c).filter { now - it.first < 6 * 60 * MIN }.map { JSONArray().put(it.first).put(it.second) }))
            .put("live", p.getBoolean("live", true)).put("urgentNow", urgent(c)).put("urgentQuietUntil", p.getLong("urgentQuietUntil", 0))
    }
    @Synchronized fun set(c: Context, j: JSONObject) {
        val e = prefs(c).edit()
        j.optJSONObject("alarmHours")?.let { update ->
            val key = update.optString("key")
            if (key in alarmKeys(c)) {
                for ((field, prefix) in listOf("inside" to "modeIn_", "outside" to "modeOut_")) {
                    val choice = update.optString(field)
                    if (choice in listOf("off", "sound", "silent") || (choice == "popup" && defaultMode(c, key) == "popup"))
                        e.putString(prefix + key, choice)
                }
                if (update.optBoolean("allDay")) e.remove("hoursStart_$key").remove("hoursEnd_$key")
                else {
                    val start = update.optInt("start", -1); val end = update.optInt("end", -1)
                    if (start in 0..1439 && end in 0..1439 && start != end)
                        e.putInt("hoursStart_$key", start).putInt("hoursEnd_$key", end)
                }
            }
        }
        j.optJSONObject("look")?.let { u ->
            val key = u.optString("key")
            if (key in alarmKeys(c)) {
                val all = try { JSONObject(prefs(c).getString("looks", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
                val look = u.optJSONObject("look")
                if (look == null) all.remove(key) else all.put(key, cleanLook(look))
                e.putString("looks", all.toString())
            }
        }
        if (j.has("on")) { e.putBoolean("on", j.getBoolean("on")); if (!j.getBoolean("on")) e.putBoolean("episode", false) }
        if (j.has("dnd")) e.putBoolean("dnd", j.getBoolean("dnd"))
        for (k in listOf("alarmHigh", "alarmNodata", "vibrate", "keyStop", "fallOn", "eatRound")) if (j.has(k)) e.putBoolean(k, j.getBoolean(k))
        // your own alarms: the whole list (at most 10)
        j.optJSONArray("custom")?.let { a ->
            val l = (0 until minOf(a.length(), 10)).mapNotNull { a.optJSONObject(it) }.map { o ->
                readOwn(o, o.optString("id").ifEmpty { java.util.UUID.randomUUID().toString().take(8) }.take(16))
            }
            e.putString("custom", ownsJson(l).toString())
            for (old in owns(c)) if (l.none { it.id == old.id })
                e.remove("hoursStart_custom_" + old.id).remove("hoursEnd_custom_" + old.id).remove("modeIn_custom_" + old.id).remove("modeOut_custom_" + old.id)
        }
        if (j.has("fallRate")) e.putInt("fallRate", j.optInt("fallRate", 2).coerceIn(1, 5))
        if (j.has("eatTarget")) e.putInt("eatTarget", j.optInt("eatTarget", 100).coerceIn(70, 200))
        if (j.has("eatPerG")) e.putFloat("eatPerG", j.optDouble("eatPerG", 3.0).toFloat().coerceIn(0.5f, 20f))
        if (j.has("eatSport")) e.putInt("eatSport", j.optInt("eatSport", 50).coerceIn(0, 300))
        // doing sports now: for that many minutes (0 = stop); sportLen: the length last chosen on the bar (15 min to 10 h)
        if (j.has("sportLen")) e.putInt("sportLen", j.optInt("sportLen", 60).coerceIn(15, 600))
        if (j.has("sport")) e.putLong("sportUntil", if (j.optInt("sport", 0) > 0) System.currentTimeMillis() + j.optInt("sport").coerceAtMost(600) * MIN else 0)
        if (j.has("repeat")) e.putInt("tRepeat", j.optInt("repeat", DEF_REPEAT).coerceIn(2, 30))
        if (j.has("quiet")) e.putInt("tQuiet", j.optInt("quiet", DEF_QUIET).coerceIn(15, 240))
        if (j.has("live")) e.putBoolean("live", j.getBoolean("live"))
        // the look of the always-on number, units, and where readings go on the PC (Albatross Gluco)
        for (k in listOf("aod", "aodColour", "aodArrow", "aodTime", "aodShift")) if (j.has(k)) e.putBoolean(k, j.getBoolean(k))
        for (k in listOf("aodSize", "unit", "hook")) if (j.has(k)) e.putString(k, j.getString(k))
        if (j.has("aodY")) e.putInt("aodY", j.getInt("aodY").coerceIn(5, 90))
        if (j.optString("hookOffer").startsWith("https://") && (prefs(c).getString("hook", "") ?: "").isEmpty()) e.putString("hook", j.getString("hookOffer"))
        if (j.has("hook") || j.has("hookOffer")) e.putLong("pcAt", 0).putString("pcErr", "")
        // the history Albatross had, so the trend arrow works at once (merged by time, the last 5 hours)
        j.optJSONArray("seed")?.let { a ->
            val now = System.currentTimeMillis(); val have = readings(c).associate { it.first to it.second }.toMutableMap()
            for (i in 0 until a.length()) { val x = a.optJSONArray(i) ?: continue; val t = x.optLong(0); val v = x.optInt(1); if (now - t < 5 * 60 * MIN && v in 20..600) have.putIfAbsent(t, v) }
            e.putString("readings", JSONArray(have.toSortedMap().map { JSONArray().put(it.key).put(it.value) }).toString())
        }
        if (j.has("aodDim")) e.putInt("aodDim", j.getInt("aodDim").coerceIn(20, 100))
        for (k in listOf("soundHigh", "soundLow")) if (j.optString(k) in SOUNDS) e.putString(k, j.getString(k))
        for (k in listOf("volHigh", "volLow")) if (j.has(k)) e.putInt(k, j.optInt(k, 100).coerceIn(10, 100))
        if (j.has("volHigh") || j.has("volLow")) e.apply()                // Listen right after a change plays at the new volume
        if (j.optString("soundPreview") in SOUNDS) preview(c, j.getString("soundPreview"), j.optBoolean("previewLow"))
        // the user's own levels (mg/dL and minutes), kept sensible: urgent < low < high, with room between them
        j.optJSONObject("levels")?.let { t ->
            if (t.optBoolean("reset")) (LEVEL_KEYS + listOf("tQuiet", "tRepeat")).forEach { e.remove(it) }
            else {
                val urgent = t.optInt("urgent", URGENT).coerceIn(40, 70)
                val under = t.optInt("under", UNDER).coerceIn(50, 120).coerceAtLeast(urgent + 5)
                val high = t.optInt("high", HIGH).coerceIn(140, 400).coerceAtLeast(under + 40)
                e.putInt("tUrgent", urgent).putInt("tUnder", under).putInt("tHigh", high)
                    .putInt("tHold", t.optInt("hold", HOLD_MIN).coerceIn(0, 480)).putInt("tUnderMin", t.optInt("underMin", UNDER_MIN).coerceIn(0, 240))
                    .putInt("tNodata", t.optInt("nodata", NODATA_MIN).coerceIn(30, 480))
            }
        }
        e.apply()
        if (j.optBoolean("testFall")) test(c, key = "fall")
        prefs(c)                                               // the new levels count at once
        if (j.has("live") || j.has("on")) { val p = prefs(c); if (GlucoseLive.on(c) && p.contains("last")) GlucoseLive.show(c, p.getInt("last", 0), readings(c), p.getLong("lastAt", 0)) else GlucoseLive.hide(c) }
        if (j.has("on") && !j.getBoolean("on")) { stop(c, quiet = false); cancel(c, "stale") }
        if (alarming(c)) {
            val key = ringingKey(c)
            val disabled = when (key) {
                "high" -> !prefs(c).getBoolean("alarmHigh", true)
                "nodata" -> !prefs(c).getBoolean("alarmNodata", true)
                "fall" -> !fallOn(c)
                else -> key.startsWith("custom_") && ownNow(c)?.on != true
            }
            if (disabled) stop(c, quiet = false)
        }
        if (testKey == "high" && j.has("alarmHigh") && !j.getBoolean("alarmHigh")) finishTest(c)
        if (j.has("alarmHours")) hoursChanged(c)
        GlucoseHost.changed(c, preview = j.has("aodPreview"))
    }

    // ---------- ringing ----------
    private fun start(c: Context, v: Int, since: Long, low: Boolean = false, urgent: Boolean = false, nodata: Boolean = false, own: String = "", fall: Boolean = false) {
        if (testKey != null) finishTest(c)
        val e = prefs(c).edit().putString("customId", own).putBoolean("alarming", true).putString("kind", if (fall) "fall" else if (nodata) "nodata" else if (low) "low" else "high").putBoolean("urgent", urgent).putInt("alarmV", v).putLong("alarmSince", since)
        if (!low && !nodata && !fall && own.isEmpty()) e.putBoolean("episode", true)
        e.apply()
        ringNow(c)
    }
    @Volatile private var testKey: String? = null
    @Volatile private var silentTest = false
    val testLow get() = testKey == "low"
    fun silentAlarmActive(c: Context) = if (alarming(c)) prefs(c).getBoolean("silentNow", false) else silentTest
    private fun endPresentation(c: Context) {
        SilentAlarm.stop(c)
        hush(c)
        NotificationManagerCompat.from(c).cancel(NOTE_ALARM)
        c.sendBroadcast(Intent(AlarmActivity.CLOSE).setPackage(c.packageName))
    }
    private var highWorker: Thread? = null
    fun highSoundActive(c: Context) = GlucoseHost.notificationOnlyHigh && (testKey == "high" ||
        (alarming(c) && ringingKey(c) == "high" &&
            allowed(c, "high", System.currentTimeMillis())))

    @Synchronized private fun repeatHigh(context: Context) {
        if (highWorker != null) return
        val c = context.applicationContext
        highWorker = Thread {
            try {
                while (highSoundActive(c) && !silentAlarmActive(c)) {
                    try { play(c, lowSound = false, repeatHighSound = true) } catch (_: Exception) {}
                    Thread.sleep(500)
                }
            } catch (_: Exception) {
            } finally {
                synchronized(this) {
                    highWorker = null
                    // A new alarm can start while the previous sound is winding down.
                    if (highSoundActive(c) && !silentAlarmActive(c)) repeatHigh(c)
                }
            }
        }.also { it.start() }
    }

    fun volumeShortcut(c: Context, down: Boolean): Boolean {
        if ((!highSoundActive(c) && !silentAlarmActive(c)) || !prefs(c).getBoolean("keyStop", true)) return false
        if (down && alarming(c) && low(c) && ownNow(c) == null)
            prefs(c).edit().putLong("sugarEatenAt", System.currentTimeMillis()).apply()
        stop(c)
        return true
    }

    @Synchronized fun finishTest(c: Context) {
        silentTest = false
        testKey = null
        if (alarming(c)) return
        endPresentation(c)
    }

    // called now and then every 5 minutes (GlucoseReceiver) until it is stopped
    fun ringNow(c: Context, async: Boolean = true) {
        synchronized(this) {
            if (!alarming(c)) return
            val presentation = mode(c, ringingKey(c), System.currentTimeMillis())
            if (presentation == "off" || presentation == "popup") { stop(c, quiet = false); return }
            val silent = presentation == "silent"
            if (silent != silentAlarmActive(c)) {
                prefs(c).edit().putBoolean("silentNow", silent).apply()
                endPresentation(c)
            }
            schedule(c, "ring", System.currentTimeMillis() + REPEAT_MIN * MIN)
            showAlarm(c)
            if (silent) { SilentAlarm.start(c, false); return }
            if (highSoundActive(c)) { repeatHigh(c); return }
        }
        if (async) Thread { try { play(c) } catch (_: Exception) {} }.start() else try { play(c) } catch (_: Exception) {}
    }
    // Stop with its own quiet time (the alarm screen's snooze buttons): minutes until that alarm may ring again
    @Synchronized fun snooze(c: Context, minutes: Int) {
        val key = ringingKey(c); val own = ownNow(c); val now = System.currentTimeMillis(); val m = minutes.coerceIn(1, 720)
        stop(c)
        val e = prefs(c).edit()
        if (own != null) e.putLong("cq_" + own.id, now + m * MIN)
        else e.putLong(when (key) { "urgent" -> "urgentQuietUntil"; "low" -> "lowQuietUntil"; "nodata" -> "nodataQuietUntil"; "fall" -> "fallQuietUntil"; else -> "quietUntil" }, now + m * MIN)
        e.apply()
    }
    // How each alarm's screen looks, designed in Gluco (Your alarm screens): key (high, low, urgent, nodata, fall, custom_<id>) -> look
    fun look(c: Context, key: String): JSONObject? = try { JSONObject(prefs(c).getString("looks", "{}") ?: "{}").optJSONObject(key) } catch (_: Exception) { null }
    @Synchronized fun stop(c: Context, quiet: Boolean = true) {
        if (testKey != null && !alarming(c)) { finishTest(c); return }
        val e = prefs(c).edit().putBoolean("alarming", false).remove("silentNow")
        val own = ownNow(c); e.remove("customId")
        if (quiet && own != null) e.putLong("cq_" + own.id, System.currentTimeMillis() + ownQuiet(own) * MIN)     // that own alarm is quiet now
        else if (quiet) {
            val now = System.currentTimeMillis()
            if (urgent(c)) { e.putLong("urgentQuietUntil", now + URGENT_QUIET_MIN * MIN); e.putLong("lowQuietUntil", maxOf(prefs(c).getLong("lowQuietUntil", 0), now + URGENT_QUIET_MIN * MIN)) }
            else if (falling(c)) e.putLong("fallQuietUntil", now + 30 * MIN)
            else e.putLong(if (nodata(c)) "nodataQuietUntil" else if (low(c)) "lowQuietUntil" else "quietUntil", now + QUIET_MIN * MIN)
        }
        e.apply()
        cancel(c, "ring")
        endPresentation(c)
    }

    private fun finishRecovered(c: Context, title: String, text: String) {
        val silent = silentAlarmActive(c)
        stop(c, quiet = false)
        if (!silent) { GlucoseHost.note(c, title, text, NOTE_STALE + 1); return }
        val note = NotificationCompat.Builder(c, SilentAlarm.channel(c)).setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title).setContentText(text).setSilent(true).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(c, 7, GlucoseHost.openIntent(c), PendingIntent.FLAG_IMMUTABLE)).build()
        try { NotificationManagerCompat.from(c).notify(NOTE_STALE + 1, note) } catch (_: SecurityException) {}
    }
    // after a restart of the phone: keep ringing, keep watching for missing readings
    fun resume(c: Context) {
        UpdateNotice.start(c)    // after a restart: the "update ready" check again
        if (!GlucoseHost.active(c)) { GlucoseLive.hide(c); cancel(c, "stale"); if (alarming(c)) stop(c, quiet = false); return }
        planHours(c, System.currentTimeMillis())
        if (alarming(c)) ringNow(c)
        val p = prefs(c); if (GlucoseLive.on(c) && p.contains("last")) GlucoseLive.show(c, p.getInt("last", 0), readings(c), p.getLong("lastAt", 0))   // after a restart: back on the lock screen
        if (on(c)) schedule(c, "stale", maxOf(System.currentTimeMillis() + MIN, prefs(c).getLong("lastAt", 0) + STALE_MIN * MIN))
    }
    @Synchronized fun test(c: Context, low: Boolean = false, key: String = if (low) "low" else "high") {
        if (alarming(c)) return
        if (testKey != null) finishTest(c)
        val presentation = mode(c, key, System.currentTimeMillis())
        if (presentation == "off") return
        if (presentation == "popup" && key == "fall") {
            fallAlert(c, prefs(c).getInt("last", 110), -fallRate(c).toDouble(), test = true)
            return
        }
        silentTest = presentation == "silent"
        testKey = key
        showAlarm(c, test = true, testLow = low)
        if (silentTest) SilentAlarm.start(c, true) else if (highSoundActive(c)) repeatHigh(c) else Thread { try { play(c, low) } catch (_: Exception) {} }.start()
    }

    @Synchronized fun stale(c: Context) {
        if (!on(c) || !GlucoseHost.active(c)) return
        val at = prefs(c).getLong("lastAt", 0)
        if (System.currentTimeMillis() - at < STALE_MIN * MIN - MIN) return
        if (at > 0) GlucoseLive.show(c, prefs(c).getInt("last", 0), readings(c), at)    // the lock screen says the value is old
        channels(c)
        val text = if (at == 0L) "No glucose reading from CamAPS FX yet. Is its notification on, and notification access allowed?"
            else "No glucose reading from CamAPS FX for ${(System.currentTimeMillis() - at) / MIN} minutes. The diabetes alarm can't watch until readings come again."
        val n = NotificationCompat.Builder(c, CH_INFO).setSmallIcon(R.drawable.ic_stat).setContentTitle("Diabetes alarm: no readings")
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(c, 7, GlucoseHost.openIntent(c), PendingIntent.FLAG_IMMUTABLE)).build()
        val now = System.currentTimeMillis(); val p = prefs(c)
        if (allowed(c, "nodata", now)) {
            if (mode(c, "nodata", now) != "silent") try { NotificationManagerCompat.from(c).notify(NOTE_STALE, n) } catch (_: SecurityException) {}
            if (at > 0 && p.getBoolean("alarmNodata", true) && now - at >= NODATA_MIN * MIN - MIN && !alarming(c) && now >= p.getLong("nodataQuietUntil", 0)) start(c, p.getInt("last", 0), at, nodata = true)
        }
        // and again while nothing comes: every 20 minutes, and exactly when the 2 hours are up
        val due = at + NODATA_MIN * MIN
        schedule(c, "stale", if (at > 0 && due > now + MIN && due < now + STALE_MIN * MIN) due else now + STALE_MIN * MIN)
    }

    private fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) nm.createNotificationChannel(NotificationChannel(CH, "Diabetes alarm", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "High glucose: the full-screen Stop alarm"; setSound(null, null); enableVibration(false); lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            try { setBypassDnd(true) } catch (_: Exception) {}
        })
        if (nm.getNotificationChannel(CH_INFO) == null) nm.createNotificationChannel(NotificationChannel(CH_INFO, "Diabetes alarm: notes", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Missing readings" })
    }
    private fun showAlarm(c: Context, test: Boolean = false, testLow: Boolean = false, quietly: Boolean = false) {
        channels(c)
        val lo = if (test) testLow else low(c); val nd = !test && nodata(c); val now = nowText(c)
        val gone = (System.currentTimeMillis() - prefs(c).getLong("lastAt", 0)) / MIN
        val own = if (test || nd) null else ownNow(c)
        val silent = silentAlarmActive(c)
        val screenless = GlucoseHost.notificationOnlyHigh && (if (test) testKey == "high" else ringingKey(c) == "high")
        val text = if (own != null) ownText(c, own) + "." else if (!test && falling(c)) "Glucose is falling at least ${rateText(c, fallRate(c).toDouble())} per minute." else if (nd) "No reading from CamAPS FX for ${gone / 60} h ${gone % 60} min. Check the sensor and CamAPS FX." else if (test) "This is a test of the diabetes alarm." else if (lo && urgent(c)) "Under ${fmt(c, URGENT)} ${unitName(c)}: urgent low. Eat or drink something sugary now." else if (lo) "Under ${fmt(c, UNDER)} ${unitName(c)}" + (if (UNDER_MIN > 0) " for ${dur(UNDER_MIN)}." else ".") else "Above ${fmt(c, HIGH)} ${unitName(c)}" + (if (HOLD_MIN > 0) " for ${dur(HOLD_MIN)}" else "") + " and not coming down."
        val full = PendingIntent.getActivity(c, 1, Intent(c, AlarmActivity::class.java).putExtra("test", test).putExtra("low", lo).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopPi = PendingIntent.getBroadcast(c, 2, Intent(c, GlucoseReceiver::class.java).setAction(if (test) "testdone" else "stop"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // the banner Android shows while the phone is in use is small and doesn't expand by itself: so the number is drawn large in it
        val kind = if (own != null) own.name else if (!test && falling(c)) "Falling quickly" else if (nd) "No sensor reading" else if (test) "Test: glucose alarm" else if (lo && urgent(c)) "Urgent low" else if (lo) "Glucose low" else "Glucose high"
        val pv = prefs(c).getInt("last", prefs(c).getInt("alarmV", 0))
        val rv = android.widget.RemoteViews(c.packageName, R.layout.glu_alarm_note).apply {
            setTextViewText(R.id.glu_v, if (pv > 0) "${fmt(c, pv)} ${GlucoseLive.trend(readings(c))}".trim() else "—")
            setTextColor(R.id.glu_v, if (nd) android.graphics.Color.rgb(140, 140, 140) else if (lo || (test && testLow)) android.graphics.Color.rgb(217, 48, 37) else android.graphics.Color.rgb(227, 116, 0))
            setTextViewText(R.id.glu_t, kind + " · " + unitName(c) + if (nd && now.isNotEmpty()) " (last reading)" else "")
            setTextViewText(R.id.glu_s, text)
        }
        val n = NotificationCompat.Builder(c, if (silent) SilentAlarm.channel(c) else CH).setSmallIcon(R.drawable.ic_stat).setContentTitle(if (now.isNotEmpty()) "$now · $kind" else kind)
            .setOnlyAlertOnce(quietly)
            .setContentText(text).setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(rv).setCustomBigContentView(rv).setCustomHeadsUpContentView(rv)
            .setCategory(NotificationCompat.CATEGORY_ALARM).setPriority(NotificationCompat.PRIORITY_MAX).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(!test || screenless || silent).setAutoCancel(test && !screenless && !silent)
            .apply {
                if (silent) {
                    setSilent(true)
                    setContentIntent(PendingIntent.getActivity(c, 10, SilentAlarm.intent(c, test), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                } else if (screenless) setContentIntent(PendingIntent.getActivity(c, 9, GlucoseHost.openIntent(c), PendingIntent.FLAG_IMMUTABLE))
                else { setFullScreenIntent(full, true); setContentIntent(full) }
            }
            .addAction(0, "Stop alarm", stopPi).build()
        try { NotificationManagerCompat.from(c).notify(NOTE_ALARM, n) } catch (_: SecurityException) {}
        // Android shows a full-screen intent only on a locked or dark screen; while the phone is in use it is just a banner. So the page
        // is opened directly too: Android allows that when Albatross Gluco's always-on service is on, or the app is open (else it is ignored)
        if (!quietly && !screenless && !silent) try { c.startActivity(Intent(c, AlarmActivity::class.java).putExtra("test", test).putExtra("low", lo).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)) } catch (_: Exception) {}
    }

    // The alarm sounds, picked separately for the high alarm (and no sensor) and the low ones (Albatross → This phone → Diabetes
    // alarm → When it rings): five rising notes (the first one), beeps, a siren, a chime, or the phone's own alarm tone.
    val SOUNDS = linkedMapOf("trill" to "Rising trill", "beeps" to "Beeps", "siren" to "Siren", "chime" to "Chime", "phone" to "The phone's alarm tone")
    // how loud, in % of the phone's alarm volume range (10 to 100, 100 = as loud as it goes, the default)
    fun volume(c: Context, low: Boolean) = prefs(c).getInt(if (low) "volLow" else "volHigh", 100).coerceIn(10, 100)
    fun sound(c: Context, low: Boolean) = ownNow(c)?.takeIf { alarming(c) }?.sound ?: prefs(c).getString(if (low) "soundLow" else "soundHigh", "trill")?.takeIf { it in SOUNDS } ?: "trill"
    // the sound as samples (44.1 kHz); "phone" plays the phone's alarm tone instead
    private fun pcmFor(name: String, rate: Int): ShortArray {
        fun tone(out: ShortArray, off: Int, len: Int, f: (Double) -> Double, amp: (Int) -> Double, bright: Boolean = true) {
            var ph = 0.0
            for (i in 0 until len) { if (off + i >= out.size) break
                ph += 2 * PI * f(i.toDouble() / rate) / rate
                val sv = if (bright) sin(ph) * 0.6 + sin(2 * ph) * 0.25 + sin(3 * ph) * 0.15 else sin(ph) * 0.8 + sin(2 * ph) * 0.2
                out[off + i] = (sv * amp(i) * 0.9 * Short.MAX_VALUE).toInt().toShort() }
        }
        val edge = { len: Int -> { i: Int -> min(1.0, i / (rate * 0.003)) * min(1.0, (len - i) / (rate * 0.006)) } }
        return when (name) {
            "beeps" -> { val on = (rate * 0.11).toInt(); val off = (rate * 0.09).toInt(); val group = 4 * (on + off); val pause = (rate * 0.35).toInt()
                ShortArray(group * 2 + pause).also { o -> for (g in 0 until 2) for (k in 0 until 4) tone(o, g * (group + pause) + k * (on + off), on, { 1046.5 }, edge(on)) } }
            "siren" -> { val len = (rate * 1.4).toInt()
                ShortArray(len * 2).also { o -> for (r in 0 until 2) tone(o, r * len, len, { t -> 650.0 + 550.0 * (0.5 - 0.5 * kotlin.math.cos(2 * PI * t / 1.4)) }, edge(len)) } }
            "chime" -> { val len = (rate * 0.55).toInt(); val notes = doubleArrayOf(1318.5, 1046.5, 784.0)
                ShortArray(len * 3 + (rate * 0.6).toInt()).also { o -> for ((k, fr) in notes.withIndex()) tone(o, k * len, (len * 1.8).toInt(), { fr }, { i -> min(1.0, i / (rate * 0.004)) * kotlin.math.exp(-i / (rate * 0.32)) }, bright = false) } }
            else -> {   // trill: the five steps (C D E F G) as one fast trill up, twice: "bripp, bripp"
                val notes = doubleArrayOf(523.25, 587.33, 659.25, 698.46, 783.99); val noteLen = (rate * 0.035).toInt(); val pause = (rate * 0.12).toInt(); val once = notes.size * noteLen
                ShortArray(once * 2 + pause).also { o -> for (r in 0 until 2) for ((k, fr) in notes.withIndex()) tone(o, r * (once + pause) + k * noteLen, noteLen, { fr }, edge(noteLen)) } }
        }
    }
    // the chosen sound at the chosen volume, then three vibrations; on the alarm sound, and through Do not disturb if allowed.
    // preview: just this sound (Listen in the settings), at its volume, without vibrating
    private val playing = java.util.concurrent.atomic.AtomicBoolean(false)
    // what sounds right now, so Stop (or a press of power / volume) silences it at once instead of letting it finish
    @Volatile private var track: AudioTrack? = null; @Volatile private var player: android.media.MediaPlayer? = null; @Volatile private var cut = false
    private fun vibrator(c: Context) = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(VibratorManager::class.java).defaultVibrator else @Suppress("DEPRECATION") c.getSystemService(Vibrator::class.java)
    fun hush(c: Context) {
        if (!playing.get()) return
        cut = true
        try { track?.pause(); track?.flush() } catch (_: Exception) {}
        try { player?.stop() } catch (_: Exception) {}
        try { vibrator(c).cancel() } catch (_: Exception) {}
    }
    private fun nap(ms: Long) { val end = System.currentTimeMillis() + ms; while (!cut && System.currentTimeMillis() < end) Thread.sleep(50) }
    fun preview(c: Context, name: String, low: Boolean = false) { if (name in SOUNDS) Thread { try { play(c, low, name) } catch (_: Exception) {} }.start() }
    private fun play(c: Context, lowSound: Boolean = low(c), preview: String? = null, repeatHighSound: Boolean = false) {
        if (!playing.compareAndSet(false, true)) return
        cut = false
        if ((preview == null && (silentAlarmActive(c) || (!alarming(c) && testKey == null))) || (repeatHighSound && !highSoundActive(c))) {
            playing.set(false)
            return
        }
        val am = c.getSystemService(AudioManager::class.java)
        val nm = c.getSystemService(NotificationManager::class.java)
        val vol = am.getStreamVolume(AudioManager.STREAM_ALARM)
        var filter = -1
        try {
            if (preview == null && prefs(c).getBoolean("dnd", true) && nm.isNotificationPolicyAccessGranted && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) {
                filter = nm.currentInterruptionFilter; nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            }
            try { val mx = am.getStreamMaxVolume(AudioManager.STREAM_ALARM); am.setStreamVolume(AudioManager.STREAM_ALARM, maxOf(1, Math.round(mx * volume(c, lowSound) / 100f)), 0) } catch (_: Exception) {}
            val name = preview ?: sound(c, lowSound)
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            if (name == "phone") {
                // the phone's own alarm tone, for about 5 seconds (a phone without one: the trill)
                val uri = android.media.RingtoneManager.getActualDefaultRingtoneUri(c, android.media.RingtoneManager.TYPE_ALARM)
                    ?: android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM)
                val mp = try { android.media.MediaPlayer().apply { setAudioAttributes(attrs); setDataSource(c, uri); isLooping = true; prepare(); start() } } catch (_: Exception) { null }
                if (mp != null) { player = mp; nap(5000); player = null; try { mp.stop() } catch (_: Exception) {}; mp.release() }
                else play2(c, attrs, pcmFor("trill", 44100), 44100)
            } else play2(c, attrs, pcmFor(name, 44100), 44100)
            if (cut || preview != null || !prefs(c).getBoolean("vibrate", true)) return
            @Suppress("DEPRECATION") vibrator(c).vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 300, 600, 300, 600), -1),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
            nap(2600)
        } finally {
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, vol, 0) } catch (_: Exception) {}
            if (filter > 0) try { nm.setInterruptionFilter(filter) } catch (_: Exception) {}
            playing.set(false)
        }
    }

    private fun play2(c: Context, attrs: AudioAttributes, pcm: ShortArray, rate: Int) {
        val track = AudioTrack.Builder().setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
        if (cut) { track.release(); return }
        track.write(pcm, 0, pcm.size); this.track = track; track.play()
        nap(pcm.size * 1000L / rate + 150)
        this.track = null; track.release()
    }

    // ---------- timers (exact, also in battery saving) ----------
    private fun pi(c: Context, what: String) = PendingIntent.getBroadcast(c, what.hashCode(), Intent(c, GlucoseReceiver::class.java).setAction(what),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun canExact(c: Context) = Build.VERSION.SDK_INT < 31 || c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    private fun schedule(c: Context, what: String, at: Long) {
        val am = c.getSystemService(AlarmManager::class.java)
        try { if (canExact(c)) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c, what)) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c, what)) }
        catch (_: SecurityException) { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c, what)) }
    }
    private fun cancel(c: Context, what: String) = c.getSystemService(AlarmManager::class.java).cancel(pi(c, what))
}

class GlucoseReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            "hours", Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> Glucose.hoursChanged(c)
            "ring" -> { val done = goAsync(); Thread { try { Glucose.ringNow(c, false) } finally { done.finish() } }.start() }
            "stale" -> Glucose.stale(c)
            "stop" -> Glucose.stop(c)
            "testdone" -> Glucose.finishTest(c)
        }
    }
}

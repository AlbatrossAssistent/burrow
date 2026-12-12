package io.github.albatrossassistent.gluco

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.roundToInt

/** One time the patient used CamAPS's meal/bolus screens: what was typed, what CamAPS suggested and what was finally set. */
internal class EntrySession(val start: Long) {
    var last = start
    var end = start
    var carbsKey: String? = null
    var carbsFirst: Double? = null
    var carbs: Double? = null
    var calculated: Double? = null     // the units CamAPS worked out for the carbs shown at that moment
    var units: Double? = null          // the units on the screen last (calculator or bolus review)
    var confirmed = false              // the Information panel or the graph later showed it as given
    var deliveredAt: Long? = null
    var awaitCalc = true
    val seen = mutableMapOf<String, Double>()
    val trail = mutableListOf<Triple<Long, String, Double>>()   // every change of a number, in order
    /** the calculator's lines as last shown: label -> (amount, units), e.g. "Glukose" -> (180, -1.0) */
    val parts = LinkedHashMap<String, Pair<Double?, Double?>>()

    val kind: String get() = when {
        units != null && carbs != null -> "meal"
        units != null -> "correction"
        carbsKey == "hypoTreatmentFormGrams" -> "hypoTreatment"
        carbsKey == "slowMealFormGrams" -> "slowMeal"
        else -> "meal"
    }
    /** Units the patient changed on top of CamAPS's suggestion (negative: took some off). Null when no suggestion was seen. */
    val addedByPatient: Double? get() {
        val u = units ?: return null; val c = calculated ?: return null
        return ((u - c) * 20).roundToInt() / 20.0
    }
    /** How many times a number was changed after it first appeared. */
    val corrections: Int get() = trail.filter { ':' !in it.second }.groupBy { it.second }.values.sumOf { (it.size - 1).coerceAtLeast(0) }
}

/** Follows the entry screens while the patient types, and keeps what came out of each use. Pure logic, no Android. */
internal class EntryLog {
    var current: EntrySession? = null
    val done = mutableListOf<EntrySession>()

    companion object {
        val carbKeys = listOf("calculatorCarbsGrams", "mealFormGrams", "mealOrSnackFormGrams", "hypoTreatmentFormGrams", "slowMealFormGrams")
        val unitKeys = listOf("calculatorTotalUnits", "bolusReviewUnits")
        val keys = carbKeys + unitKeys
        fun wanted(key: String) = key in keys || key.startsWith("calcA:") || key.startsWith("calcU:")
        const val IDLE = 6_000L
        const val KEEP = 48 * 3_600_000L
    }

    /** [form] holds the form numbers read from one screen. Returns true when something changed. */
    fun feed(now: Long, form: Map<String, Double>): Boolean {
        var changed = endIfIdle(now)
        val values = form.filterKeys { wanted(it) }
        if (values.isEmpty()) return changed
        val s = current ?: EntrySession(now).also { current = it }
        for ((key, v) in values) {
            if (s.seen[key] != v) { s.seen[key] = v; s.trail += Triple(now, key, v); changed = true }
            if (key.startsWith("calcA:") || key.startsWith("calcU:")) {
                val name = key.substring(6); val old = s.parts[name] ?: (null to null)
                s.parts[name] = if (key.startsWith("calcA:")) v to old.second else old.first to v
                continue
            }
            when (key) {
                in carbKeys -> {
                    // the form for a particular kind of carbs beats the plain one
                    if (s.carbsKey == null || key != "mealFormGrams") s.carbsKey = key
                    if (s.carbs != v) {
                        if (s.carbsFirst == null) s.carbsFirst = v
                        s.carbs = v
                        if (key == "calculatorCarbsGrams") s.awaitCalc = true   // CamAPS recalculates: the next total is its own
                    }
                }
                "calculatorTotalUnits" -> { s.units = v; if (s.awaitCalc) { s.calculated = v; s.awaitCalc = false } }
                "bolusReviewUnits" -> s.units = v
            }
        }
        s.last = now; s.end = now
        return changed
    }

    /** Call now and then: closes the session when the entry screens have been gone a few seconds. */
    fun tick(now: Long): Boolean = endIfIdle(now)

    private fun endIfIdle(now: Long): Boolean {
        val s = current ?: return false
        if (now - s.last < IDLE) return false
        current = null
        done += s
        done.removeAll { now - it.end > KEEP }
        while (done.size > 60) done.removeAt(0)
        return true
    }

    /** The Information panel shows the last bolus: a finished entry with the same units was really given. */
    fun confirmUnits(now: Long, units: Double): Boolean {
        val s = done.lastOrNull { !it.confirmed && it.units != null && abs(it.units!! - units) < 0.06 && now - it.end < 40 * 60_000L } ?: return false
        s.confirmed = true; s.deliveredAt = s.end
        return true
    }

    /** A marker on the graph (meal, correction...) matches an entry: same amounts, within ten minutes. */
    fun confirmMarker(at: Long, units: Double?, grams: Double?): Boolean {
        val s = done.firstOrNull { !it.confirmed && abs(it.end - at) < 10 * 60_000L &&
            (units == null || it.units?.let { u -> abs(u - units) < 0.06 } == true) &&
            (grams == null || it.carbs?.let { g -> abs(g - grams) < 0.6 } == true) && (units != null || grams != null) } ?: return false
        s.confirmed = true; s.deliveredAt = at
        return true
    }
}

internal object CamapsEntries {
    private const val PREFS = "camaps_entries"
    val log = EntryLog()
    private var loaded = false
    private fun load(c: Context) {
        if (loaded) return
        loaded = true
        val old = runCatching { JSONArray(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("done", "[]")) }.getOrNull() ?: return
        for (i in 0 until old.length()) runCatching {
            val j = old.getJSONObject(i)
            log.done += EntrySession(j.getLong("start")).apply {
                end = j.getLong("end"); last = end
                carbsKey = j.optString("carbsKey").ifEmpty { null }
                if (!j.isNull("carbsFirst")) carbsFirst = j.getDouble("carbsFirst")
                if (!j.isNull("carbs")) carbs = j.getDouble("carbs")
                if (!j.isNull("calculated")) calculated = j.getDouble("calculated")
                if (!j.isNull("units")) units = j.getDouble("units")
                confirmed = j.optBoolean("confirmed"); if (!j.isNull("deliveredAt")) deliveredAt = j.getLong("deliveredAt")
                j.optJSONObject("parts")?.let { o -> for (k in o.keys()) o.optJSONArray(k)?.let { a ->
                    parts[k] = (if (a.isNull(0)) null else a.getDouble(0)) to (if (a.isNull(1)) null else a.getDouble(1)) } }
                val t = j.optJSONArray("trail") ?: JSONArray()
                for (k in 0 until t.length()) t.getJSONArray(k).let { trail += Triple(it.getLong(0), it.getString(1), it.getDouble(2)) }
            }
        }
    }
    private fun json(s: EntrySession) = JSONObject().put("start", s.start).put("end", s.end).put("kind", s.kind)
        .put("carbsKey", s.carbsKey ?: "").put("carbsFirst", s.carbsFirst ?: JSONObject.NULL).put("carbs", s.carbs ?: JSONObject.NULL)
        .put("calculated", s.calculated ?: JSONObject.NULL).put("units", s.units ?: JSONObject.NULL)
        .put("addedByPatient", s.addedByPatient ?: JSONObject.NULL).put("corrections", s.corrections)
        .put("confirmed", s.confirmed).put("deliveredAt", s.deliveredAt ?: JSONObject.NULL)
        .put("trail", JSONArray(s.trail.map { JSONArray().put(it.first).put(it.second).put(it.third) }))
        .put("parts", JSONObject().apply { for ((k, p) in s.parts) put(k, JSONArray().put(p.first ?: JSONObject.NULL).put(p.second ?: JSONObject.NULL)) })
    private fun save(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putString("done", JSONArray(log.done.map(::json)).toString()).apply()

    @Synchronized fun feed(c: Context, now: Long, form: Map<String, Double>, lastBolusUnits: Double?) {
        load(c)
        var changed = log.feed(now, form)
        if (lastBolusUnits != null && log.confirmUnits(now, lastBolusUnits)) changed = true
        if (changed) save(c)
    }
    @Synchronized fun tick(c: Context, now: Long) { load(c); if (log.tick(now)) save(c) }
    @Synchronized fun confirmMarkers(c: Context, events: List<CamapsChart.Event>) {
        load(c)
        var changed = false
        for (e in events) if (e.units != null || e.grams != null) if (log.confirmMarker(e.at, e.units, e.grams)) changed = true
        if (changed) save(c)
    }

    /** Newest first, with the one being typed right now on top. */
    @Synchronized fun state(c: Context, now: Long = System.currentTimeMillis()): JSONObject {
        load(c)
        val midnight = Calendar.getInstance().apply { timeInMillis = now; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
        val today = log.done.filter { it.end >= midnight && it.confirmed && it.units != null }
        val rows = (listOfNotNull(log.current) + log.done.reversed()).filter { now - it.end < EntryLog.KEEP }
        // the glucose when it was typed (from the history), for the pin on the graph
        val hist = GlucoHistory.read(c, now - EntryLog.KEEP - 3_600_000L, now)
        fun near(t: Long) = hist.minByOrNull { abs(it.first - t) }?.takeIf { abs(it.first - t) < 10 * 60_000L }?.second
        return JSONObject().put("sessions", JSONArray(rows.map { json(it).put("typing", it === log.current).put("glucose", near(it.start) ?: JSONObject.NULL) }))
            .put("patientUnitsToday", today.sumOf { it.units!! })
            .put("addedByPatientToday", today.sumOf { it.addedByPatient ?: 0.0 })
            .put("count", today.size)
    }
}

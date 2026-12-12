package io.github.albatrossassistent.gluco

import android.content.Context
import io.github.albatrossassistent.app.Glucose
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Gathers what Gluco knows for [GlucoPredict] (the history, the entries log, CamAPS's graph and notifications), works out the
 * forecast, and keeps score: each forecast's +30 and +60 minute values are compared with what really came, so the page can say
 * how far off it usually is.
 */
internal object Forecast {
    private const val PREFS = "gluco_forecast"
    private const val MIN = 60_000L
    @Volatile private var cache: Pair<Long, JSONObject?> = 0L to null

    private fun minutesFor(kind: String, at: Long, until: Long?): Int = when (kind) {
        "hypoTreatment" -> 40
        "slowMeal" -> if (until != null && until > at) ((until - at) / MIN).toInt().coerceIn(60, 600) else 300
        else -> 180
    }

    fun settings(c: Context): JSONObject {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return JSONObject().put("isf", p.getFloat("isf", 0f).toDouble()).put("cr", p.getFloat("cr", 0f).toDouble())
    }
    /** 0 = work it out by itself */
    fun set(c: Context, isf: Double, cr: Double) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat("isf", isf.coerceIn(0.0, 400.0).toFloat())
            .putFloat("cr", cr.coerceIn(0.0, 100.0).toFloat()).apply()
        cache = 0L to null
    }

    @Synchronized fun json(c: Context, now: Long = System.currentTimeMillis()): JSONObject? {
        if (now - cache.first < 60_000) return cache.second
        val r = runCatching { build(c, now) }.getOrNull()
        cache = now to r
        return r
    }

    /** the forecast [minutes] ahead of the newest reading (for the alarm "heading for a low"), or null */
    fun at(c: Context, minutes: Int): Double? {
        val j = json(c) ?: return null
        val pts = j.optJSONArray("points") ?: return null
        val want = j.getLong("from") + minutes * MIN
        var best: JSONArray? = null
        for (i in 0 until pts.length()) { val p = pts.getJSONArray(i); if (p.getLong(0) <= want) best = p }
        return best?.getDouble(1)
    }

    private fun build(c: Context, now: Long): JSONObject? {
        val readings = GlucoHistory.read(c, now - 6 * 3_600_000L, now)
        val last = readings.lastOrNull() ?: return null
        if (now - last.first > 20 * MIN) return null          // too old to say where it goes
        val wide = CamapsWide.state(c)
        val events = wide.optJSONArray("events") ?: JSONArray()
        val entries = CamapsEntries.state(c, now).optJSONArray("sessions") ?: JSONArray()
        val since = now - 6 * 3_600_000L

        val doses = mutableListOf<GlucoPredict.Dose>()
        val carbs = mutableListOf<GlucoPredict.Carbs>()
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i); val at = e.getLong("at"); if (at < since) continue
            if (!e.isNull("units")) doses += GlucoPredict.Dose(at, e.getDouble("units"))
            if (!e.isNull("grams")) carbs += GlucoPredict.Carbs(at, e.getDouble("grams"), minutesFor(e.getString("kind"), at, if (e.isNull("until")) null else e.getLong("until")))
        }
        for (i in 0 until entries.length()) {
            val s = entries.getJSONObject(i); if (!s.optBoolean("confirmed")) continue
            val at = if (s.isNull("deliveredAt")) s.getLong("end") else s.getLong("deliveredAt"); if (at < since) continue
            if (!s.isNull("units")) doses += GlucoPredict.Dose(at, s.getDouble("units"))
            if (!s.isNull("carbs")) carbs += GlucoPredict.Carbs(at, s.getDouble("carbs"), minutesFor(s.optString("kind"), at, null))
        }
        for ((t, u) in Glucose.insulinDoses(c)) if (t >= since) doses += GlucoPredict.Dose(t, u)
        val bolusDoses = GlucoPredict.dedupe(doses)
        // the loop's own changes to the basal, also what it has planned ahead, as small doses every 5 minutes
        val changes = CamapsWide.changes(c).toMutableList()
        wide.optJSONObject("chart")?.let { ch -> runCatching {
            fun segs(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }.map { CamapsChart.Segment(it.getLong("start"), it.getLong("end"), it.getDouble("rate"), it.optBoolean("planned")) }
            changes += CamapsBasal.analyze(segs(ch.getJSONArray("delivered")), segs(ch.getJSONArray("usual")), readings, now).filter { it.planned && it.end > now }
        } }
        val basal = changes.filter { it.end > since }.flatMap { ch ->
            val n = ((ch.end - ch.start) / (5 * MIN)).coerceAtLeast(1)
            (0 until n).map { k -> GlucoPredict.Dose(ch.start + k * 5 * MIN, ch.extra / n) }
        }

        // how much 1 U lowers and how many grams 1 U covers: what you set, else CamAPS's calculator lines, else the daily insulin
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val target = CamapsScreen.current(c, "glucoseTarget")?.let { if (it < 35) it * 18 else it } ?: 110.0
        val crs = mutableListOf<Double>(); val isfs = mutableListOf<Double>()
        for (i in 0 until entries.length()) {
            val s = entries.getJSONObject(i); val parts = s.optJSONObject("parts") ?: continue
            for (k in parts.keys()) {
                val a = parts.getJSONArray(k); if (a.isNull(0) || a.isNull(1)) continue
                val amount = a.getDouble(0); val units = a.getDouble(1)
                val label = k.lowercase()
                if ((label.startsWith("kohlenhydrat") || label.startsWith("carb") || label.startsWith("glucide")) && units > 0.1) crs += amount / units
                if ((label.startsWith("glukose") || label.startsWith("glucose") || label.startsWith("blutzucker")) && abs(units) >= 0.2) {
                    val g = if (amount < 35) amount * 18 else amount
                    ((g - target) / units).takeIf { it in 10.0..300.0 }?.let { isfs += it }
                }
            }
        }
        val crSet = p.getFloat("cr", 0f).toDouble(); val isfSet = p.getFloat("isf", 0f).toDouble()
        val crCalc = GlucoPredict.median(crs.filter { it in 2.0..60.0 })
        val daily = CamapsScreen.current(c, "insulinYesterday")
        val (cr, crFrom) = if (crSet > 0) crSet to "set by you" else if (crCalc != null) crCalc to "CamAPS's calculator" else 10.0 to "a usual value (set your own)"
        val isfCalc = GlucoPredict.median(isfs)
        val (isf, isfFrom) = if (isfSet > 0) isfSet to "set by you" else if (isfCalc != null) isfCalc to "CamAPS's calculator"
            else GlucoPredict.isfFromDaily(daily)?.let { it to "yesterday's insulin (1800 rule)" } ?: (50.0 to "a usual value (set your own)")

        val carbList = GlucoPredict.dedupeCarbs(carbs)
        val r = GlucoPredict.predict(readings, bolusDoses + basal, carbList, isf, cr) ?: return null
        fun ahead(m: Int) = r.points.lastOrNull { it.at <= r.from + m * MIN }?.value
        val score = score(c, r, readings, now)
        return JSONObject().put("from", r.from).put("start", r.start)
            .put("points", JSONArray(r.points.map { JSONArray().put(it.at).put(Math.round(it.value)).put(Math.round(it.spread)) }))
            .put("in30", ahead(30)?.let { Math.round(it) } ?: JSONObject.NULL).put("in60", ahead(60)?.let { Math.round(it) } ?: JSONObject.NULL)
            .put("in120", ahead(120)?.let { Math.round(it) } ?: JSONObject.NULL)
            .put("iob", Math.round(r.iob * 100) / 100.0).put("cob", Math.round(r.cob))
            .put("isf", Math.round(isf)).put("isfFrom", isfFrom).put("cr", Math.round(cr * 10) / 10.0).put("crFrom", crFrom)
            .put("deviation", Math.round(r.deviation * 10) / 10.0)
            .put("lowAt", r.points.firstOrNull { it.value < Glucose.UNDER }?.at ?: JSONObject.NULL)
            .put("highAt", r.points.firstOrNull { it.value > Glucose.HIGH }?.at ?: JSONObject.NULL)
            .put("doses", bolusDoses.size).put("carbs", carbList.size).put("loopChanges", changes.size)
            .put("mae30", score.first ?: JSONObject.NULL).put("mae60", score.second ?: JSONObject.NULL).put("scored", score.third)
    }

    /** keeps this forecast's +30/+60 values and returns how far off the earlier ones were (mean, mg/dL) and how many */
    private fun score(c: Context, r: GlucoPredict.Result, readings: List<Pair<Long, Int>>, now: Long): Triple<Long?, Long?, Int> {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val log = runCatching { JSONArray(p.getString("log", "[]")) }.getOrDefault(JSONArray())
        val rows = (0 until log.length()).map { log.getJSONArray(it) }.filter { now - it.getLong(0) < 48 * 3_600_000L }.toMutableList()
        if (rows.isEmpty() || r.from - rows.last().getLong(0) >= 5 * MIN) {
            val v30 = r.points.lastOrNull { it.at <= r.from + 30 * MIN }?.value; val v60 = r.points.lastOrNull { it.at <= r.from + 60 * MIN }?.value
            if (v30 != null && v60 != null) rows += JSONArray().put(r.from).put(Math.round(v30)).put(Math.round(v60))
            while (rows.size > 600) rows.removeAt(0)
            p.edit().putString("log", JSONArray(rows).toString()).apply()
        }
        val hist = GlucoHistory.read(c, now - 49 * 3_600_000L, now)
        fun actual(t: Long) = hist.minByOrNull { abs(it.first - t) }?.takeIf { abs(it.first - t) <= 4 * MIN }?.second
        val e30 = rows.mapNotNull { row -> actual(row.getLong(0) + 30 * MIN)?.let { abs(it - row.getLong(1)) } }
        val e60 = rows.mapNotNull { row -> actual(row.getLong(0) + 60 * MIN)?.let { abs(it - row.getLong(2)) } }
        return Triple(if (e30.size >= 5) e30.average().toLong() else null, if (e60.size >= 5) e60.average().toLong() else null, e60.size)
    }
}

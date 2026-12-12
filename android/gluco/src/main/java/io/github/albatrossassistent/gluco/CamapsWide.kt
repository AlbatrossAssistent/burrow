package io.github.albatrossassistent.gluco

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns a screenshot of CamAPS's landscape graph into numbers: Google's on-device text recognition finds the labels, then
 * [CamapsChart] reads the lines and markers. The picture never leaves the phone and is dropped right after reading.
 * Events of the last 48 hours are kept, so a meal stays known after it scrolls off the graph.
 */
internal object CamapsWide {
    private const val PREFS = "camaps_chart"
    private const val KEEP = 48 * 3_600_000L
    private val main = Handler(Looper.getMainLooper())

    // a marker's frame is sometimes read as a bracket or bar: "(2,10 IE"
    private fun clean(t: String) = t.trim().trim { it in "()[]{}|!" }.trim()

    fun read(c: Context, bitmap: Bitmap, takenAt: Long, done: (String) -> Unit) {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { text ->
                val boxes = mutableListOf<OcrBox>()
                for (line in text.textBlocks.flatMap { it.lines }) {
                    val r = line.boundingBox ?: continue
                    boxes += OcrBox(clean(line.text), r.left, r.top, r.right, r.bottom)
                    if (!CamapsChart.label(clean(line.text))) for (word in line.elements) {
                        val e = word.boundingBox ?: continue
                        boxes += OcrBox(clean(word.text), e.left, e.top, e.right, e.bottom)
                    }
                }
                val w = bitmap.width; val h = bitmap.height
                val px = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
                bitmap.recycle()
                recognizer.close()
                Thread {
                    val status = try {
                        val chart = CamapsChart.read(px, w, h, boxes, takenAt)
                        if (chart == null) "This was not the CamAPS graph (${w}×$h, ${boxes.size} labels)." else { save(c, chart, takenAt); CamapsEntries.confirmMarkers(c, chart.events); "Read the graph: ${chart.delivered.size} rate steps, ${chart.events.size} markers." }
                    } catch (e: RuntimeException) { "Could not read the graph: ${e.javaClass.simpleName}" }
                    main.post { done(status) }
                }.start()
            }
            .addOnFailureListener { e -> bitmap.recycle(); recognizer.close(); done("Text recognition failed: ${e.message}") }
    }

    private fun seg(s: CamapsChart.Segment) = JSONObject().put("start", s.start).put("end", s.end).put("rate", s.rate).put("planned", s.planned)
    private fun ev(e: CamapsChart.Event) = JSONObject().put("at", e.at).put("kind", e.kind).put("units", e.units ?: JSONObject.NULL)
        .put("grams", e.grams ?: JSONObject.NULL).put("until", e.until ?: JSONObject.NULL).put("ongoing", e.ongoing)

    private fun save(c: Context, chart: CamapsChart.Chart, takenAt: Long) {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val json = JSONObject().put("readAt", takenAt).put("from", chart.from).put("to", chart.to)
            .put("delivered", JSONArray(chart.delivered.map(::seg))).put("usual", JSONArray(chart.usual.map(::seg)))
            .put("events", JSONArray(chart.events.map(::ev)))
        // merge markers: the same kind within 3 minutes is the same marker, the newest reading of it wins
        val old = runCatching { JSONArray(p.getString("events", "[]")) }.getOrDefault(JSONArray())
        val kept = (0 until old.length()).map { old.getJSONObject(it) }.filter { o ->
            takenAt - o.getLong("at") < KEEP && chart.events.none { it.kind == o.getString("kind") && kotlin.math.abs(it.at - o.getLong("at")) < 180_000 } &&
                // gone from a part of the graph that is still shown: it was misread before
                o.getLong("at") !in chart.from..chart.to
        }
        val events = (kept + chart.events.map(::ev)).sortedBy { it.getLong("at") }
        // where CamAPS added or took away insulin, with the glucose beside it (see CamapsBasal)
        val changes = CamapsBasal.analyze(chart.delivered, chart.usual, io.github.albatrossassistent.app.Glucose.readings(c), takenAt)
        val basal = JSONArray(CamapsBasal.merge(changes(c), changes, chart.from, chart.to, takenAt, KEEP).map(CamapsBasal::toJson))
        p.edit().putString("chart", json.toString()).putString("events", JSONArray(events).toString()).putString("basal", basal.toString()).apply()
    }

    /** the stored changes of the insulin rate, newest last */
    fun changes(c: Context): List<CamapsBasal.Change> {
        val a = runCatching { JSONArray(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("basal", "[]")) }.getOrDefault(JSONArray())
        return (0 until a.length()).mapNotNull { runCatching { CamapsBasal.fromJson(a.getJSONObject(it)) }.getOrNull() }
    }

    fun state(c: Context): JSONObject {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val chart = runCatching { JSONObject(p.getString("chart", null) ?: return@runCatching null) }.getOrNull()
        val events = runCatching { JSONArray(p.getString("events", "[]")) }.getOrDefault(JSONArray())
        val now = System.currentTimeMillis(); val list = changes(c)
        val day = CamapsBasal.totals(list, now - 24 * 3_600_000L, now); val three = CamapsBasal.totals(list, now - 3 * 3_600_000L, now)
        val basal = JSONObject().put("changes", JSONArray(list.map(CamapsBasal::toJson)))
            .put("added3h", Math.round(three.first * 100) / 100.0).put("removed3h", Math.round(three.second * 100) / 100.0)
            .put("added24h", Math.round(day.first * 100) / 100.0).put("removed24h", Math.round(day.second * 100) / 100.0)
        return JSONObject().put("chart", chart ?: JSONObject.NULL).put("events", events).put("basal", basal)
            .put("status", p.getString("status", "")).put("statusAt", p.getLong("statusAt", 0))
    }

    fun status(c: Context, text: String) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putString("status", text).putLong("statusAt", System.currentTimeMillis()).apply()
}

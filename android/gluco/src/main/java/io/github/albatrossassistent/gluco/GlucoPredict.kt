package io.github.albatrossassistent.gluco

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * A forecast of the glucose for the next 3 hours, from everything Gluco knows:
 *  - insulin: boluses (typed and confirmed, CamAPS's graph markers, its notifications) and where the loop added or took away
 *    basal compared with the usual rate (also what it has planned ahead on the graph). The usual basal is taken to hold the
 *    glucose steady, as loops do.
 *  - carbs: meals, sugar for a low and slow carbs, each taken up over its own time.
 *  - what is left over: the recent change that insulin and carbs don't explain (exercise, stress, a missed meal...). It is carried
 *    on and fades out over an hour.
 * Insulin works on the usual rapid-insulin curve (peak 75 min, gone after 5 h). How far 1 U lowers and 1 g raises the glucose
 * comes from CamAPS's own bolus calculator when it was read, otherwise from the daily insulin (1800 rule) and 10 g per unit.
 * An estimate to see where things are heading, not a basis for a dose.
 */
internal object GlucoPredict {
    data class Dose(val at: Long, val units: Double)
    data class Carbs(val at: Long, val grams: Double, val minutes: Int)
    data class Point(val at: Long, val value: Double, val spread: Double)
    data class Result(val from: Long, val start: Int, val points: List<Point>, val iob: Double, val cob: Double,
                      val isf: Double, val cr: Double, val deviation: Double)

    private const val MIN = 60_000L
    const val DIA = 300.0
    const val PEAK = 75.0
    private val tau = PEAK * (1 - PEAK / DIA) / (1 - 2 * PEAK / DIA)
    private val a = 2 * tau / DIA
    private val s = 1 / (1 - a + (1 + a) * exp(-DIA / tau))

    /** the part of a dose still to work, [m] minutes after it was given */
    fun iobFrac(m: Double): Double = when {
        m <= 0 -> 1.0
        m >= DIA -> 0.0
        else -> (1 - s * (1 - a) * ((m * m / (tau * DIA * (1 - a)) - m / tau - 1) * exp(-m / tau) + 1)).coerceIn(0.0, 1.0)
    }

    /** the part of a meal taken up [m] minutes after eating: nothing for 10 minutes, then evenly */
    fun absorbed(m: Double, minutes: Int): Double = ((m - 10) / max(15, minutes)).coerceIn(0.0, 1.0)

    /** mg/dL change from insulin and carbs between two moments */
    fun effect(doses: List<Dose>, carbs: List<Carbs>, isf: Double, cr: Double, from: Long, to: Long): Double {
        var e = 0.0
        for (d in doses) e -= d.units * (iobFrac((from - d.at).toDouble() / MIN) - iobFrac((to - d.at).toDouble() / MIN)) * isf
        for (c in carbs) e += c.grams * (absorbed((to - c.at).toDouble() / MIN, c.minutes) - absorbed((from - c.at).toDouble() / MIN, c.minutes)) * isf / cr
        return e
    }

    fun predict(readings: List<Pair<Long, Int>>, doses: List<Dose>, carbs: List<Carbs>, isf: Double, cr: Double,
                horizonMin: Int = 180, stepMin: Int = 5): Result? {
        val last = readings.lastOrNull() ?: return null
        val t0 = last.first; val g0 = last.second
        // what the last half hour did that insulin and carbs don't explain, in mg/dL a minute
        val ref = readings.filter { t0 - it.first in 15 * MIN..45 * MIN }.minByOrNull { abs(t0 - it.first - 30 * MIN) }
        val dev = if (ref == null) 0.0 else
            (((g0 - ref.second) - effect(doses, carbs, isf, cr, ref.first, t0)) / ((t0 - ref.first).toDouble() / MIN)).coerceIn(-4.0, 4.0)
        val points = (1..horizonMin / stepMin).map { k ->
            val m = k * stepMin.toDouble(); val t = t0 + (m * MIN).toLong()
            // the leftover change fades out over an hour: its sum is dev * (m - m^2/120), at most dev * 30
            val carried = if (m >= 60) dev * 30 else dev * (m - m * m / 120)
            val v = (g0 + effect(doses, carbs, isf, cr, t0, t) + carried).coerceIn(39.0, 401.0)
            Point(t, v, 6 + 0.22 * m)
        }
        val iob = doses.sumOf { it.units * iobFrac((t0 - it.at).toDouble() / MIN) }
        val cob = carbs.sumOf { it.grams * (1 - absorbed((t0 - it.at).toDouble() / MIN, it.minutes)) }
        return Result(t0, g0, points, iob, cob, isf, cr, dev)
    }

    /** the median of a list, or null when it is empty */
    fun median(l: List<Double>): Double? = l.sorted().let { if (it.isEmpty()) null else if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

    /** 1 U lowers by this much (mg/dL): from the daily insulin with the 1800 rule, kept sensible */
    fun isfFromDaily(units: Double?): Double? = units?.takeIf { it >= 5 }?.let { min(250.0, max(10.0, 1800 / it)) }

    /** doses that are the same bolus seen twice (graph, entry, notification) are counted once */
    fun dedupe(doses: List<Dose>): List<Dose> {
        val out = mutableListOf<Dose>()
        for (d in doses.sortedBy { it.at }) if (out.none { abs(it.at - d.at) < 6 * MIN && abs(it.units - d.units) < 0.11 && d.units > 0 }) out += d
        return out
    }
    fun dedupeCarbs(carbs: List<Carbs>): List<Carbs> {
        val out = mutableListOf<Carbs>()
        for (c in carbs.sortedBy { it.at }) if (out.none { abs(it.at - c.at) < 12 * MIN && abs(it.grams - c.grams) < 1.1 }) out += c
        return out
    }
}

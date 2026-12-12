package io.github.albatrossassistent.gluco

import android.content.Context
import java.io.File

/**
 * Every glucose reading of the last 14 days, for the full-screen graph and the prediction. The alarm engine keeps only 5 hours;
 * this is a plain text file ("time value" per line) in the app's own storage, never sent anywhere.
 */
internal object GlucoHistory {
    private const val KEEP = 14 * 86_400_000L
    private const val NAME = "history.txt"
    private fun file(c: Context) = File(c.filesDir, NAME)

    @Synchronized fun add(c: Context, at: Long, v: Int) {
        val f = file(c)
        if (!f.exists()) {
            // the first time: start with what the alarm engine still has
            val old = io.github.albatrossassistent.app.Glucose.readings(c).filter { it.first < at }
            f.writeText(old.joinToString("") { "${it.first} ${it.second}\n" })
        }
        f.appendText("$at $v\n")
        if (f.length() > 600_000) prune(c, at)
    }

    private fun prune(c: Context, now: Long) {
        val keep = read(c, now - KEEP, Long.MAX_VALUE)
        file(c).writeText(keep.joinToString("") { "${it.first} ${it.second}\n" })
    }

    /** readings in [from, to], oldest first, at most one a minute (the newest of each minute wins) */
    @Synchronized fun read(c: Context, from: Long, to: Long): List<Pair<Long, Int>> {
        val f = file(c)
        if (!f.exists()) return io.github.albatrossassistent.app.Glucose.readings(c).filter { it.first in from..to }
        val byMinute = LinkedHashMap<Long, Pair<Long, Int>>()
        f.forEachLine { line ->
            val sp = line.indexOf(' '); if (sp <= 0) return@forEachLine
            val t = line.substring(0, sp).toLongOrNull() ?: return@forEachLine
            val v = line.substring(sp + 1).trim().toIntOrNull() ?: return@forEachLine
            if (t in from..to) byMinute[t / 60_000L] = t to v
        }
        return byMinute.values.sortedBy { it.first }
    }
}

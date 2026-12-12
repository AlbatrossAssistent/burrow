package io.github.albatrossassistent.gluco

import kotlin.math.abs

/** Visible accessibility labels in one CamAPS window. Coordinates are used only to pair text. */
internal data class FormLabel(val text: String, val left: Int, val top: Int, val right: Int,
                             val bottom: Int, val checked: Boolean = false) {
    val midX get() = left + (right - left) / 2
    val midY get() = top + (bottom - top) / 2
    val height get() = (bottom - top).coerceAtLeast(1)
}

internal object CamapsForms {
    val numeric = Regex("""\d{1,4}(?:[.,]\d{1,3})?""")
    private val timer = Regex("""(\d{1,2}):([0-5]\d):([0-5]\d)""")
    private val categories = mapOf("Mahlzeit oder Snack" to "mealOrSnackFormGrams",
        "Hypoglykämie-Behandlung" to "hypoTreatmentFormGrams",
        "Langsam resorbierbare Mahlzeit" to "slowMealFormGrams")
    val keys = listOf("calculatorCarbsGrams", "calculatorTotalUnits", "bolusReviewUnits", "mealFormGrams",
        "mealOrSnackFormGrams", "hypoTreatmentFormGrams", "slowMealFormGrams", "boostSecondsSeen", "easeOffSecondsSeen")

    /** Whether a meal, carbs or bolus screen is open (the patient is typing or checking numbers), even if no number could be read. */
    fun entering(labels: List<FormLabel>): Boolean {
        val words = labels.map { it.text }.toSet()
        return "Gesamtmenge in Einheiten" in words || "Mahlzeitengröße" in words || "Mahlzeit eingeben" in words ||
            ("Abgabe" in words && "Zurück" in words) || ("Mahlzeit" in words && "Bestätigen" in words && "Abbrechen" in words)
    }

    private val unitWords = setOf("g", "IE", "U", "E", "UI", "mg/dL", "mmol/L", "=", "+", "-", "−")
    /**
     * The calculator's lines "<label> <amount> <unit> = <units> IE" (carbs, glucose, active insulin... whatever CamAPS lists):
     * calcA:<label> is the amount typed or measured, calcU:<label> the units it gives (negative when it takes some off).
     * The labels are taken as they are written, so lines this code has never seen are kept too.
     */
    fun calcRows(labels: List<FormLabel>): Map<String, Double> = buildMap {
        for (eq in labels.filter { it.text == "=" }) {
            val row = labels.filter { it !== eq && abs(it.midY - eq.midY) <= eq.height }
            val name = row.filter { it.right <= eq.left && !numeric.matches(it.text.replace("−", "").replace("-", "")) && it.text !in unitWords && it.text.any(Char::isLetter) }
                .minByOrNull { it.left } ?: continue
            fun num(l: FormLabel) = l.text.replace('−', '-').replace(',', '.').replace(" ", "").toDoubleOrNull()
            val signed = Regex("""[-−]?\s?\d{1,4}(?:[.,]\d{1,3})?""")
            val amount = row.filter { it.left >= name.right && it.right <= eq.left && signed.matches(it.text) }.mapNotNull(::num).singleOrNull()
            val unitLabel = row.filter { it.left >= eq.right && signed.matches(it.text) }.minByOrNull { it.left }
            val units = unitLabel?.let(::num)
            // a minus sign drawn on its own just before the number
            val minus = unitLabel != null && row.any { it.midX > eq.right && it.left < unitLabel.left && (it.text == "-" || it.text == "−") }
            amount?.let { put("calcA:" + name.text, it) }
            units?.let { put("calcU:" + name.text, if (minus && it > 0) -it else it) }
        }
    }

    fun read(labels: List<FormLabel>): Map<String, Double> {
        val words = labels.map { it.text }.toSet()
        val numbers = labels.filter { numeric.matches(it.text) }
        fun FormLabel.amount() = text.replace(',', '.').toDouble()
        // Require an explicit unit under the number in the same column.
        fun above(unit: String, after: Int? = null): Double? {
            val candidates = labels.filter { it.text == unit && (after == null || it.top >= after) }.flatMap { caption ->
                numbers.filter { n -> n.midX in caption.left..caption.right &&
                    (after == null || n.top >= after) && n.midY < caption.top &&
                    caption.top - n.bottom in -caption.height / 2..2 * caption.height }
            }
            return candidates.map { it.amount() }.distinct().singleOrNull()
        }
        return buildMap {
            if ("Mahlzeitengröße" in words && "Weiter" in words && "Gesamtmenge in Einheiten" in words) {
                above("Gesamtmenge in Einheiten")?.let { put("calculatorTotalUnits", it) }
                // The amount between the carb label and its equals sign is grams.
                val carbs = labels.filter { it.text == "Kohlenhydrate" }.flatMap { label ->
                    val equals = labels.filter { it.text == "=" && it.left >= label.right &&
                        abs(it.midY - label.midY) <= label.height / 2 }.minOfOrNull { it.left }
                    numbers.filter { n -> equals != null && n.midX > label.right && n.midX < equals &&
                        abs(n.midY - label.midY) <= label.height / 2 }
                }.map { it.amount() }.distinct().singleOrNull()
                carbs?.let { put("calculatorCarbsGrams", it) }
                putAll(calcRows(labels))
            }
            if ("Abgabe" in words && "Zurück" in words) above("IE")?.let { put("bolusReviewUnits", it) }

            val review = "Mahlzeit" in words && "Bestätigen" in words && "Abbrechen" in words
            if (review || "Mahlzeit eingeben" in words) {
                val after = if (review) labels.filter { it.text == "Mahlzeit" }.maxOf { it.bottom } else null
                val selected = labels.filter { it.checked }.mapNotNull { categories[it.text] }.distinct().singleOrNull()
                above("Gramm Kohlenhydrate", after)?.let { put(selected ?: "mealFormGrams", it) }
            }

            if ("Auto mode" in words) {
                val modes = labels.filter { it.text == "Boost" || it.text == "Ease-off" }
                val stamps = labels.mapNotNull { label -> timer.matchEntire(label.text)?.let { label to it } }
                // The timer is left of the mode name, or inside it when the name's box is the whole coloured bar.
                val matches = modes.flatMap { mode -> stamps.filter { (stamp, _) ->
                    (stamp.right <= mode.left || (stamp.left >= mode.left && stamp.right <= mode.right)) &&
                    abs(stamp.midY - mode.midY) <= mode.height / 2 }.map { (_, match) ->
                    val (h, m, s) = match.destructured
                    (if (mode.text == "Boost") "boostSecondsSeen" else "easeOffSecondsSeen") to
                        (h.toInt() * 3600 + m.toInt() * 60 + s.toInt()).toDouble()
                } }.distinct()
                matches.singleOrNull()?.let { (key, value) -> put(key, value) }
            }
        }
    }
}

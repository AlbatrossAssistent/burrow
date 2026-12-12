package io.github.albatrossassistent.gluco

import org.junit.Assert.assertEquals
import org.junit.Test

class CamapsFormsTest {
    private fun label(text: String, x: Int = 0, y: Int = 0, checked: Boolean = false) =
        FormLabel(text, x, y, x + 36, y + 12, checked)

    @Test fun calculatorAndReviewShowAmountsBeforeAnyDelivery() {
        val calculator = listOf(label("Mahlzeitengröße"), label("Weiter"), label("Kohlenhydrate", 0, 40),
            label("18", 50, 40), label("=", 94, 40), label("2,1", 140, 40), label("97", 50, 15),
            label("2,4", 50, 80), label("Gesamtmenge in Einheiten", 50, 97))
        // the calculator's lines come along too: 18 g of carbs give 2.1 U
        assertEquals(mapOf("calculatorCarbsGrams" to 18.0, "calculatorTotalUnits" to 2.4, "calcA:Kohlenhydrate" to 18.0, "calcU:Kohlenhydrate" to 2.1), CamapsForms.read(calculator))
        assertEquals(mapOf("bolusReviewUnits" to 2.4), CamapsForms.read(listOf(label("Abgabe"), label("Zurück"),
            label("2,4", 50, 35), label("IE", 50, 51))))
        assertEquals(emptyMap<String, Double>(), CamapsForms.read(listOf(label("2,4"), label("IE", 0, 16))))
    }

    @Test fun mealTypeRequiresAVisibleCheckedChoice() {
        val options = listOf("Mahlzeit oder Snack", "Hypoglykämie-Behandlung", "Langsam resorbierbare Mahlzeit")
        val keys = listOf("mealOrSnackFormGrams", "hypoTreatmentFormGrams", "slowMealFormGrams")
        for (i in options.indices) {
            val screen = listOf(label("Mahlzeit eingeben"), label("12", 50, 40), label("Gramm Kohlenhydrate", 50, 54)) +
                options.mapIndexed { j, name -> label(name, 0, 80 + 20*j, j == i) }
            assertEquals(mapOf(keys[i] to 12.0), CamapsForms.read(screen))
        }
        val dialog = listOf(label("Mahlzeit", 0, 60), label("Bestätigen"), label("Abbrechen"),
            label("9", 0, 85), label("Gramm Kohlenhydrate", 0, 100),
            label("18", 0, 10), label("Gramm Kohlenhydrate", 0, 25))
        assertEquals(mapOf("mealFormGrams" to 9.0), CamapsForms.read(dialog))
    }

    @Test fun modeTimerMustBelongToTheStatusRow() {
        for ((name, key) in listOf("Boost" to "boostSecondsSeen", "Ease-off" to "easeOffSecondsSeen")) {
            val home = listOf(label("Auto mode"), label(name, 70, 90))
            assertEquals(emptyMap<String, Double>(), CamapsForms.read(home + label("01:15:03", 0, 0)))
            assertEquals(mapOf(key to 4503.0), CamapsForms.read(home + label("01:15:03", 0, 90)))
        }
        assertEquals(emptyMap<String, Double>(), CamapsForms.read(listOf(label("Basalrate (IE/Stunde)"), label("4"),
            label("1,2 IE"), label("18 g"), label("16:00"))))
    }

    // Pixel 6a, CamAPS FX 1.4 on Android 13: the mode label is the whole coloured bar and the timer sits inside it.
    @Test fun modeTimerInsideTheWholeWidthBar() {
        fun box(text: String, l: Int, t: Int, r: Int, b: Int) = FormLabel(text, l, t, r, b)
        for ((name, key) in listOf("Boost" to "boostSecondsSeen", "Ease-off" to "easeOffSecondsSeen")) {
            val home = listOf(box("Auto mode", 60, 2120, 328, 2194), box("An", 60, 2194, 1080, 2252), box("248", 199, 579, 476, 808),
                box(name, 34, 1857, 1045, 2023))
            assertEquals(mapOf(key to 3245.0), CamapsForms.read(home + box("00:54:05", 73, 1857, 209, 2023)))
            // a clock-like label below the bar or outside it must not count
            assertEquals(emptyMap<String, Double>(), CamapsForms.read(home + box("00:54:05", 73, 2300, 209, 2400)))
            assertEquals(emptyMap<String, Double>(), CamapsForms.read(home + box("00:54:05", 1060, 1857, 1075, 2023)))
        }
    }

    @Test fun calculatorLinesWithAMinusAreTakenAway() {
        val rows = listOf(label("Glukose", 0, 60), label("180", 120, 60), label("mg/dL", 160, 60), label("=", 220, 60), label("-1,0", 260, 60), label("IE", 320, 60),
            label("Aktives Insulin", 0, 90), label("=", 220, 90), label("−", 250, 90), label("0,5", 262, 90), label("IE", 320, 90))
        assertEquals(mapOf("calcA:Glukose" to 180.0, "calcU:Glukose" to -1.0, "calcU:Aktives Insulin" to -0.5), CamapsForms.calcRows(rows))
    }
}

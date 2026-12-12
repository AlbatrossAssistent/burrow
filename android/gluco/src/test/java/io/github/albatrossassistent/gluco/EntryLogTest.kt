package io.github.albatrossassistent.gluco

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryLogTest {
    private fun carbs(g: Double) = mapOf("calculatorCarbsGrams" to g)

    @Test fun mealWithTheUnitsRaisedByThePatient() {
        val log = EntryLog()
        log.feed(1_000, carbs(30.0))
        log.feed(2_000, carbs(30.0) + ("calculatorTotalUnits" to 3.0))     // CamAPS suggests 3.0
        log.feed(4_000, carbs(30.0) + ("calculatorTotalUnits" to 3.5))     // the patient adds 0.5
        log.feed(6_000, mapOf("bolusReviewUnits" to 3.5))
        assertTrue(log.tick(20_000))
        val s = log.done.single()
        assertEquals("meal", s.kind); assertEquals(30.0, s.carbs); assertEquals(3.0, s.calculated); assertEquals(3.5, s.units)
        assertEquals(0.5, s.addedByPatient); assertFalse(s.confirmed)
        assertEquals(1, s.corrections)
    }

    @Test fun changingTheCarbsRecalculatesAndIsNotAnAddition() {
        val log = EntryLog()
        log.feed(1_000, carbs(30.0) + ("calculatorTotalUnits" to 3.0))
        log.feed(3_000, carbs(20.0))                                       // carbs corrected
        log.feed(4_000, carbs(20.0) + ("calculatorTotalUnits" to 2.0))     // CamAPS's new suggestion
        log.tick(20_000)
        val s = log.done.single()
        assertEquals(30.0, s.carbsFirst); assertEquals(20.0, s.carbs); assertEquals(2.0, s.calculated)
        assertEquals(0.0, s.addedByPatient)
    }

    @Test fun correctionHasNoCarbsAndIsConfirmedByTheInformationPanel() {
        val log = EntryLog()
        log.feed(1_000, mapOf("calculatorTotalUnits" to 1.5))
        log.feed(3_000, mapOf("bolusReviewUnits" to 1.5))
        log.tick(30_000)
        assertEquals("correction", log.done.single().kind)
        assertFalse(log.confirmUnits(31_000, 2.0))
        assertTrue(log.confirmUnits(60_000, 1.5))
        assertTrue(log.done.single().confirmed)
    }

    @Test fun carbsOnlyFormsAreHypoOrSlowMeals() {
        val log = EntryLog()
        log.feed(1_000, mapOf("hypoTreatmentFormGrams" to 15.0))
        log.feed(20_000, mapOf("slowMealFormGrams" to 35.0))
        log.tick(40_000)
        assertEquals(listOf("hypoTreatment", "slowMeal"), log.done.map { it.kind })
        assertNull(log.done[0].addedByPatient)
        assertTrue(log.confirmMarker(22_000, null, 35.0))
    }

    @Test fun aSessionStaysOpenWhileScreensChange() {
        val log = EntryLog()
        log.feed(1_000, carbs(10.0))
        assertFalse(log.tick(5_000))
        log.feed(5_500, mapOf("bolusReviewUnits" to 1.0))
        assertTrue(log.done.isEmpty() && log.current != null)
    }
}

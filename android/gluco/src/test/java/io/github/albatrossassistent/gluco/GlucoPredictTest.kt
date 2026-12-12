package io.github.albatrossassistent.gluco

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlucoPredictTest {
    private val m = 60_000L
    private val t0 = 1_000_000_000_000L
    private fun flat(v: Int) = (0..60 step 5).map { (t0 - (60 - it) * m) to v }

    @Test fun insulinCurveStartsFullAndIsGoneAfterFiveHours() {
        assertEquals(1.0, GlucoPredict.iobFrac(0.0), 1e-9)
        assertEquals(0.0, GlucoPredict.iobFrac(300.0), 1e-9)
        assertTrue(GlucoPredict.iobFrac(75.0) in 0.6..0.85)
        assertTrue(GlucoPredict.iobFrac(120.0) < GlucoPredict.iobFrac(60.0))
    }

    @Test fun nothingGoingOnStaysFlat() {
        val r = GlucoPredict.predict(flat(120), emptyList(), emptyList(), 50.0, 10.0)!!
        assertEquals(120.0, r.points.last().value, 0.5)
    }

    @Test fun aBolusFullyWorkingLowersByUnitsTimesSensitivity() {
        val r = GlucoPredict.predict(flat(200), listOf(GlucoPredict.Dose(t0, 2.0)), emptyList(), 40.0, 10.0, horizonMin = 300)!!
        assertEquals(120.0, r.points.last().value, 1.0)
        assertEquals(2.0, r.iob, 0.01)
    }

    @Test fun carbsRaiseByGramsTimesSensitivityOverRatio() {
        val r = GlucoPredict.predict(flat(100), emptyList(), listOf(GlucoPredict.Carbs(t0, 30.0, 180)), 50.0, 10.0, horizonMin = 240)!!
        assertEquals(250.0, r.points.last().value, 1.0)
        assertEquals(30.0, r.cob, 0.01)
    }

    @Test fun anUnexplainedFallIsCarriedOnAndFades() {
        val falling = (0..60 step 5).map { (t0 - (60 - it) * m) to (160 - it) }       // -1 mg/dL a minute, nothing to explain it
        val r = GlucoPredict.predict(falling, emptyList(), emptyList(), 50.0, 10.0)!!
        assertEquals(-1.0, r.deviation, 0.01)
        assertEquals(100.0 - 30, r.points.last().value, 1.0)                           // fades out over an hour: 30 mg/dL in all
    }

    @Test fun theSameBolusSeenTwiceCountsOnce() {
        val d = GlucoPredict.dedupe(listOf(GlucoPredict.Dose(t0, 4.2), GlucoPredict.Dose(t0 + 2 * m, 4.2), GlucoPredict.Dose(t0 + 30 * m, 1.0)))
        assertEquals(2, d.size)
        assertNotNull(GlucoPredict.isfFromDaily(36.0))
        assertEquals(50.0, GlucoPredict.isfFromDaily(36.0)!!, 0.01)
    }
}

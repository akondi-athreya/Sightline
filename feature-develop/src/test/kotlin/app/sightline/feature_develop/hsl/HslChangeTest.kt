package app.sightline.feature_develop.hsl

import app.sightline.edit.recipe.Calibration
import app.sightline.edit.recipe.ColorRecipe
import app.sightline.edit.recipe.CurvePoint
import app.sightline.edit.recipe.CurveSet
import app.sightline.edit.recipe.EditRecipe
import app.sightline.edit.recipe.GradeBand
import app.sightline.edit.recipe.Grading
import app.sightline.edit.recipe.HslBand
import app.sightline.edit.recipe.HslMixer
import app.sightline.feature_develop.curve.CurveChange
import app.sightline.feature_develop.curve.CurveChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests for the HSL changes: the contract is that a change touches exactly one
 * band and one axis, and that the coalesce key identifies that target and nothing
 * else.
 */
class HslChangeTest {

    private val tolerance = 1e-6f

    private fun neutralMixer() = HslMixer(
        red = HslBand(0f, 0f, 0f),
        orange = HslBand(0f, 0f, 0f),
        yellow = HslBand(0f, 0f, 0f),
        green = HslBand(0f, 0f, 0f),
        aqua = HslBand(0f, 0f, 0f),
        blue = HslBand(0f, 0f, 0f),
        purple = HslBand(0f, 0f, 0f),
        magenta = HslBand(0f, 0f, 0f),
    )

    private fun recipe(): EditRecipe = EditRecipe(
        color = ColorRecipe(
            hsl = neutralMixer(),
            curves = CurveSet(
                rgb = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)),
                r = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)),
                g = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)),
                b = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f)),
            ),
            grading = Grading(
                shadows = GradeBand(0f, 0f, 0f),
                midtones = GradeBand(0f, 0f, 0f),
                highlights = GradeBand(0f, 0f, 0f),
            ),
            calibration = Calibration(0f, 0f, 0f),
        ),
    )

    @Test
    fun redSaturationLeavesGreenUntouched() {
        val before = recipe()
        val after = HslChange(HslBandId.Red, HslChannel.Saturation, 0.42f).applyTo(before)

        assertEquals(0.42f, after.color.hsl.red.s, tolerance)
        assertEquals(before.color.hsl.green, after.color.hsl.green)
        assertEquals(0f, after.color.hsl.green.s, tolerance)

        // And no other axis of the touched band moved.
        assertEquals(0f, after.color.hsl.red.h, tolerance)
        assertEquals(0f, after.color.hsl.red.l, tolerance)
    }

    /**
     * The cross-band leakage test: sweep every band and every axis, and assert
     * that after each change exactly one field of the mixer differs from neutral.
     */
    @Test
    fun noCrossBandLeakageForAnyBandOrAxis() {
        val neutral = neutralMixer()
        for (band in HslBandId.entries) {
            for (channel in HslChannel.entries) {
                val before = recipe()
                val after = HslChange(band, channel, 0.5f).applyTo(before)
                val mixer = after.color.hsl

                for (other in HslBandId.entries) {
                    val expected = if (other == band) {
                        channel.write(HslBand(0f, 0f, 0f), 0.5f)
                    } else {
                        other.readFrom(neutral)
                    }
                    assertEquals(
                        "band $other changed while editing $band/${channel.key}",
                        expected,
                        other.readFrom(mixer),
                    )
                }
            }
        }
    }

    @Test
    fun valueIsClampedToTheContractRange() {
        val high = HslChange(HslBandId.Blue, HslChannel.Luminance, 4.5f).applyTo(recipe())
        assertEquals(1f, high.color.hsl.blue.l, tolerance)

        val low = HslChange(HslBandId.Blue, HslChannel.Luminance, -4.5f).applyTo(recipe())
        assertEquals(-1f, low.color.hsl.blue.l, tolerance)

        val nan = HslChange(HslBandId.Blue, HslChannel.Luminance, Float.NaN).applyTo(recipe())
        assertEquals(0f, nan.color.hsl.blue.l, tolerance)
    }

    @Test
    fun coalesceKeyIdentifiesBandAndAxis() {
        assertEquals(
            "hsl:red:s",
            HslChange(HslBandId.Red, HslChannel.Saturation, 0.1f).coalesceKey,
        )

        // The same control dragged again: same key, so the drag folds into one entry.
        assertEquals(
            HslChange(HslBandId.Red, HslChannel.Saturation, 0.1f).coalesceKey,
            HslChange(HslBandId.Red, HslChannel.Saturation, 0.9f).coalesceKey,
        )

        // A different band, or a different axis, must not fold into it.
        assertNotEquals(
            HslChange(HslBandId.Red, HslChannel.Saturation, 0.1f).coalesceKey,
            HslChange(HslBandId.Green, HslChannel.Saturation, 0.1f).coalesceKey,
        )
        assertNotEquals(
            HslChange(HslBandId.Red, HslChannel.Saturation, 0.1f).coalesceKey,
            HslChange(HslBandId.Red, HslChannel.Hue, 0.1f).coalesceKey,
        )
        assertNotEquals(
            HslChange(HslBandId.Red, HslChannel.Hue, 0.1f).coalesceKey,
            HslChange(HslBandId.Red, HslChannel.Luminance, 0.1f).coalesceKey,
        )
    }

    @Test
    fun everyBandAndAxisHasADistinctKey() {
        val keys = HashSet<String>()
        for (band in HslBandId.entries) {
            for (channel in HslChannel.entries) {
                val key = HslChange(band, channel, 0f).coalesceKey
                assertEquals("duplicate coalesce key $key", true, keys.add(key))
            }
        }
        assertEquals(HslBandId.entries.size * HslChannel.entries.size, keys.size)
    }

    @Test
    fun bandResetNeutralisesOnlyThatBand() {
        val dirty = recipe()
        val edited = HslChange(HslBandId.Orange, HslChannel.Hue, 0.7f).applyTo(dirty)
        val editedTwice = HslChange(HslBandId.Orange, HslChannel.Luminance, -0.4f)
            .applyTo(edited)

        assertEquals(0.7f, editedTwice.color.hsl.orange.h, tolerance)

        val reset = HslBandReset(HslBandId.Orange).applyTo(editedTwice)
        assertEquals(0f, reset.color.hsl.orange.h, tolerance)
        assertEquals(0f, reset.color.hsl.orange.s, tolerance)
        assertEquals(0f, reset.color.hsl.orange.l, tolerance)

        // A reset is its own undo entry and never coalesces.
        assertNull(HslBandReset(HslBandId.Orange).coalesceKey)
    }

    @Test
    fun hslChangeLeavesCurvesGradingAndCalibrationAlone() {
        val before = recipe()
        val after = HslChange(HslBandId.Magenta, HslChannel.Hue, 0.25f).applyTo(before)

        assertEquals(before.color.curves, after.color.curves)
        assertEquals(before.color.grading, after.color.grading)
        assertEquals(before.color.calibration, after.color.calibration)
    }

    @Test
    fun curveChangeCoalesceKeyIdentifiesChannelAndPoint() {
        val points = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
        assertEquals(
            "curve:rgb:3",
            CurveChange(CurveChannel.Rgb, points, pointIndex = 3).coalesceKey,
        )
        assertEquals(
            "curve:r:3",
            CurveChange(CurveChannel.Red, points, pointIndex = 3).coalesceKey,
        )
        assertNotEquals(
            CurveChange(CurveChannel.Rgb, points, pointIndex = 3).coalesceKey,
            CurveChange(CurveChannel.Rgb, points, pointIndex = 4).coalesceKey,
        )
        assertNotEquals(
            CurveChange(CurveChannel.Rgb, points, pointIndex = 3).coalesceKey,
            CurveChange(CurveChannel.Green, points, pointIndex = 3).coalesceKey,
        )
        // An add or a remove is always its own undo entry.
        assertNull(CurveChange(CurveChannel.Rgb, points).coalesceKey)
    }

    @Test
    fun curveChangeWritesOnlyItsOwnChannel() {
        val before = recipe()
        val edited = listOf(
            CurvePoint(0f, 0f),
            CurvePoint(0.5f, 0.75f),
            CurvePoint(1f, 1f),
        )
        val after = CurveChange(CurveChannel.Green, edited).applyTo(before)

        assertEquals(edited, after.color.curves.g)
        assertEquals(before.color.curves.rgb, after.color.curves.rgb)
        assertEquals(before.color.curves.r, after.color.curves.r)
        assertEquals(before.color.curves.b, after.color.curves.b)
        assertEquals(before.color.hsl, after.color.hsl)
    }
}

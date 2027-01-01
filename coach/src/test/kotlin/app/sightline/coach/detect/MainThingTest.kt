package app.sightline.coach.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MainThingTest {
    private val big = DetectRect(0.2f, 0.2f, 0.5f, 0.9f)

    @Test
    fun `friends side by side share one box`() {
        assertEquals(DetectRect(0.2f, 0.2f, 0.9f, 0.9f), MainThing.together(listOf(big, DetectRect(0.6f, 0.3f, 0.9f, 0.8f))))
    }

    @Test
    fun `a passer-by far behind doesn't count`() {
        assertEquals(big, MainThing.together(listOf(big, DetectRect(0.9f, 0.1f, 0.98f, 0.3f))))
        assertNull(MainThing.together(listOf(DetectRect(0.5f, 0.5f, 0.55f, 0.6f))))
        assertNull(MainThing.together(emptyList()))
    }

    @Test
    fun `the main thing is the clear one, not the table under it`() {
        val cup = Found("cup", 0.8f, DetectRect(0.4f, 0.4f, 0.6f, 0.7f))
        val table = Found("dining table", 0.9f, DetectRect(0f, 0.5f, 1f, 1f))
        val spoon = Found("spoon", 0.5f, DetectRect(0.7f, 0.6f, 0.8f, 0.7f))
        assertEquals(cup.box, MainThing.of(listOf(table, spoon, cup)))
        assertNull(MainThing.of(listOf(table)))
        val fridge = Found("refrigerator", 0.9f, table.box)
        assertEquals(listOf(cup.box, spoon.box), MainThing.subjects(listOf(table, fridge, cup, spoon)))
    }

    @Test
    fun `someone half out of the picture ends at its edge`() {
        assertEquals(DetectRect(0f, 0.2f, 0.3f, 1f), MainThing.together(listOf(DetectRect(-0.2f, 0.2f, 0.3f, 1.1f))))
    }
}

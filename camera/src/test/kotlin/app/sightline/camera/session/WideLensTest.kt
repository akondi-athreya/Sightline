package app.sightline.camera.session

import app.sightline.camera.session.WideLens.Lens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WideLensTest {
    private val main = Lens("0", 0.7f, false)

    @Test
    fun `the wide lens is found among depth, macro and tele`() {
        val wide = Lens("2", 0.42f, false)
        assertEquals(wide, WideLens.pick(main, listOf(Lens("3", 0.69f, false), wide, Lens("4", 2.1f, false))))
    }

    @Test
    fun `a camera of its own goes before the same lens as a part`() {
        val own = Lens("2", 0.42f, false)
        assertEquals(own, WideLens.pick(main, listOf(Lens("5", 0.421f, true), own)))
    }

    @Test
    fun `no wide lens, no button`() {
        assertNull(WideLens.pick(main, listOf(Lens("2", 0.65f, false), Lens("3", 0.05f, false))))
    }
}

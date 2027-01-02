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
    fun `no wide lens, nothing below 1x`() {
        assertNull(WideLens.pick(main, listOf(Lens("2", 0.65f, false), Lens("3", 0.05f, false))))
    }

    @Test
    fun `a listed camera that zooms out by itself goes before one that can't`() {
        val logical = Lens("2", 0.7f, false, 0.6f)
        assertEquals(logical, WideLens.roomier(main, listOf(Lens("3", 0.42f, false), logical)))
        // Nothing to gain, another view, or only a part: the phone's usual camera stays.
        assertNull(WideLens.roomier(main.copy(zoomsOutTo = 0.5f), listOf(logical)))
        assertNull(WideLens.roomier(main, listOf(logical.copy(reach = 2.1f))))
        assertNull(WideLens.roomier(main, listOf(logical.copy(partOfMain = true))))
        assertNull(WideLens.roomier(main, listOf(Lens("2", 0.7f, false))))
    }
}

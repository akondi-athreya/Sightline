package app.sightline.camera.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ZoomLimitTest {
    @Test
    fun `a zoom the lens does not report never reaches it`() {
        for (asked in listOf(0.6f, 0.99f, 0f, -1f, Float.NEGATIVE_INFINITY)) assertEquals(1f, zoomTheLensHas(asked, 1f, 10f))
        assertEquals(10f, zoomTheLensHas(Float.POSITIVE_INFINITY, 1f, 10f))
        assertEquals(0.6f, zoomTheLensHas(0.6f, 0.6f, 20f))
        assertEquals(0.6f, zoomTheLensHas(0.5f, 0.6f, 20f))
    }

    @Test
    fun `no usable answer from the lens, no request`() {
        assertNull(zoomTheLensHas(Float.NaN, 1f, 10f))
        assertNull(zoomTheLensHas(1f, 10f, 1f))
        assertNull(zoomTheLensHas(1f, 0f, 10f))
        assertNull(zoomTheLensHas(1f, Float.NaN, 10f))
    }
}

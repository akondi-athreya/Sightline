package app.sightline.coach.scene

import app.sightline.coach.detect.DetectRect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A picture prepared for matching: three sizes, plus the patches worth looking for.
 *
 * @param subject look for patches in this part only. Someone who walks sees near things grow faster
 *   than far ones, and then the wall behind must not outvote the subject.
 */
class ScenePicture(val image: GrayImage, internal val subject: DetectRect? = null) {
    /** The same picture, seen for what is inside [box]; all of it when there is too little to hold on to. */
    fun of(box: DetectRect): ScenePicture = ScenePicture(image, box).takeIf { it.patches.size >= ENOUGH } ?: ScenePicture(image)

    internal val half = image.half()
    internal val quarter = half.half()

    /** Patch centres (pixels from the picture's centre) that have detail in both directions. */
    internal val patches: List<Patch> by lazy(LazyThreadSafetyMode.NONE) { findPatches(image, subject) }

    internal class Patch(val x: Float, val y: Float)

    private companion object {
        const val COLUMNS = 8
        const val ROWS = 10
        const val RADIUS = 5
        const val MIN_CORNER = 4f
        const val ENOUGH = 10

        /** In each grid cell, the spot where a small move in ANY direction changes the picture. */
        fun findPatches(image: GrayImage, part: DetectRect?): List<Patch> {
            val w = image.width
            val h = image.height
            val p = image.pixels
            val out = ArrayList<Patch>(COLUMNS * ROWS)
            val columns = if (w <= h) COLUMNS else ROWS
            val rows = if (w <= h) ROWS else COLUMNS
            val left = ((part?.left ?: 0f).coerceIn(0f, 1f) * w).toInt()
            val top = ((part?.top ?: 0f).coerceIn(0f, 1f) * h).toInt()
            val wide = ((part?.right ?: 1f).coerceIn(0f, 1f) * w).toInt() - left
            val high = ((part?.bottom ?: 1f).coerceIn(0f, 1f) * h).toInt() - top
            for (row in 0 until rows) {
                for (column in 0 until columns) {
                    val x0 = max(RADIUS + 1, left + column * wide / columns)
                    val x1 = min(w - RADIUS - 2, left + (column + 1) * wide / columns)
                    val y0 = max(RADIUS + 1, top + row * high / rows)
                    val y1 = min(h - RADIUS - 2, top + (row + 1) * high / rows)
                    var best = 0f
                    var bx = 0
                    var by = 0
                    var cy = y0
                    while (cy <= y1) {
                        var cx = x0
                        while (cx <= x1) {
                            var xx = 0f
                            var yy = 0f
                            var xy = 0f
                            for (dy in -RADIUS..RADIUS step 2) {
                                for (dx in -RADIUS..RADIUS step 2) {
                                    val i = (cy + dy) * w + cx + dx
                                    val gx = p[i + 1] - p[i - 1]
                                    val gy = p[i + w] - p[i - w]
                                    xx += gx * gx
                                    yy += gy * gy
                                    xy += gx * gy
                                }
                            }
                            val n = 36f
                            val half = (xx + yy) / 2f / n
                            val diff = (xx - yy) / 2f / n
                            val cross = xy / n
                            val corner = half - sqrt(diff * diff + cross * cross)
                            if (corner > best) {
                                best = corner
                                bx = cx
                                by = cy
                            }
                            cx += 3
                        }
                        cy += 3
                    }
                    if (best >= MIN_CORNER) out.add(Patch(bx - (w - 1) / 2f, by - (h - 1) / 2f))
                }
            }
            return out
        }
    }
}

/**
 * @property shift where the first picture went.
 * @property agreement share of the visible patches that agree on [shift], 0..1.
 * @property support how many patches agree.
 */
data class SceneMatch(val shift: SceneShift, val agreement: Float, val support: Int) {
    val isReliable: Boolean get() = support >= 7 && agreement >= 0.34f
}

/**
 * Finds where a scene went between two pictures.
 *
 * First a coarse search over the whole picture at a quarter of the size, then many small patches,
 * each found on its own, then a vote. The vote is what makes the box stick to the SCENE: a person
 * walking through moves only the patches on them, and those are outvoted by the wall behind.
 */
object SceneMatcher {

    /**
     * @param prior the best guess so far.
     * @param reach how far from [prior] to look, as a fraction of the picture.
     * @param scales extra zoom factors to try on top of [prior].
     * @param sensed where the phone's own motion sensor says the picture went, if it has one. A shift
     *   far from it needs clearly more patches, which stops a big passer-by from winning on a plain wall.
     * @param slack how many pixels [sensed] may be wrong by.
     */
    fun match(
        from: ScenePicture,
        to: ScenePicture,
        prior: SceneShift = SceneShift.NONE,
        reach: Float = 0.3f,
        scales: FloatArray = ONE,
        sensed: SceneShift? = null,
        slack: Float = 8f,
    ): SceneMatch? {
        if (from.image.width != to.image.width || from.image.height != to.image.height) return null
        if (from.patches.size < MIN_PATCHES) return null
        var best: SceneMatch? = null
        // A person can outscore the wall in the coarse search, so the prior itself is always tried.
        val starts = ArrayList<SceneShift>(3)
        starts.add(prior)
        for (scale in scales) {
            val guess = prior.zoomed(scale)
            if (scale != 1f) starts.add(guess)
            coarse(from.quarter, to.quarter, guess, reach)?.let { starts.add(it) }
        }
        for (start in starts) {
            val found = refine(from, to, start, sensed, slack) ?: continue
            val current = best
            if (current == null || found.support * worth(found.shift, sensed, slack) > current.support * worth(current.shift, sensed, slack)) best = found
            if (found.agreement > GOOD_AGREEMENT && found.support >= GOOD_SUPPORT) break
        }
        return best
    }

    /**
     * True when [to] still looks like [from] as a whole, moved by less than [within] of the picture.
     * For skies and walls with too little detail for patches.
     */
    fun resembles(from: ScenePicture, to: ScenePicture, within: Float): Boolean {
        if (from.image.width != to.image.width || from.image.height != to.image.height) return false
        return coarse(from.quarter, to.quarter, SceneShift.NONE, within, atLeast = SAME_LOOK) != null
    }

    private fun worth(shift: SceneShift, sensed: SceneShift?, slack: Float): Float {
        if (sensed == null) return 1f
        val off = max(abs(shift.tx - sensed.tx), abs(shift.ty - sensed.ty))
        return if (off > slack) FAR_WORTH else 1f
    }

    /** Best overlap of the two small pictures, by correlation, so a change in light is harmless. */
    private fun coarse(
        from: GrayImage, to: GrayImage, prior: SceneShift, reach: Float, atLeast: Float = MIN_COARSE,
    ): SceneShift? {
        val w = from.width
        val h = from.height
        val warped = FloatArray(w * h)
        val inverse = SceneShift(prior.a, prior.b, 0f, 0f).inverse()
        val mx = (w - 1) / 2f
        val my = (h - 1) / 2f
        for (y in 0 until h) for (x in 0 until w) {
            val sx = inverse.mapX(x - mx, y - my) + mx
            val sy = inverse.mapY(x - mx, y - my) + my
            warped[y * w + x] = from.sample(sx, sy)
        }
        val px = (prior.tx / 4f).toInt()
        val py = (prior.ty / 4f).toInt()
        val rx = max(2, (w * reach).toInt())
        val ry = max(2, (h * reach).toInt())
        var best = atLeast
        var bx = 0
        var by = 0
        var found = false
        for (dy in py - ry..py + ry) {
            val y0 = max(0, dy)
            val y1 = min(h, h + dy)
            if (y1 - y0 < h * MIN_OVERLAP) continue
            for (dx in px - rx..px + rx) {
                val x0 = max(0, dx)
                val x1 = min(w, w + dx)
                if (x1 - x0 < w * MIN_OVERLAP) continue
                var n = 0
                var sa = 0f
                var sb = 0f
                var saa = 0f
                var sbb = 0f
                var sab = 0f
                for (y in y0 until y1) {
                    val rowTo = y * w
                    val rowFrom = (y - dy) * w - dx
                    for (x in x0 until x1) {
                        val a = warped[rowFrom + x]
                        if (a.isNaN()) continue
                        val b = to.pixels[rowTo + x]
                        n++
                        sa += a
                        sb += b
                        saa += a * a
                        sbb += b * b
                        sab += a * b
                    }
                }
                if (n < w * h / 6) continue
                val score = correlation(n, sa, sb, saa, sbb, sab)
                if (score > best) {
                    best = score
                    bx = dx
                    by = dy
                    found = true
                }
            }
        }
        return if (found) prior.copy(tx = bx * 4f, ty = by * 4f) else null
    }

    private fun refine(from: ScenePicture, to: ScenePicture, start: SceneShift, sensed: SceneShift?, slack: Float): SceneMatch? {
        val rough = vote(from, to, start, sensed, slack, level = 1) ?: return null
        return vote(from, to, rough.shift, sensed, slack, level = 0) ?: rough
    }

    /** One pass: find every patch near where [start] puts it, then fit the shift most agree on. */
    private fun vote(
        from: ScenePicture, to: ScenePicture, start: SceneShift, sensed: SceneShift?, slack: Float,
        level: Int,
    ): SceneMatch? {
        val div = if (level == 1) 2f else 1f
        val source = if (level == 1) from.half else from.image
        val target = if (level == 1) to.half else to.image
        val radius = if (level == 1) 4 else 5
        val search = if (level == 1) 4 else 2
        val mx = (source.width - 1) / 2f
        val my = (source.height - 1) / 2f
        val inverse = start.inverse()
        val size = 2 * radius + 1
        val template = FloatArray(size * size)

        val count = from.patches.size
        val px = FloatArray(count)
        val py = FloatArray(count)
        val qx = FloatArray(count)
        val qy = FloatArray(count)
        var visible = 0
        var n = 0
        for (patch in from.patches) {
            val cx = (start.mapX(patch.x, patch.y) / div + mx)
            val cy = (start.mapY(patch.x, patch.y) / div + my)
            val ix = Math.round(cx)
            val iy = Math.round(cy)
            val margin = radius + 1
            if (ix < margin || iy < margin || ix >= target.width - margin || iy >= target.height - margin) continue
            // The patch as it should look in the second picture.
            var ok = true
            var sa = 0f
            var saa = 0f
            var k = 0
            loop@ for (dy in -radius..radius) for (dx in -radius..radius) {
                val ux = (ix + dx - mx) * div
                val uy = (iy + dy - my) * div
                val v = source.sample(inverse.mapX(ux, uy) / div + mx, inverse.mapY(ux, uy) / div + my)
                if (v.isNaN()) {
                    ok = false
                    break@loop
                }
                template[k++] = v
                sa += v
                saa += v * v
            }
            if (!ok) continue
            visible++
            val side = 2 * search + 1
            val scores = FloatArray(side * side) { -1f }
            var best = MIN_PATCH
            var bi = -1
            for (oy in -search..search) for (ox in -search..search) {
                val tx = ix + ox
                val ty = iy + oy
                if (tx - radius < 0 || ty - radius < 0 || tx + radius >= target.width || ty + radius >= target.height) continue
                var sb = 0f
                var sbb = 0f
                var sab = 0f
                k = 0
                for (dy in -radius..radius) {
                    val row = (ty + dy) * target.width + tx
                    for (dx in -radius..radius) {
                        val b = target.pixels[row + dx]
                        sb += b
                        sbb += b * b
                        sab += b * template[k++]
                    }
                }
                val s = correlation(size * size, sa, sb, saa, sbb, sab)
                val i = (oy + search) * side + ox + search
                scores[i] = s
                if (s > best) {
                    best = s
                    bi = i
                }
            }
            if (bi < 0) continue
            val ox = bi % side
            val oy = bi / side
            val fx = if (ox in 1 until side - 1) peak(scores[bi - 1], scores[bi], scores[bi + 1]) else 0f
            val fy = if (oy in 1 until side - 1) peak(scores[bi - side], scores[bi], scores[bi + side]) else 0f
            // The template was cut around the whole pixel, so map that pixel back, not the patch.
            val ux = (ix - mx) * div
            val uy = (iy - my) * div
            px[n] = inverse.mapX(ux, uy)
            py[n] = inverse.mapY(ux, uy)
            qx[n] = (ix - mx + ox - search + fx) * div
            qy[n] = (iy - my + oy - search + fy) * div
            n++
        }
        if (visible < MIN_PATCHES || n < MIN_PATCHES) return null
        return fit(px, py, qx, qy, n, visible, start, sensed, slack, tolerance = if (level == 1) 3f else 1.5f, close = from.subject != null)
    }

    /** The shift with the most patches behind it: try pairs, keep the best, polish on its voters. */
    private fun fit(
        px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
        n: Int, visible: Int, start: SceneShift, sensed: SceneShift?, slack: Float, tolerance: Float, close: Boolean,
    ): SceneMatch? {
        var best: SceneShift? = null
        var votes = 0f
        fun count(s: SceneShift): Int {
            var c = 0
            for (i in 0 until n) {
                if (abs(s.mapX(px[i], py[i]) - qx[i]) < tolerance && abs(s.mapY(px[i], py[i]) - qy[i]) < tolerance) c++
            }
            return c
        }
        fun weigh(s: SceneShift): Float = count(s) * worth(s, sensed, slack)
        for (i in 0 until n) {
            // One patch: keep the zoom and turn we had.
            val single = start.copy(
                tx = qx[i] - (start.a * px[i] - start.b * py[i]),
                ty = qy[i] - (start.b * px[i] + start.a * py[i]),
            )
            val c = weigh(single)
            if (c > votes) {
                votes = c
                best = single
            }
        }
        var i = 0
        while (i < n) {
            val j = (i + n / 2) % n
            val dx = px[j] - px[i]
            val dy = py[j] - py[i]
            val d = dx * dx + dy * dy
            if (d > if (close) CLOSE_PAIR_SPAN else MIN_PAIR_SPAN) {
                val ex = qx[j] - qx[i]
                val ey = qy[j] - qy[i]
                val a = (dx * ex + dy * ey) / d
                val b = (dx * ey - dy * ex) / d
                val pair = SceneShift(a, b, qx[i] - (a * px[i] - b * py[i]), qy[i] - (b * px[i] + a * py[i]))
                if (plausible(pair, start)) {
                    val c = weigh(pair)
                    if (c > votes + 1) {
                        votes = c
                        best = pair
                    }
                }
            }
            i++
        }
        var shift = best ?: return null
        repeat(3) {
            val polished = leastSquares(px, py, qx, qy, n, shift, tolerance, if (close) CLOSE_SPREAD else MIN_SPREAD) ?: return@repeat
            if (plausible(polished, start) && weigh(polished) >= votes - 1f) {
                shift = polished
                votes = max(votes, weigh(polished))
            }
        }
        val support = count(shift)
        if (support < MIN_PATCHES) return null
        return SceneMatch(shift, support.toFloat() / visible, support)
    }

    private fun leastSquares(
        px: FloatArray, py: FloatArray, qx: FloatArray, qy: FloatArray,
        n: Int, shift: SceneShift, tolerance: Float, minSpread: Float,
    ): SceneShift? {
        var c = 0
        var mpx = 0f
        var mpy = 0f
        var mqx = 0f
        var mqy = 0f
        val keep = BooleanArray(n)
        for (i in 0 until n) {
            if (abs(shift.mapX(px[i], py[i]) - qx[i]) >= tolerance) continue
            if (abs(shift.mapY(px[i], py[i]) - qy[i]) >= tolerance) continue
            keep[i] = true
            c++
            mpx += px[i]
            mpy += py[i]
            mqx += qx[i]
            mqy += qy[i]
        }
        if (c < MIN_PATCHES) return null
        mpx /= c
        mpy /= c
        mqx /= c
        mqy /= c
        var d = 0f
        var dot = 0f
        var cross = 0f
        for (i in 0 until n) {
            if (!keep[i]) continue
            val x = px[i] - mpx
            val y = py[i] - mpy
            val u = qx[i] - mqx
            val v = qy[i] - mqy
            d += x * x + y * y
            dot += x * u + y * v
            cross += x * v - y * u
        }
        // A few patches close together say where the scene is, not how much it turned.
        val a: Float
        val b: Float
        if (d / c < minSpread) {
            a = shift.a
            b = shift.b
        } else {
            a = dot / d
            b = cross / d
        }
        return SceneShift(a, b, mqx - (a * mpx - b * mpy), mqy - (b * mpx + a * mpy))
    }

    private fun plausible(shift: SceneShift, start: SceneShift): Boolean {
        val ratio = shift.scale / start.scale
        return ratio in 0.8f..1.25f && abs(shift.b) <= 0.3f * shift.scale
    }

    private fun peak(before: Float, at: Float, after: Float): Float {
        val curve = before - 2f * at + after
        if (curve >= -1e-6f) return 0f
        return ((before - after) / (2f * curve)).coerceIn(-0.5f, 0.5f)
    }

    private fun correlation(n: Int, sa: Float, sb: Float, saa: Float, sbb: Float, sab: Float): Float {
        val va = saa - sa * sa / n
        val vb = sbb - sb * sb / n
        if (va < n * MIN_VARIANCE || vb < n * MIN_VARIANCE) return -1f
        return (sab - sa * sb / n) / sqrt(va * vb)
    }

    val ONE = floatArrayOf(1f)

    private const val FAR_WORTH = 0.35f
    private const val MIN_PATCHES = 5
    private const val MIN_COARSE = 0.3f
    private const val SAME_LOOK = 0.93f
    private const val MIN_OVERLAP = 0.35f
    private const val MIN_PATCH = 0.7f
    private const val MIN_VARIANCE = 2f
    private const val MIN_PAIR_SPAN = 400f
    private const val MIN_SPREAD = 300f

    /** All patches of one subject are close together, and how fast it grows is just what counts. */
    private const val CLOSE_PAIR_SPAN = 200f
    private const val CLOSE_SPREAD = 50f
    private const val GOOD_AGREEMENT = 0.75f
    private const val GOOD_SUPPORT = 20
}

package com.kitaab.reader.ui.reader

import androidx.compose.ui.geometry.Offset
import kotlin.math.sqrt

/**
 * The geometry of a page being turned, in the page's own coordinates (0..w, 0..h).
 *
 * The page is lifted at corner `c` (a right-hand corner) and that corner is held at `t`.
 * The fold line is the perpendicular bisector of c–t. Everything on c's side of the fold
 * is lifted off and appears mirrored across the fold as the back of the page (the flap).
 */
class CurlGeometry private constructor(
    /** A point on the fold line. */
    val mid: Offset,
    /** Unit normal of the fold, pointing towards the lifted side. */
    val normal: Offset,
    /** Distance from the fold to the held corner: how wide the flap is. */
    val flapDepth: Float,
    /** The part of the page still lying flat. */
    val front: List<Offset>,
    /** The part of the page lifted away, which uncovers the page below. */
    val lifted: List<Offset>,
    /** The back of the lifted part, mirrored across the fold. */
    val flap: List<Offset>,
) {
    /** The reflection across the fold as an affine matrix [a, b, c, d, e, f]: x' = a·x + b·y + c, y' = d·x + e·y + f. */
    fun reflection(): FloatArray {
        val nx = normal.x; val ny = normal.y
        val k = 2f * (mid.x * nx + mid.y * ny)
        return floatArrayOf(1f - 2f * nx * nx, -2f * nx * ny, k * nx, -2f * nx * ny, 1f - 2f * ny * ny, k * ny)
    }

    companion object {
        /** Null when the corner has not moved, so nothing is folded. */
        fun of(w: Float, h: Float, cornerY: Float, held: Offset): CurlGeometry? {
            val c = Offset(w, cornerY)
            val dx = c.x - held.x; val dy = c.y - held.y
            val len = sqrt(dx * dx + dy * dy)
            if (len < 0.5f) return null
            val n = Offset(dx / len, dy / len)
            val m = Offset((c.x + held.x) / 2f, (c.y + held.y) / 2f)
            val page = listOf(Offset(0f, 0f), Offset(w, 0f), Offset(w, h), Offset(0f, h))
            val lifted = clip(page, m, n, keepPositive = true)
            val front = clip(page, m, n, keepPositive = false)
            val flap = lifted.map { reflect(it, m, n) }
            return CurlGeometry(m, n, len / 2f, front, lifted, flap)
        }

        /** Keeps the corner attached to the spine (the left edge): it can be at most one page-width from it. */
        fun constrain(held: Offset, w: Float, h: Float, cornerY: Float): Offset {
            var x = held.x.coerceIn(-w, w)
            // A bottom corner stays at or above the bottom edge, a top corner at or below the top edge.
            var y = if (cornerY > 0f) held.y.coerceIn(h * 0.05f, h) else held.y.coerceIn(0f, h * 0.95f)
            val sx = x; val sy = y - cornerY
            val d = sqrt(sx * sx + sy * sy)
            if (d > w) {
                x = sx / d * w
                y = cornerY + sy / d * w
            }
            return Offset(x, y)
        }

        fun reflect(p: Offset, m: Offset, n: Offset): Offset {
            val d = 2f * ((p.x - m.x) * n.x + (p.y - m.y) * n.y)
            return Offset(p.x - d * n.x, p.y - d * n.y)
        }

        /** Sutherland–Hodgman clip of a convex polygon by one half-plane. */
        fun clip(poly: List<Offset>, m: Offset, n: Offset, keepPositive: Boolean): List<Offset> {
            fun side(p: Offset): Float {
                val d = (p.x - m.x) * n.x + (p.y - m.y) * n.y
                return if (keepPositive) d else -d
            }
            val out = ArrayList<Offset>(poly.size + 2)
            for (i in poly.indices) {
                val a = poly[i]
                val b = poly[(i + 1) % poly.size]
                val sa = side(a)
                val sb = side(b)
                if (sa >= 0f) out += a
                if ((sa >= 0f) != (sb >= 0f)) {
                    val t = sa / (sa - sb)
                    out += Offset(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
                }
            }
            return out
        }

        /** A point on the quadratic Bézier a → b with control q. */
        fun bezier(a: Offset, q: Offset, b: Offset, p: Float): Offset {
            val u = 1f - p
            return Offset(u * u * a.x + 2f * u * p * q.x + p * p * b.x, u * u * a.y + 2f * u * p * q.y + p * p * b.y)
        }
    }
}

package com.kitaab.reader.ui.reader

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asAndroidColorFilter
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kitaab.reader.pdf.Crop
import com.kitaab.reader.pdf.PdfDocument
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

/** A page turn in progress. Sizes are those of the page being lifted. */
private data class Turn(val forward: Boolean, val cornerY: Float, val w: Float, val h: Float)

/** Where a page sits on screen and its rendered bitmap, if ready. */
private class PageSlot(val rect: Rect, val bitmap: Bitmap?, val failed: Boolean)

@Stable
private class CurlState(start: Int) {
    var index by mutableIntStateOf(start)
    var turn by mutableStateOf<Turn?>(null)
    /** Where the lifted corner is held, in the lifted page's coordinates. */
    var corner by mutableStateOf(Offset.Zero)
    var busy by mutableStateOf(false)
}

/**
 * Pages turned like a paper book: drag a page (or tap the edge) and its corner curls over,
 * showing the next page underneath. Pinch to zoom the current page.
 */
@Composable
fun CurlPages(
    doc: PdfDocument,
    startPage: Int,
    paper: Paper,
    trim: Boolean,
    jumps: Flow<Jump>,
    onPage: (Int) -> Unit,
    onTap: (Float) -> Unit,
) {
    val count = doc.pageCount
    val state = remember(doc) { CurlState(startPage.coerceIn(0, count - 1)) }
    val zoom = remember { ZoomState() }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    var area by remember { mutableStateOf(IntSize.Zero) }
    val tap by rememberUpdatedState(onTap)

    LaunchedEffect(state) {
        snapshotFlow { state.index }.collect {
            zoom.reset()
            onPage(it)
        }
    }

    // The page area: small margins, more at the bottom for the page-number line.
    val side = with(density) { 10.dp.toPx() }
    val top = with(density) { 10.dp.toPx() }
    val bottom = with(density) { 30.dp.toPx() }
    val avail = Rect(side, top, area.width - side, area.height - bottom)

    fun fit(aspect: Float): Rect {
        if (avail.width <= 0f || avail.height <= 0f || aspect <= 0f) return Rect.Zero
        var w = avail.width
        var h = w / aspect
        if (h > avail.height) {
            h = avail.height
            w = h * aspect
        }
        return Rect(Offset(avail.center.x - w / 2f, avail.center.y - h / 2f), Size(w, h))
    }

    // Keep the current page and its neighbours measured and rendered. key() lets each page's
    // bitmap follow it when the current page changes, so nothing flickers after a turn.
    val i = state.index
    val slots = HashMap<Int, PageSlot>()
    for (idx in (i - 1)..(i + 1)) {
        if (idx !in 0 until count) continue
        key(idx) {
            val crop by rememberCrop(doc, idx, trim)
            val rect = fit(doc.aspect(idx, crop ?: Crop.NONE))
            val quality = if (idx == i) zoom.quality else 1
            val page = rememberPageBitmap(doc, idx, crop, (rect.width * quality).toInt())
            if (crop != null) slots[idx] = PageSlot(rect, page.bitmap, page.failed)
        }
    }
    val pages by rememberUpdatedState(slots)

    fun finish(t: Turn, complete: Boolean) {
        if (complete) state.index += if (t.forward) 1 else -1
        state.turn = null
        state.busy = false
    }

    /** Starts a turn for a drag; false when there is no page that way. */
    fun begin(forward: Boolean, at: Offset): Boolean {
        val cur = state.index
        val front = if (forward) cur else cur - 1
        if (front < 0 || (forward && cur >= count - 1)) return false
        val r = pages[front]?.rect ?: return false
        if (pages[if (forward) cur + 1 else cur] == null) return false
        val cy = if (at.y > r.center.y) r.height else 0f
        state.turn = Turn(forward, cy, r.width, r.height)
        state.corner = Offset(if (forward) r.width else -r.width, cy)
        state.busy = true
        return true
    }

    fun drag(d: Offset) {
        val t = state.turn ?: return
        val raw = if (t.forward) Offset(t.w + d.x, t.cornerY + d.y * 0.6f)
        else Offset(-t.w + d.x * 2f, t.cornerY + d.y * 0.6f)
        state.corner = CurlGeometry.constrain(raw, t.w, t.h, t.cornerY)
    }

    fun release(vx: Float) {
        val t = state.turn ?: return
        val c = state.corner
        val progress = if (t.forward) (t.w - c.x) / (2f * t.w) else (c.x + t.w) / (2f * t.w)
        val fling = if (t.forward) -vx else vx
        val complete = if (abs(vx) > 900f) fling > 0f else progress > 0.3f
        val end = Offset(if (t.forward == complete) -t.w else t.w, t.cornerY)
        val ms = (abs(end.x - c.x) / (2f * t.w) * 480f).toInt().coerceIn(140, 480)
        scope.launch {
            try {
                Animatable(c, Offset.VectorConverter).animateTo(end, tween(ms, easing = FastOutSlowInEasing)) {
                    state.corner = CurlGeometry.constrain(value, t.w, t.h, t.cornerY)
                }
            } finally {
                finish(t, complete)
            }
        }
    }

    /** A whole page turn on its own, for taps and volume keys. */
    suspend fun animatedTurn(forward: Boolean) {
        val cur = state.index
        if ((forward && cur >= count - 1) || (!forward && cur <= 0)) return
        zoom.reset()
        val r = pages[if (forward) cur else cur - 1]?.rect
        if (r == null || r.width <= 0f) {
            state.index = cur + if (forward) 1 else -1
            return
        }
        val t = Turn(forward, r.height, r.width, r.height)
        val start = Offset(r.width, r.height)
        val end = Offset(-r.width, r.height)
        val lift = Offset(r.width * 0.35f, r.height * 0.72f)
        state.turn = t
        state.corner = if (forward) start else end
        state.busy = true
        try {
            Animatable(0f).animateTo(1f, tween(560, easing = FastOutSlowInEasing)) {
                val p = if (forward) value else 1f - value
                state.corner = CurlGeometry.constrain(CurlGeometry.bezier(start, lift, end, p), t.w, t.h, t.cornerY)
            }
        } finally {
            finish(t, true)
        }
    }

    LaunchedEffect(state) {
        jumps.collect { j ->
            snapshotFlow { state.busy }.first { !it }
            if (j.delta != 0) animatedTurn(j.delta > 0)
            else state.index = j.page.coerceIn(0, count - 1)
        }
    }

    val painter = remember { CurlPainter() }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { area = it }
            .pointerInput(state) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val start = down.position
                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, start)
                    var moved = false
                    var dragging = false
                    var pinched = false
                    while (true) {
                        val ev = awaitPointerEvent()
                        val pressed = ev.changes.count { it.pressed }
                        if (!dragging && (pressed >= 2 || zoom.zoomed)) {
                            // Zoom and pan the current page.
                            if (pressed >= 2) pinched = true
                            val rect = pages[state.index]?.rect ?: Rect.Zero
                            val pan = ev.calculatePan()
                            if (pan.getDistance() > 0.5f) moved = moved || pinched || (ev.changes.firstOrNull()?.let { (it.position - start).getDistance() > slop } == true)
                            val s = (zoom.scale * ev.calculateZoom()).coerceIn(1f, 5f)
                            val maxX = ((rect.width * s - size.width) / 2f).coerceAtLeast(0f)
                            val maxY = ((rect.height * s - size.height) / 2f).coerceAtLeast(0f)
                            val o = zoom.offset + pan
                            zoom.scale = s
                            zoom.offset = Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
                            ev.changes.forEach { if (it.positionChanged()) it.consume() }
                            if (pressed == 0) {
                                if (zoom.scale < 1.05f) zoom.reset()
                                if (!moved && !pinched) tap(start.x / size.width)
                                break
                            }
                            continue
                        }
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        tracker.addPosition(ch.uptimeMillis, ch.position)
                        if (!ch.pressed) {
                            if (dragging) release(tracker.calculateVelocity().x)
                            else if (!moved && !pinched) tap(start.x / size.width)
                            break
                        }
                        val d = ch.position - start
                        if (!moved && d.getDistance() > slop) {
                            moved = true
                            if (!state.busy && abs(d.x) > abs(d.y)) dragging = begin(forward = d.x < 0f, at = start)
                        }
                        if (dragging) {
                            drag(d)
                            ch.consume()
                        }
                    }
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val z = zoom.scale
            val zo = zoom.offset
            val turn = state.turn
            val corner = state.corner
            drawIntoCanvas { c ->
                painter.draw(c.nativeCanvas, paper, pages, state.index, turn, corner, z, zo, density.density)
            }
        }
        val cur = pages[i]
        if (cur == null || (cur.bitmap == null && !cur.failed)) {
            CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp), color = paper.muted, strokeWidth = 2.dp)
        } else if (cur.bitmap == null) {
            Text("Page ${i + 1} could not be shown", color = paper.muted, modifier = Modifier.align(Alignment.Center))
        }
    }
}

/** Draws the book: the page stack, the page, and a curling page when one is being turned. */
private class CurlPainter {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rectF = RectF()
    private val matrix = Matrix()

    fun draw(
        nc: android.graphics.Canvas,
        paper: Paper,
        pages: Map<Int, PageSlot>,
        index: Int,
        turn: Turn?,
        corner: Offset,
        zoom: Float,
        zoomOffset: Offset,
        dp: Float,
    ) {
        nc.drawColor(paper.desk.toArgb())
        val filter = paper.filter?.asAndroidColorFilter()
        bmpPaint.colorFilter = filter
        shaderPaint.colorFilter = filter

        if (turn == null) {
            val p = pages[index] ?: return
            nc.save()
            if (zoom > 1.01f) {
                val cx = p.rect.center.x
                val cy = p.rect.center.y
                nc.translate(cx + zoomOffset.x, cy + zoomOffset.y)
                nc.scale(zoom, zoom)
                nc.translate(-cx, -cy)
            }
            drawPage(nc, p, paper, dp, stack = true)
            nc.restore()
            return
        }

        val front = pages[if (turn.forward) index else index - 1]
        val under = pages[if (turn.forward) index + 1 else index]
        if (under != null) drawPage(nc, under, paper, dp, stack = true)
        if (front == null) return

        val r = front.rect
        val g = CurlGeometry.of(turn.w, turn.h, turn.cornerY, corner)
        nc.save()
        nc.translate(r.left, r.top)
        if (g == null) {
            nc.translate(-r.left, -r.top)
            drawPage(nc, front, paper, dp, stack = false)
            nc.restore()
            return
        }

        // The fold's shadow on the page below.
        if (g.lifted.size > 2) {
            val len = min(g.flapDepth, turn.w * 0.3f) + 8f * dp
            shade.shader = LinearGradient(
                g.mid.x, g.mid.y, g.mid.x + g.normal.x * len, g.mid.y + g.normal.y * len,
                0x55000000, 0x00000000, Shader.TileMode.CLAMP,
            )
            nc.drawPath(polyPath(g.lifted), shade)
        }

        // The part of the page still lying flat.
        if (g.front.size > 2) {
            val frontPath = polyPath(g.front)
            val bmp = front.bitmap
            if (bmp != null) {
                shaderPaint.shader = bitmapShader(bmp, turn.w, turn.h, reflect = null)
                shaderPaint.alpha = 255
                nc.drawPath(frontPath, shaderPaint)
            } else {
                fill.color = paper.background.toArgb()
                nc.drawPath(frontPath, fill)
            }
            spine(nc, frontPath, turn.w)
        }

        // The back of the turning page.
        if (g.flap.size > 2) {
            val flapPath = polyPath(g.flap)
            fill.color = paper.pageBack.toArgb()
            fill.setShadowLayer(12f * dp, 0f, 0f, 0x4D000000)
            nc.drawPath(flapPath, fill)
            fill.clearShadowLayer()

            // Ink showing through the paper, mirrored.
            front.bitmap?.let { bmp ->
                shaderPaint.shader = bitmapShader(bmp, turn.w, turn.h, reflect = g.reflection())
                shaderPaint.alpha = 30
                nc.drawPath(flapPath, shaderPaint)
                shaderPaint.alpha = 255
            }

            // Light falls off across the curl: dark at the fold, a highlight, then shade at the edge.
            val tip = Offset(g.mid.x - g.normal.x * g.flapDepth, g.mid.y - g.normal.y * g.flapDepth)
            shade.shader = LinearGradient(
                g.mid.x, g.mid.y, tip.x, tip.y,
                intArrayOf(0x40000000, 0x10FFFFFF, 0x00000000, 0x22000000),
                floatArrayOf(0f, 0.12f, 0.6f, 1f),
                Shader.TileMode.CLAMP,
            )
            nc.drawPath(flapPath, shade)
        }
        nc.restore()
    }

    /** One page lying flat: its shadow, the edges of the pages under it, the page, and the spine. */
    private fun drawPage(nc: android.graphics.Canvas, p: PageSlot, paper: Paper, dp: Float, stack: Boolean) {
        val r = p.rect
        if (r.width <= 0f) return
        if (stack) {
            // A few page edges peeking out on the right, so it reads as a book.
            for (k in 3 downTo 1) {
                val off = k * 1.6f * dp
                rectF.set(r.left, r.top + off * 0.35f, r.right + off, r.bottom + off * 0.35f)
                fill.color = blend(paper.background.toArgb(), paper.desk.toArgb(), 0.25f + 0.12f * k)
                if (k == 3) fill.setShadowLayer(9f * dp, 0f, 2f * dp, 0x38000000)
                nc.drawRect(rectF, fill)
                fill.clearShadowLayer()
            }
        }
        rectF.set(r.left, r.top, r.right, r.bottom)
        fill.color = paper.background.toArgb()
        if (!stack) fill.setShadowLayer(6f * dp, 0f, 1f * dp, 0x30000000)
        nc.drawRect(rectF, fill)
        fill.clearShadowLayer()
        p.bitmap?.let { nc.drawBitmap(it, null, rectF, bmpPaint) }
        // The spine's shadow along the left edge.
        shade.shader = LinearGradient(r.left, 0f, r.left + r.width * 0.06f, 0f, 0x26000000, 0x00000000, Shader.TileMode.CLAMP)
        nc.drawRect(r.left, r.top, r.left + r.width * 0.06f, r.bottom, shade)
    }

    private fun spine(nc: android.graphics.Canvas, clip: Path, w: Float) {
        shade.shader = LinearGradient(0f, 0f, w * 0.06f, 0f, 0x26000000, 0x00000000, Shader.TileMode.CLAMP)
        nc.save()
        nc.clipPath(clip)
        nc.drawRect(0f, -10000f, w * 0.06f, 10000f, shade)
        nc.restore()
    }

    private fun bitmapShader(bmp: Bitmap, w: Float, h: Float, reflect: FloatArray?): BitmapShader {
        val s = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        matrix.reset()
        matrix.setScale(w / bmp.width, h / bmp.height)
        if (reflect != null) {
            val m = Matrix()
            m.setValues(floatArrayOf(reflect[0], reflect[1], reflect[2], reflect[3], reflect[4], reflect[5], 0f, 0f, 1f))
            matrix.postConcat(m)
        }
        s.setLocalMatrix(matrix)
        return s
    }

    private fun polyPath(poly: List<Offset>): Path {
        val p = Path()
        poly.forEachIndexed { k, o -> if (k == 0) p.moveTo(o.x, o.y) else p.lineTo(o.x, o.y) }
        p.close()
        return p
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(x: Int, y: Int) = (x + (y - x) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or
            (ch((a shr 16) and 0xFF, (b shr 16) and 0xFF) shl 16) or
            (ch((a shr 8) and 0xFF, (b shr 8) and 0xFF) shl 8) or
            ch(a and 0xFF, b and 0xFF)
    }
}

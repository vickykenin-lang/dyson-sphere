package com.kitaab.reader.ui.reader

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kitaab.reader.pdf.Crop
import com.kitaab.reader.pdf.PdfDocument
import kotlinx.coroutines.CancellationException

@Stable
class ZoomState {
    var scale by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)
    var contentSize by mutableStateOf(IntSize.Zero)
    val zoomed: Boolean get() = scale > 1.01f

    fun reset() {
        scale = 1f
        offset = Offset.Zero
    }

    /** Render sharper when zoomed in. */
    val quality: Int
        get() = when {
            scale > 2.6f -> 3
            scale > 1.3f -> 2
            else -> 1
        }
}

/** The part of page [index] to show: trimmed of its margins when [trim] is on. Null while it is being measured. */
@Composable
fun rememberCrop(doc: PdfDocument, index: Int, trim: Boolean): State<Crop?> =
    produceState(if (!trim) Crop.NONE else doc.cachedCrop(index), doc, index, trim) {
        if (value == null) {
            value = try {
                doc.contentBounds(index)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Crop.NONE
            }
        }
    }

/**
 * The rendered bitmap of [index], [widthPx] wide. Keeps the previous bitmap on screen
 * while a sharper one renders. [failed] turns true if the page cannot be rendered.
 */
@Stable
class PageBitmap {
    var bitmap by mutableStateOf<Bitmap?>(null)
    var failed by mutableStateOf(false)
}

@Composable
fun rememberPageBitmap(doc: PdfDocument, index: Int, crop: Crop?, widthPx: Int): PageBitmap {
    val state = remember(doc, index, crop) { PageBitmap() }
    LaunchedEffect(doc, index, crop, widthPx) {
        if (crop == null || widthPx <= 0 || index !in 0 until doc.pageCount) return@LaunchedEffect
        try {
            doc.render(index, widthPx, crop)?.let { state.bitmap = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (state.bitmap == null) state.failed = true
        }
    }
    return state
}

/** Pinch to zoom; once zoomed, one finger pans. Leaves single-finger drags alone at 1x. */
suspend fun PointerInputScope.detectZoom(zoom: ZoomState) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        do {
            val event = awaitPointerEvent()
            val fingers = event.changes.count { it.pressed }
            if (fingers >= 2 || zoom.zoomed) {
                val s = (zoom.scale * event.calculateZoom()).coerceIn(1f, 5f)
                val c = zoom.contentSize
                val maxX = ((c.width * s - size.width) / 2f).coerceAtLeast(0f)
                val maxY = ((c.height * s - size.height) / 2f).coerceAtLeast(0f)
                val p = zoom.offset + event.calculatePan()
                zoom.scale = s
                zoom.offset = Offset(p.x.coerceIn(-maxX, maxX), p.y.coerceIn(-maxY, maxY))
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        } while (event.changes.any { it.pressed })
        if (zoom.scale < 1.05f) zoom.reset()
    }
}

/**
 * One PDF page for the slide and scroll modes. [fitScreen] centres the whole page on
 * screen; otherwise the page fills the width. [onTap] gets the tap position as a fraction of the width.
 */
@Composable
fun PdfPage(
    doc: PdfDocument,
    index: Int,
    paper: Paper,
    trim: Boolean,
    fitScreen: Boolean,
    onTap: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val zoom = remember(index) { ZoomState() }
    val tap by rememberUpdatedState(onTap)
    val crop by rememberCrop(doc, index, trim)
    val aspect = doc.aspect(index, crop ?: Crop.NONE)

    val gestures = Modifier
        .pointerInput(index) { detectTapGestures(onTap = { pos -> tap(pos.x / size.width) }) }
        .pointerInput(zoom) { detectZoom(zoom) }

    if (fitScreen) {
        Box(modifier.fillMaxSize().then(gestures), contentAlignment = Alignment.Center) {
            PageImage(doc, index, crop, paper, zoom, Modifier.aspectRatio(aspect).shadow(3.dp))
        }
    } else {
        Box(modifier.fillMaxWidth().aspectRatio(aspect).then(gestures)) {
            PageImage(doc, index, crop, paper, zoom, Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun PageImage(doc: PdfDocument, index: Int, crop: Crop?, paper: Paper, zoom: ZoomState, modifier: Modifier) {
    val page = rememberPageBitmap(doc, index, crop, zoom.contentSize.width * zoom.quality)

    Box(
        modifier
            .onSizeChanged { zoom.contentSize = it }
            .graphicsLayer {
                scaleX = zoom.scale
                scaleY = zoom.scale
                translationX = zoom.offset.x
                translationY = zoom.offset.y
            }
            .background(paper.background),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = page.bitmap
        when {
            bmp != null -> {
                val image = remember(bmp) { bmp.asImageBitmap() }
                Image(image, contentDescription = "Page ${index + 1}", colorFilter = paper.filter, contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
            }
            page.failed -> Text("Page ${index + 1} could not be shown", color = paper.muted)
            else -> CircularProgressIndicator(Modifier.size(28.dp), color = paper.muted, strokeWidth = 2.dp)
        }
    }
}

package com.kitaab.reader.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The part of a page to show, as fractions of the page (0..1). */
data class Crop(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    companion object {
        val NONE = Crop(0f, 0f, 1f, 1f)
    }
}

/**
 * An open PDF. PdfRenderer can only have one page open at a time, so every call
 * goes through [lock]. Rendered pages are kept in a memory-bounded cache.
 */
class PdfDocument private constructor(
    private val fd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    /** Page sizes in PDF points, used to lay pages out before they are rendered. */
    val pageSizes: List<PageSize>,
) {
    data class PageSize(val width: Int, val height: Int)

    val pageCount: Int get() = pageSizes.size

    private val lock = Mutex()
    @Volatile private var closed = false
    private val crops = ConcurrentHashMap<Int, Crop>()

    private val cache = object : LruCache<String, Bitmap>(cacheBytes()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    /** Width divided by height of [index], after [crop]. */
    fun aspect(index: Int, crop: Crop = Crop.NONE): Float {
        val s = pageSizes.getOrNull(index) ?: return 0.707f
        if (s.width <= 0 || s.height <= 0) return 0.707f
        return (s.width * crop.width) / (s.height * crop.height)
    }

    fun cachedCrop(index: Int): Crop? = crops[index]

    /**
     * Finds the printed area of a page, so its empty margins can be trimmed.
     * Returns [Crop.NONE] when trimming would not gain much.
     */
    suspend fun contentBounds(index: Int): Crop {
        crops[index]?.let { return it }
        if (index !in pageSizes.indices) return Crop.NONE
        val found = withContext(Dispatchers.IO) {
            lock.withLock {
                if (closed) return@withLock Crop.NONE
                val w = 200
                val h = (w / aspect(index)).toInt().coerceIn(1, 1200)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                renderer.openPage(index).use { it.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                val px = IntArray(w * h)
                bmp.getPixels(px, 0, w, 0, 0, w, h)
                bmp.recycle()
                measure(px, w, h)
            }
        }
        crops[index] = found
        return found
    }

    private fun measure(px: IntArray, w: Int, h: Int): Crop {
        var minX = w; var minY = h; var maxX = -1; var maxY = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val c = px[row + x]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                if (r < 235 || g < 235 || b < 235) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) return Crop.NONE // blank page
        val padX = 0.025f; val padY = 0.02f
        val c = Crop(
            left = (minX.toFloat() / w - padX).coerceAtLeast(0f),
            top = (minY.toFloat() / h - padY).coerceAtLeast(0f),
            right = ((maxX + 1f) / w + padX).coerceAtMost(1f),
            bottom = ((maxY + 1f) / h + padY).coerceAtMost(1f),
        )
        // Not worth trimming, or the content is so small that trimming would look odd.
        if (c.width * c.height > 0.9f || c.width < 0.3f || c.height < 0.2f) return Crop.NONE
        return c
    }

    /** Renders [index] (only the [crop] part of it) so it is [widthPx] wide. Null if the document was closed. */
    suspend fun render(index: Int, widthPx: Int, crop: Crop = Crop.NONE): Bitmap? {
        if (index !in pageSizes.indices || widthPx <= 0) return null
        val w = widthPx.coerceIn(48, MAX_WIDTH)
        val key = "$index@$w@$crop"
        cache.get(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            lock.withLock {
                if (closed) return@withLock null
                cache.get(key)?.let { return@withLock it }
                val size = pageSizes[index]
                val h = (w / aspect(index, crop)).toInt().coerceIn(1, MAX_WIDTH * 4)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                val scale = w / (size.width * crop.width)
                val m = Matrix().apply {
                    postScale(scale, scale)
                    postTranslate(-crop.left * size.width * scale, -crop.top * size.height * scale)
                }
                renderer.openPage(index).use { it.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                cache.put(key, bmp)
                bmp
            }
        }
    }

    suspend fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            runCatching { renderer.close() }
            runCatching { fd.close() }
            cache.evictAll()
        }
    }

    companion object {
        private const val MAX_WIDTH = 2600

        private fun cacheBytes(): Int {
            val max = Runtime.getRuntime().maxMemory()
            return (max / 5).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        suspend fun open(file: File): PdfDocument = withContext(Dispatchers.IO) {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                val renderer = PdfRenderer(fd)
                val sizes = List(renderer.pageCount) { i ->
                    renderer.openPage(i).use { PageSize(it.width, it.height) }
                }
                PdfDocument(fd, renderer, sizes)
            } catch (e: Exception) {
                fd.close()
                throw e
            }
        }
    }
}

package org.fangcun.map

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** A single provider image covers the viewport, including room for short pans and location updates. */
internal data class MapWindow(
    val provider: Provider,
    val center: Point,
    val level: Int,
    val width: Int,
    val height: Int,
    val scale: Int = 1
) {
    private val projected = Coords.project(center, provider)
    private val x = projected.worldX()
    private val y = projected.worldY()
    private val pixels = basePixels(provider) * 2.0.pow(level)

    fun covers(view: MapFrame): Boolean {
        if (level != levelFor(provider, view) || scale < scaleFor(provider, view, level)) return false
        val dx = maxOf(abs(view.left - x), abs(view.right - x)) * pixels
        val dy = maxOf(abs(view.top - y), abs(view.bottom - y)) * pixels
        return dx <= width / 2.0 + 1 && dy <= height / 2.0 + 1
    }

    fun bounds(view: MapFrame): RectF {
        val halfWidth = width / (2 * pixels)
        val halfHeight = height / (2 * pixels)
        return RectF(view.tileX(x - halfWidth), view.tileY(y - halfHeight),
            view.tileX(x + halfWidth), view.tileY(y + halfHeight))
    }

    fun acceptsImage(w: Int, h: Int): Boolean =
        (w == width * scale && h == height * scale) || (w == width && h == height)

    companion object {
        // BD-09 Mercator uses one projected metre per pixel at level 18.
        private fun basePixels(provider: Provider) = if (provider == Provider.BAIDU)
            2 * Math.PI * 6378206.4 / (1 shl 18) else 256.0

        private fun maxSize(provider: Provider) = if (provider == Provider.TENCENT) 1200 else 1024

        private fun hdSize(provider: Provider) = when (provider) {
            Provider.AMAP -> 1024
            Provider.BAIDU -> 512
            Provider.TENCENT -> 900
        }

        private fun levels(provider: Provider) = when (provider) {
            Provider.AMAP -> 1..17
            Provider.BAIDU -> 3..19
            Provider.TENCENT -> 4..18
        }

        fun minimumZoom(provider: Provider, width: Int, height: Int, density: Float): Double {
            val pixels = basePixels(provider) * 2.0.pow(levels(provider).first)
            val diagonal = hypot(width.toDouble(), height.toDouble()) / density
            return maxOf(3.0, log2(1.1 * diagonal * pixels / (256 * maxSize(provider))))
        }

        private fun levelFor(provider: Provider, view: MapFrame): Int {
            val base = basePixels(provider)
            val preferred = log2(view.size / view.density / base).roundToInt()
            // Heading changes should never flip the zoom level back and forth.
            val diagonal = hypot(view.width.toDouble(), view.height.toDouble()) / view.size
            val fit = floor(log2(maxSize(provider) / (diagonal * base * 1.01))).toInt()
            return minOf(preferred, fit).coerceIn(levels(provider))
        }

        private fun scaleFor(provider: Provider, view: MapFrame, level: Int): Int {
            // Above these levels the service either caps the zoom or rejects HD.
            val highest = when (provider) {
                Provider.AMAP -> 16
                Provider.BAIDU, Provider.TENCENT -> 17
            }
            val pixels = basePixels(provider) * 2.0.pow(level)
            val span = maxOf(view.right - view.left, view.bottom - view.top) * pixels
            return if (level <= highest && view.size >= pixels * 1.5 && span <= hdSize(provider)) 2 else 1
        }

        fun forView(provider: Provider, view: MapFrame): MapWindow {
            val level = levelFor(provider, view)
            val pixels = basePixels(provider) * 2.0.pow(level)
            val scale = scaleFor(provider, view, level)
            val limit = if (scale == 2) hdSize(provider) else maxSize(provider)
            // Leave room for compass changes while following the device heading.
            val diagonal = if (view.bearing == 0f) 0.0 else hypot(view.width.toDouble(), view.height.toDouble()) / view.size
            fun dimension(span: Double): Int {
                val padded = maxOf(span * 1.3, diagonal)
                return (2 * ceil(padded * pixels / 2).toInt()).coerceIn(64, limit)
            }
            val center = view.point(view.width / 2f, view.height / 2f)
            return MapWindow(provider, center, level, dimension(view.right - view.left), dimension(view.bottom - view.top), scale)
        }
    }
}

/** Owned by one selection and one credential revision. Only keep the last image in memory. */
internal class ProviderMap(
    val provider: Provider,
    private val store: Storage,
    private val refresh: () -> Unit,
    private val status: (String?) -> Unit
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var image: Bitmap? = null
    private var displayed: MapWindow? = null
    private var requested: MapWindow? = null
    private var loading: MapWindow? = null
    private var failed = false
    private var closed = false
    val awaitingFirstImage get() = image == null && !failed
    private var nextRequest = 0L
    private val load = Runnable {
        val window = requested ?: return@Runnable
        loading = window
        nextRequest = SystemClock.uptimeMillis() + 1000
        worker.execute {
            val result = runCatching { decode(store.web(provider).mapImage(window), window) }
            main.post { if (!closed) finish(window, result) }
        }
    }

    private fun decode(data: ByteArray, window: MapWindow): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        if (!window.acceptsImage(options.outWidth, options.outHeight)) {
            throw IOException("地图尺寸异常，请检查静态地图权限")
        }
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: throw IOException("地图图片加载失败")
    }

    private fun finish(window: MapWindow, result: Result<Bitmap>) {
        loading = null
        if (requested !== window) {
            requested = null
            refresh()
            return
        }
        requested = null
        val bitmap = result.getOrNull()
        if (bitmap != null) {
            displayed = window
            image = bitmap
            status(null)
        } else {
            failed = true
            val error = result.exceptionOrNull()
            val reason = if (error is IOException || error is IllegalStateException) error.message else null
            status(reason ?: "地图加载失败")
        }
        refresh()
    }

    fun draw(canvas: Canvas, paint: Paint, view: MapFrame, settled: Boolean) {
        val current = displayed
        val bitmap = image
        if (current != null && bitmap != null) {
            canvas.drawBitmap(bitmap, null, current.bounds(view), paint)
        }
        if (!settled || failed || closed) return
        if (current?.covers(view) == true) {
            if (requested != null) {
                main.removeCallbacks(load)
                requested = null
            }
            return
        }
        if (requested?.covers(view) == true) return
        if (loading != null) {
            // If the user pans away and back, the response can still cover the current view.
            requested = loading?.takeIf { it.covers(view) }
            return
        }
        val window = MapWindow.forView(provider, view)
        if (window == requested || window == current) return
        requested = window
        main.removeCallbacks(load)
        main.postAtTime(load, maxOf(nextRequest, SystemClock.uptimeMillis() + 200))
    }

    fun retry() {
        failed = false
        status(null)
        refresh()
    }

    fun pause() {
        main.removeCallbacks(load)
        if (loading == null) requested = null
    }

    fun close() {
        closed = true
        pause()
        worker.shutdownNow()
        image = null
    }
}

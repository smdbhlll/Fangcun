package org.fangcun.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.annotation.Keep

@Keep
private object NativeMap {
    init { System.loadLibrary("fangcun") }
    external fun open(surface: Surface, width: Int, height: Int)
    external fun draw(params: DoubleArray, network: DoubleArray?, route: DoubleArray?,
                      rects: DoubleArray, images: Array<Bitmap>, circles: DoubleArray)
    external fun close()
}

/** TextureView composites the Vulkan surface below Android text, markers and controls. */
internal class VulkanLayer(context: Context, private val redraw: () -> Unit,
                           private val failed: () -> Unit) : TextureView(context), TextureView.SurfaceTextureListener {
    private var session: Session? = null
    var displayed: MapScene? = null
        private set
    val whileRendering get() = if (session?.pending != null) displayed else null

    init { surfaceTextureListener = this }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        session = Session(texture)
        redraw()
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        displayed = null
        redraw()
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        val current = session ?: return
        val next = current.pending ?: return
        removeCallbacks(current.timeout)
        current.pending = null
        if (next.view.width == width && next.view.height == height) displayed = next
        redraw()
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        val current = session ?: return true
        removeCallbacks(current.timeout)
        session = null
        displayed = null
        current.close()
        // The worker releases the texture after Vulkan has finished using its native window.
        return false
    }

    fun submit(scene: MapScene): MapScene? {
        val current = session ?: return null
        if (scene.view.width != width || scene.view.height != height) return null
        val previous = displayed
        // Coalesce input while the GPU is busy. The update callback requests the latest camera.
        if (current.pending == null && previous?.sameImage(scene) != true) current.draw(scene)
        return previous
    }

    private inner class Session(private val texture: SurfaceTexture) {
        private val thread = HandlerThread("Fangcun-Vulkan").apply { start() }
        private val worker = Handler(thread.looper)
        private val surface = Surface(texture)
        var pending: MapScene? = null
        val timeout = Runnable {
            // A lost surface callback must not leave hit testing on a frozen camera.
            if (session === this && pending != null) {
                Log.w(TAG, "Vulkan surface stopped updating, switching to Canvas")
                failed()
            }
        }
        // Only accessed on the Vulkan thread.
        private var last: MapScene? = null
        private var opened = false

        fun draw(scene: MapScene) {
            pending = scene
            postDelayed(timeout, 3000)
            worker.post {
                try {
                    val view = scene.view
                    val old = last
                    if (old == null || old.view.width != view.width || old.view.height != view.height) {
                        releaseDevice()
                        NativeMap.open(surface, view.width, view.height)
                        opened = true
                        Log.i(TAG, "Rust Vulkan surface ${view.width}x${view.height}")
                    }
                    val previous = last
                    val lines = if (previous?.network === scene.network) null else scene.pack(scene.network.lines)
                    val route = if (previous?.route === scene.route && previous.dark == scene.dark) null else scene.pack(scene.route)
                    val images = Array(scene.tiles.images.size) { scene.tiles.images[it].bitmap }
                    NativeMap.draw(scene.params, lines, route, scene.tileRects(), images, scene.circles())
                    if (previous == null) Log.i(TAG, "First Vulkan frame presented")
                    last = scene
                } catch (error: Throwable) {
                    Log.w(TAG, "Switching to Canvas", error)
                    this@VulkanLayer.post { if (session === this@Session) failed() }
                }
            }
        }

        private fun releaseDevice() {
            if (opened) NativeMap.close()
            opened = false
            last = null
        }

        fun close() {
            worker.post {
                releaseDevice()
                surface.release()
                texture.release()
                thread.quitSafely()
            }
        }
    }

    private companion object { const val TAG = "FangcunMap" }
}

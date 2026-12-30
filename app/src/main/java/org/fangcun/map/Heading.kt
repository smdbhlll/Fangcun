package org.fangcun.map

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.atan2

/** True-north heading of the top of the current screen, in clockwise degrees. */
class Heading(context: Context, private val onAngle: (Float) -> Unit) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val windows = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val matrix = FloatArray(9)
    private val screen = FloatArray(9)
    private val gravity = FloatArray(3)
    private val field = FloatArray(3)
    private var hasGravity = false
    private var hasField = false
    private var active = false
    private var reference: Point? = null
    private var declination = 0f
    private var filtered = 0f
    private var sent = 0f
    private var lastSample = 0L
    private var lastRotation = -1

    fun position(p: Point) {
        if (reference?.distanceTo(p)?.let { it < 5000 } == true) return
        reference = p
        declination = GeomagneticField(p.lat.toFloat(), p.lon.toFloat(), 0f, System.currentTimeMillis()).declination
    }

    fun start(): Boolean {
        if (active) return true
        val manager = sensors ?: return false
        fun listen(type: Int): Boolean {
            val sensor = manager.getDefaultSensor(type) ?: return false
            return manager.registerListener(this, sensor, 40_000, main)
        }
        active = listen(Sensor.TYPE_ROTATION_VECTOR) || listen(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) ||
            (listen(Sensor.TYPE_MAGNETIC_FIELD) && (listen(Sensor.TYPE_GRAVITY) || listen(Sensor.TYPE_ACCELEROMETER)))
        if (!active) manager.unregisterListener(this)
        return active
    }

    fun stop() {
        if (active) sensors?.unregisterListener(this)
        active = false
        hasGravity = false
        hasField = false
        lastSample = 0L
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!active) return
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR ->
                SensorManager.getRotationMatrixFromVector(matrix, event.values)
            else -> {
                if (event.sensor.type == Sensor.TYPE_MAGNETIC_FIELD) {
                    event.values.copyInto(field, endIndex = 3)
                    hasField = true
                } else {
                    event.values.copyInto(gravity, endIndex = 3)
                    hasGravity = true
                }
                if (!hasGravity || !hasField || !SensorManager.getRotationMatrix(matrix, null, gravity, field)) return
            }
        }
        @Suppress("DEPRECATION") // WindowManager also supports activity windows on API 26–29.
        val rotation = windows.defaultDisplay.rotation
        val adjusted = when (rotation) {
            Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(matrix, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, screen)
            Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(matrix, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, screen)
            Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(matrix, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, screen)
            else -> false
        }
        val axes = if (adjusted) screen else matrix
        // When the top edge points skyward, its projection vanishes. Use the back camera axis.
        val radians = if (axes[7] > 0.87f) atan2(-axes[2], -axes[5]) else atan2(axes[1], axes[4])
        val angle = (Math.toDegrees(radians.toDouble()).toFloat() + declination + 360f) % 360f
        if (!angle.isFinite()) return
        val elapsed = event.timestamp - lastSample
        val reset = lastSample == 0L || lastRotation != rotation || elapsed > 1_000_000_000L
        if (!reset && elapsed < 30_000_000L) return
        lastSample = event.timestamp
        lastRotation = rotation
        // Interpolate across north using the shortest arc, not from 359° through 180° to 1°.
        val alpha = elapsed / (elapsed + 70_000_000f)
        filtered = if (reset) angle else (filtered + delta(angle, filtered) * alpha + 360f) % 360f
        if (reset || abs(delta(filtered, sent)) >= 0.85f) {
            sent = filtered
            onAngle(sent)
        }
    }

    private fun delta(a: Float, b: Float) = (a - b + 540f) % 360f - 180f

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
}

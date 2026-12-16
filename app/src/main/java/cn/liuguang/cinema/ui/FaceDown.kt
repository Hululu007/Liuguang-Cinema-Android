package cn.liuguang.cinema.ui

import android.content.Context
import android.hardware.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.sqrt

/** Arm after the screen has been seen. Do not treat a fall, quick turn or restart
 * on a table as a request to pause. A second flip never starts the film. */
internal class FaceDownGate {
    private var armed = false
    private var started = -1L
    private var last = -1L
    fun update(x: Float, y: Float, z: Float, elapsedMs: Long): Boolean {
        if (elapsedMs <= last) return false
        if (elapsedMs - last > 420L) started = -1L
        last = elapsedMs
        val g = sqrt(x*x + y*y + z*z)
        if (g !in 8.25f..11.35f) { started = -1L; return false }
        val normal = z / g
        if (normal > -.35f) armed = true
        if (!armed || normal > -.93f) { started = -1L; return false }
        if (started < 0L) started = elapsedMs
        if (elapsedMs - started < 850L) return false
        armed = false
        started = -1L
        return true
    }
}

@Composable internal fun PauseOnFaceDown(active: Boolean, pause: () -> Unit) {
    if (!active) return
    val context = LocalContext.current
    val handler by rememberUpdatedState(pause)
    val sensors = remember(context) { context.getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    LifecycleResumeEffect(sensors) {
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gate = FaceDownGate()
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                if (v.size >= 3 && gate.update(v[0],v[1],v[2],event.timestamp/1_000_000L)) handler()
            }
        }
        if (sensor != null) sensors.registerListener(listener,sensor,80_000)
        onPauseOrDispose { sensors.unregisterListener(listener) }
    }
}

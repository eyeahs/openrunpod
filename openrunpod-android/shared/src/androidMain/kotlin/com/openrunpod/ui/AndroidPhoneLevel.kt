package com.openrunpod.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.openrunpod.algo.LevelFace
import com.openrunpod.algo.LevelZero

@Composable
internal actual fun rememberPhoneLevelSettings(): PhoneLevelSettings {
    val context = LocalContext.current
    return remember(context) {
        val prefs = context.getSharedPreferences("phone_level", Context.MODE_PRIVATE)
        object : PhoneLevelSettings {
            override fun load(): Map<LevelFace, LevelZero> = LevelFace.entries.mapNotNull { face ->
                if (!prefs.contains("${face.name}_x")) return@mapNotNull null
                val x = prefs.getFloat("${face.name}_x", 0f).toDouble()
                val y = prefs.getFloat("${face.name}_y", 0f).toDouble()
                if (x.isFinite() && y.isFinite()) face to LevelZero(x, y) else null
            }.toMap()

            override fun save(face: LevelFace, zero: LevelZero) {
                prefs.edit().putFloat("${face.name}_x", zero.x.toFloat()).putFloat("${face.name}_y", zero.y.toFloat()).apply()
            }

            override fun clear(face: LevelFace) {
                prefs.edit().remove("${face.name}_x").remove("${face.name}_y").apply()
            }
        }
    }
}

@Composable
internal actual fun phoneDisplayRotation(): Int {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) { context.display?.rotation ?: 0 }
}

@Composable
internal actual fun BindPhoneMotion(
    active: Boolean,
    onStart: (Boolean) -> Unit,
    onSample: (x: Double, y: Double, z: Double, timeMs: Long) -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val started by rememberUpdatedState(onStart)
    val sample by rememberUpdatedState(onSample)
    val stopped by rememberUpdatedState(onStop)

    DisposableEffect(context, owner, active) {
        if (!active) return@DisposableEffect onDispose {}
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        var registered = false
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

            override fun onSensorChanged(event: SensorEvent) {
                sample(event.values[0].toDouble(), event.values[1].toDouble(), event.values[2].toDouble(), event.timestamp / 1_000_000)
            }
        }
        fun start() {
            if (registered) return
            registered = sensor != null && manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
            started(registered)
        }
        fun stop() {
            manager.unregisterListener(listener)
            registered = false
            stopped()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> start()
                Lifecycle.Event.ON_PAUSE -> stop()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) start()
        onDispose {
            owner.lifecycle.removeObserver(observer)
            stop()
        }
    }
}

package com.openrunpod.pipeline

import android.os.SystemClock
import android.util.Log
import com.openrunpod.ml.MotionLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** All state changes run on the pipeline dispatcher. Native inference runs off that dispatcher. */
internal class GaitMonitor(
    private val scope: CoroutineScope,
    private val publish: () -> Unit,
) {
    private val window = GaitWindow()
    private var model: GaitModel? = null
    private var decision: GaitDecision? = null
    private var inference: Job? = null
    private var generation = 0L
    private var lastSampleAt = 0L
    private var stationary = false

    fun start(load: () -> GaitModel) {
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { load() }
                model = loaded
                decision = GaitDecision(loaded.supported)
                publish()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("OpenRunPodGait", "Experimental model unavailable", error)
                return@launch
            }
            while (model != null) {
                delay(500)
                if (lastSampleAt > 0 && SystemClock.elapsedRealtime() - lastSampleAt > 500) {
                    reset()
                    publish()
                }
            }
        }
    }

    fun reset() {
        generation++
        inference?.cancel()
        inference = null
        lastSampleAt = 0L
        stationary = false
        window.reset()
        decision?.reset()
    }

    val supportedTitles: String? get() = decision?.supportedTitles

    fun title(motion: MotionLabel?): String? =
        if (lastSampleAt == 0L) null else decision?.title(motion)

    fun push(axes: ShortArray, offset: Int, dt: Double, receivedAt: Long, motion: MotionLabel?) {
        val activeModel = model ?: return
        if (lastSampleAt > 0 && receivedAt - lastSampleAt !in 0..500) reset()
        if (motion == MotionLabel.Stationary) {
            if (!stationary) reset()
            stationary = true
            lastSampleAt = receivedAt
            return
        }
        stationary = false
        lastSampleAt = receivedAt
        val input = window.push(axes, offset, dt) ?: return
        if (inference?.isActive == true) {
            // A missed prediction breaks the two-consecutive-window requirement.
            inference?.cancel()
            decision?.reset()
        }
        val request = ++generation
        inference = scope.launch {
            try {
                val scores = withContext(Dispatchers.Default) { activeModel.predict(input) }
                if (request == generation) {
                    decision?.accept(scores)
                    publish()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (request == generation) {
                    reset()
                    model = null
                    decision = null
                    activeModel.close()
                    Log.w("OpenRunPodGait", "Experimental prediction disabled", error)
                    publish()
                }
            }
        }
    }
}

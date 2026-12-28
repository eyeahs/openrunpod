package com.openrunpod.pipeline

import com.openrunpod.algo.ImuCadenceEstimator
import com.openrunpod.data.SessionStore
import com.openrunpod.ml.LANDING_BIN_SECONDS
import com.openrunpod.ml.LandingCandidate
import com.openrunpod.ml.LandingExample
import com.openrunpod.ml.LandingFrame
import com.openrunpod.ml.LandingFrames
import com.openrunpod.ml.LandingModel
import com.openrunpod.ml.landingCandidates
import com.openrunpod.ml.referenceLandingFrames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.math.abs

internal data class LandingReplay(
    val eventsSeconds: List<Double>,
    val referenceSeconds: List<Double>,
    val assessedEvents: Int,
    val matchErrorsMs: List<Double>,
    val intervalsSeconds: List<Double>,
    val cadenceRpm: Double?,
    val gyroCadenceRpm: Double?,
)

internal data class LandingSegment(
    val frames: List<LandingFrame>,
    val candidates: List<LandingCandidate>,
    val reference: List<Int>,
)

internal class LandingArchive(val segments: List<LandingSegment>, val gyroCadenceRpm: Double?) {
    fun trainingExamples(): List<LandingExample> = segments.flatMap { segment ->
        if (segment.reference.isEmpty()) return@flatMap emptyList()
        val positive = segment.reference.toSet()
        segment.candidates.mapNotNull { candidate ->
            when {
                candidate.frame in positive -> LandingExample(candidate.features, true)
                segment.reference.any { abs(it - candidate.frame) <= 3 } -> null
                else -> LandingExample(candidate.features, false)
            }
        }
    }

    fun evaluate(model: LandingModel): LandingReplay {
        val events = mutableListOf<Double>()
        val references = mutableListOf<Double>()
        val errors = mutableListOf<Double>()
        val intervals = mutableListOf<Double>()
        var assessed = 0
        for (segment in segments) {
            val predictions = model.detect(segment.candidates)
            events += predictions.map { segment.frames[it].seconds }
            intervals += predictions.zipWithNext { a, b -> (b - a) * LANDING_BIN_SECONDS }
            if (segment.reference.isEmpty()) continue
            assessed += predictions.size
            references += segment.reference.map { segment.frames[it].seconds }
            var j = 0
            for (prediction in predictions) {
                while (j < segment.reference.size && segment.reference[j] < prediction - MATCH_FRAMES) j++
                if (j < segment.reference.size && segment.reference[j] <= prediction + MATCH_FRAMES) {
                    errors += (prediction - segment.reference[j++]) * LANDING_BIN_SECONDS * 1_000.0
                }
            }
        }
        val period = intervals.sorted().let { if (it.isEmpty()) null else it[(it.size - 1) / 2] }
        return LandingReplay(events, references, assessed, errors, intervals, period?.let { 60.0 / it }, gyroCadenceRpm)
    }

    companion object {
        private const val MATCH_FRAMES = 8

        suspend fun read(dir: File): LandingArchive {
            val recording = ImuTrainingRecording(dir)
            val context = currentCoroutineContext()
            val cadence = ImuCadenceEstimator()
            val bins = LandingFrames()
            var elapsed = 0.0
            val segments = mutableListOf<LandingSegment>()
            var frames = mutableListOf<LandingFrame>()
            fun finish() {
                if (frames.isEmpty()) return
                val candidates = landingCandidates(frames)
                segments += LandingSegment(frames, candidates, referenceLandingFrames(frames, candidates))
                frames = mutableListOf()
            }
            recording.forEachSample { _, axes, dt, gap ->
                context.ensureActive()
                if (gap) {
                    finish()
                    bins.reset(elapsed)
                    cadence.interrupt()
                }
                val gyro = axes.gyroLsb(0)
                cadence.push(gyro, dt)
                bins.push(gyro, axes.accelLsb(0), dt, frames::add)
                elapsed += dt
            }
            finish()
            return LandingArchive(segments, cadence.estimateRpm())
        }

        suspend fun trainingRows(store: SessionStore, include: (String) -> Boolean = { true }): List<LandingExample> =
            load(store, include).values.flatMap(LandingArchive::trainingExamples)

        suspend fun load(store: SessionStore, include: (String) -> Boolean = { true }): Map<String, LandingArchive> = buildMap {
            for (dir in store.root.listFiles().orEmpty().sortedBy { it.name }) {
                if (ImuTrainingRecording.speedCase(dir.name) == null || !include(dir.name)) continue
                try {
                    put(dir.name, read(dir))
                } catch (error: CancellationException) {
                    throw error
                } catch (_: IllegalArgumentException) {
                    continue
                } catch (_: java.io.IOException) {
                    continue
                }
            }
        }
    }
}

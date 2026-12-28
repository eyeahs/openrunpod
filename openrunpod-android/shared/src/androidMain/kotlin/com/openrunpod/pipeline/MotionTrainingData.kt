package com.openrunpod.pipeline

import com.openrunpod.data.SessionReplay
import com.openrunpod.data.SessionStore
import com.openrunpod.ml.MOTION_WINDOWS_PER_LABEL
import com.openrunpod.ml.MotionLabel
import com.openrunpod.ml.RawSpeedWindow
import com.openrunpod.ml.hasRunningSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.openrunpod.protocol.PodProtocol
import java.io.File

internal data class MotionTrainingData(
    val running: List<DoubleArray>,
    val other: Map<MotionLabel, List<DoubleArray>>,
) {
    companion object {
        suspend fun load(store: SessionStore): MotionTrainingData {
            val context = currentCoroutineContext()
            val running = store.root.listFiles().orEmpty().sortedBy { it.name }.flatMap { dir ->
                context.ensureActive()
                if (ImuTrainingRecording.speedCase(dir.name) == null ||
                    ImuTrainingRecording.purpose(dir) == TreadmillCapture.Validation || ImuTrainingRecording.isWalking(dir)
                ) return@flatMap emptyList()
                readValidArchive {
                    val window = RawSpeedWindow(includeMotionFeatures = true)
                    val axes = DoubleArray(6)
                    val rows = mutableListOf<DoubleArray>()
                    ImuTrainingRecording(dir, respectTrainingExclusions = true).forEachSample(onWindowEnd = window::reset) { _, raw, dt, gap ->
                        context.ensureActive()
                        if (gap) window.reset()
                        for (i in axes.indices) axes[i] = raw[i].toDouble()
                        window.push(axes, dt)?.takeIf(::hasRunningSignal)?.let(rows::add)
                    }
                    rows
                }.orEmpty()
            }
            val other = mutableMapOf<MotionLabel, List<DoubleArray>>()
            for (dir in File(store.root, "motion-training").listFiles().orEmpty().sortedByDescending { it.name }) {
                context.ensureActive()
                if (dir.name.startsWith('.') || SessionReplay.meta(dir, "source") != "imu_motion_training") continue
                val label = MotionLabel.entries.firstOrNull { it.name == SessionReplay.meta(dir, "motion") } ?: continue
                if (!label.recordable) continue
                val windows = other[label].orEmpty()
                if (windows.size == MOTION_WINDOWS_PER_LABEL) continue
                val recovered = readValidArchive { readMotion(dir, context::ensureActive) }.orEmpty()
                if (recovered.isNotEmpty()) other[label] = (recovered + windows).takeLast(MOTION_WINDOWS_PER_LABEL)
            }
            val count = minOf(running.size, MOTION_WINDOWS_PER_LABEL)
            return MotionTrainingData(List(count) { running[it * running.size / count] }, other)
        }

        private fun readMotion(dir: File, checkCancellation: () -> Unit): List<DoubleArray> {
            val windows = File(dir, "training_windows.csv").readLines().let { lines ->
                require(lines.firstOrNull() == "first_idx,last_idx,seconds")
                lines.drop(1).map { row ->
                    val columns = row.split(',')
                    require(columns.size == 3)
                    val first = columns[0].toLong()
                    val last = columns[1].toLong()
                    require(first >= 0 && last >= first && last - first <= 2500)
                    first..last
                }
            }
            require(windows.isNotEmpty() && windows.zipWithNext().all { (a, b) -> a.last < b.first })
            val window = RawSpeedWindow(includeMotionFeatures = true)
            val rows = mutableListOf<DoubleArray>()
            val axes = DoubleArray(6)
            File(dir, "raw.csv").bufferedReader().use { raw ->
                require(raw.readLine() == "idx,gx,gy,gz,ax,ay,az,dt_sec")
                var rangeIndex = 0
                var expectedIndex = windows.first().first
                while (rangeIndex < windows.size) {
                    checkCancellation()
                    val fields = requireNotNull(raw.readLine()).split(',')
                    require(fields.size == 8)
                    val index = fields[0].toLong()
                    if (index < expectedIndex && expectedIndex == windows[rangeIndex].first) continue
                    require(index == expectedIndex)
                    for (axis in axes.indices) axes[axis] = fields[axis + 1].toShort().toDouble()
                    val dt = fields.last().toDouble()
                    require(PodProtocol.supportsSourceInterval(dt))
                    val result = window.push(axes, dt)
                    if (index == windows[rangeIndex].last) {
                        rows += requireNotNull(result)
                        rangeIndex++
                        expectedIndex = windows.getOrNull(rangeIndex)?.first ?: 0
                        window.reset()
                    } else {
                        require(result == null)
                        expectedIndex++
                    }
                }
            }
            return rows
        }

        private inline fun <T> readValidArchive(read: () -> T): T? = try {
            read()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }
}

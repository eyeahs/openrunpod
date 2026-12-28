package com.openrunpod

import com.openrunpod.algo.AccelCalibration
import com.openrunpod.data.SessionReplay
import com.openrunpod.pipeline.PodMonitor
import com.openrunpod.protocol.ImuConverter
import com.openrunpod.protocol.PodProtocol
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempFile

/**
 * ./gradlew testDebugUnitTest --tests '*OfflinePodMonitorTest*' -Psession=/path/to/session -i
 *
 * Uses the full-session ODR estimate and the recorded software calibration. Packet arrival
 * times, the original hardware offset and graph-zero button presses are unavailable in raw.csv.
 * Sync flags are applied at a matching sample index when available. Output uses estimated
 * sample time, with gaps marked and elapsed time across gaps unspecified.
 */
class OfflinePodMonitorTest {
    @Test
    fun replayRecordedMotion() {
        val path = System.getProperty("openrunpod.session").orEmpty()
        assumeTrue("Supply a session path with -Psession=...", path.isNotBlank())
        val dir = File(path)
        val raw = File(dir, "raw.csv")
        require(raw.isFile) { "Missing raw.csv: ${dir.absolutePath}" }
        val calibration = SessionReplay.readMetaAccelCal(dir) ?: AccelCalibration.IDENTITY
        val odrHz = SessionReplay.run(dir, calibration, writeCsv = false).odrHz
        val dt = 1.0 / odrHz
        val converter = ImuConverter(calibration)
        val monitor = PodMonitor()
        val output = createTempFile("openrunpod-monitor-", ".csv")
        val discontinuities = File(dir, "sync.csv").takeIf { it.isFile }?.useLines { lines ->
            lines.drop(1).mapNotNull { line ->
                val columns = line.split(',')
                val flags = columns.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
                val discontinuity = PodProtocol.FLAG_FIFO_OVERRUN or PodProtocol.FLAG_PACKET_DROP
                if (flags and discontinuity != 0) columns.getOrNull(2)?.toLongOrNull() else null
            }.toSet()
        }.orEmpty().toMutableSet()

        var previousIndex: Long? = null
        var count = 0L
        var lastPublishedMs = -40L
        var discontinuityCount = 0
        output.toFile().bufferedWriter().use { writer ->
            writer.appendLine("idx,replay_ms,recovering,discontinuity,x_m,y_m,z_m")
            raw.useLines { lines ->
                lines.drop(1).forEach { line ->
                    val columns = line.split(',')
                    val index = columns.first().toLong()
                    val values = ShortArray(6) { columns[it + 1].toShort() }
                    val flagged = discontinuities.remove(index)
                    val gap = flagged || previousIndex?.let { index != it + 1 } == true
                    if (gap) {
                        monitor.interruptTrajectory()
                        discontinuityCount++
                    }
                    previousIndex = index
                    val timeMs = (count++ * dt * 1_000.0).toLong()
                    monitor.push(converter.sample(index, values, 0), values, 0, dt, timeMs)
                    if (gap || timeMs - lastPublishedMs >= 40) {
                        val state = monitor.snapshot(timeMs)
                        val point = state.trail?.planePoints?.lastOrNull()?.position?.takeUnless {
                            state.recoveringTrajectory
                        }
                        writer.appendLine("$index,$timeMs,${state.recoveringTrajectory},$gap,${point?.x ?: ""},${point?.y ?: ""},${point?.z ?: ""}")
                        lastPublishedMs = timeMs
                    }
                }
            }
        }
        require(count > 0) { "No IMU samples found in raw.csv." }
        println("Monitor replay ${count} samples, ${odrHz} Hz, input gaps ${discontinuityCount} → $output")
    }
}

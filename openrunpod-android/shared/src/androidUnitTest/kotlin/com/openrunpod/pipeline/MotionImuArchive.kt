package com.openrunpod.pipeline

import com.openrunpod.data.SessionStore
import com.openrunpod.ml.MotionLabel
import com.openrunpod.protocol.PodProtocol
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** Archives the full motion capture, preserving timestamps relative to the original sample indices. */
internal class MotionImuArchive(
    private val store: SessionStore,
    private val label: MotionLabel,
) : ImuTrainingArchiveSink {
    private val startedAt = System.currentTimeMillis()
    private val rawRows = StringBuilder("idx,gx,gy,gz,ax,ay,az,dt_sec\n")
    private val windows = StringBuilder("first_idx,last_idx,seconds\n")
    private var firstIndex: Long? = null
    private var lastIndex = 0L
    private var seconds = 0.0

    override fun push(index: Long, raw: ShortArray, offset: Int, dt: Double) {
        if (firstIndex == null) firstIndex = index
        lastIndex = index
        seconds += dt
        rawRows.append(index)
        for (axis in 0 until 6) rawRows.append(',').append(raw[offset + axis].toInt())
        rawRows.append(',').append(dt).append('\n')
    }

    override fun acceptWindow() {
        windows.append(checkNotNull(firstIndex)).append(',').append(lastIndex).append(',').append(seconds).append('\n')
        resetWindow()
    }

    override fun resetWindow() {
        firstIndex = null
        seconds = 0.0
    }

    override fun close(publish: Boolean): String? {
        if (!publish) return null
        val parent = File(store.root, "motion-training")
        Files.createDirectories(parent.toPath())
        val staging = Files.createTempDirectory(parent.toPath(), ".capture-${startedAt}_")
        try {
            val dir = staging.toFile()
            File(dir, "raw.csv").bufferedWriter().use { it.append(rawRows) }
            File(dir, "training_windows.csv").bufferedWriter().use { it.append(windows) }
            File(dir, "meta.txt").writeText(
                buildString {
                    appendLine("source=imu_motion_training")
                    appendLine("motion=${label.name}")
                    appendLine("recording_started_at_ms=$startedAt")
                    appendLine("protocol_version=${PodProtocol.VERSION}")
                    label.referenceGradePct?.let { appendLine("reference_grade_pct=$it") }
                },
            )
            val destination = staging.resolveSibling(dir.name.removePrefix(".capture-"))
            Files.move(staging, destination, ATOMIC_MOVE)
            return destination.fileName.toString()
        } finally {
            staging.toFile().deleteRecursively()
        }
    }
}

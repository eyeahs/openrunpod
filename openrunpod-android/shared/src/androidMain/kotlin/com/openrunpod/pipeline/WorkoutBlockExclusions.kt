package com.openrunpod.pipeline

import com.openrunpod.ui.localized

import com.openrunpod.data.isStairActivity
import com.openrunpod.data.SessionReplay
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** A target block is identified by its original elapsed start, not its speed or list position. */
internal object WorkoutBlockExclusions {
    const val FILE = "workout_training_excluded_blocks.txt"

    fun read(dir: File): Set<Long> = File(dir, FILE).takeIf { it.isFile }?.useLines { lines ->
        lines.filter { it.isNotBlank() }.map { it.toLong().also { start -> require(start >= 0) } }.toSet()
    }.orEmpty()

    @Synchronized
    fun set(dir: File, startMs: Long, excluded: Boolean): Set<Long> {
        val reference = WorkoutSpeedReference(dir)
        val duration = SessionReplay.meta(dir, "recording_duration_ms")?.toLongOrNull()
        require(duration != null && reference.blocks(duration).any { it.startMs == startMs }) {
            localized("종료된 워크아웃의 목표 블록을 찾을 수 없습니다.", "No target blocks found for this completed workout.")
        }
        val updated = read(dir).let { if (excluded) it + startMs else it - startMs }
        val temporary = Files.createTempFile(dir.toPath(), ".excluded-", ".tmp")
        try {
            temporary.toFile().writeText(updated.sorted().joinToString("\n", postfix = if (updated.isEmpty()) "" else "\n"))
            Files.move(temporary, File(dir, FILE).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        return updated
    }

    /** Changing selection requires a fresh model so older weights cannot retain excluded training. */
    fun fingerprint(root: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var any = false
        for (dir in root.listFiles().orEmpty().filter(File::isDirectory).sortedBy { it.name }) {
            val starts = read(dir)
            if (starts.isEmpty()) continue
            any = true
            digest.update(("${dir.name}\u0000${starts.sorted().joinToString(",")}\n").encodeToByteArray())
        }
        return if (any) digest.digest().joinToString("") { "%02x".format(it) } else ""
    }

    /**
     * Imported ML archives preserve the original sample indices. A packet touching an
     * excluded elapsed span is conservatively blocked, including packets at its edges.
     */
    fun importedAllowedRanges(archive: File): List<LongRange>? {
        val source = SessionReplay.meta(archive, "source_workout_id") ?: return null
        val root = requireNotNull(archive.parentFile).canonicalFile
        val parent = File(root, source).canonicalFile
        require(parent.parentFile == root && parent.isDirectory) {
            localized("원본 워크아웃이 없어 가져온 학습 구간을 검증할 수 없습니다.", "The original workout is missing. Cannot verify imported windows.")
        }
        require(!parent.isStairActivity()) { localized("계단 활동에서 가져온 학습 구간은 사용할 수 없습니다.", "Stair workout segments cannot be used for training.") }
        return allowedSampleRanges(parent)
    }

    fun allowedSampleRanges(dir: File): List<LongRange>? {
        val excluded = read(dir)
        if (excluded.isEmpty()) return null
        val duration = requireNotNull(SessionReplay.meta(dir, "recording_duration_ms")?.toLongOrNull())
        val spans = WorkoutSpeedReference(dir).blocks(duration).filter { it.excluded }
        require(spans.map { it.startMs }.toSet() == excluded) { localized("학습 제외 블록 정보를 확인할 수 없습니다.", "Could not verify excluded workout blocks.") }
        val ranges = mutableListOf<LongRange>()
        val timing = File(dir, "packet_timing.csv")
        require(timing.isFile) { localized("원본 패킷 시간 정보가 없습니다.", "Original packet timestamps are missing.") }
        var observed = false
        var lastObserved = -1L
        timing.useLines { lines ->
            for (line in lines.drop(1)) {
                observed = true
                val fields = line.split(',')
                require(fields.size >= 5)
                val first = fields[0].toLong()
                val count = fields[1].toInt()
                val end = fields[2].toDouble()
                val dt = fields[3].toDouble()
                require(count in 1..1024 && first > lastObserved && end.isFinite() && dt.isFinite() && dt > 0)
                val start = end - count * dt
                val last = first + count - 1
                lastObserved = last
                if (spans.any { start < it.endMs && end >= it.startMs }) continue
                val previous = ranges.lastOrNull()
                if (previous != null && first <= previous.last + 1 && first >= previous.first) {
                    ranges[ranges.lastIndex] = previous.first..maxOf(previous.last, last)
                } else ranges += first..last
            }
        }
        require(observed) { localized("원본 패킷 시간 정보가 비어 있습니다.", "Original packet timestamps are empty.") }
        return ranges
    }
}

package com.openrunpod.pipeline

internal data class ActivityTargetBlock(
    val startMs: Long,
    val endMs: Long,
    val speedKmh: Double?,
    val excluded: Boolean,
)

internal data class ActivityRecordResult(
    val durationMs: Long,
    val blocks: List<ActivityTargetBlock>,
    val measurements: List<SpeedReplayPoint>,
)

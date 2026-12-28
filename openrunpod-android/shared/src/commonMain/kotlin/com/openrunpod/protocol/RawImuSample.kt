package com.openrunpod.protocol

/** Sensor counts as transmitted by the pod, before app-side calibration. */
internal data class RawImuSample(
    val index: Long,
    val gx: Short,
    val gy: Short,
    val gz: Short,
    val ax: Short,
    val ay: Short,
    val az: Short,
)

internal fun StreamPacket.latestRawSamples(limit: Int): List<RawImuSample> {
    val count = minOf(limit, sampleCount)
    val first = sampleCount - count
    return List(count) { row ->
        val sample = first + row
        val offset = sample * 6
        RawImuSample(
            firstSampleIndex + sample,
            raw[offset], raw[offset + 1], raw[offset + 2],
            raw[offset + 3], raw[offset + 4], raw[offset + 5],
        )
    }
}

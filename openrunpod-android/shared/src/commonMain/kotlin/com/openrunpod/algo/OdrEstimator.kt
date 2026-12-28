package com.openrunpod.algo

import com.openrunpod.protocol.PodProtocol

/**
 * Estimate the actual IMU output data rate.
 * Fit a least-squares line to packet (syncSampleIndex, syncTimeUs) pairs to estimate time per sample.
 * The IMU oscillator can drift several percent from 833 Hz, scaling the speed estimate proportionally.
 */
class OdrEstimator(
    private val initialHz: Double = PodProtocol.NOMINAL_ODR_HZ,
) {
    private var lastRawT = -1L
    private var tOffset = 0L
    private var idx0 = -1L
    private var t0 = 0L
    private var n = 0L
    private var sx = 0.0
    private var sy = 0.0
    private var sxx = 0.0
    private var sxy = 0.0
    private var spanSec = 0.0

    var odrHz: Double = initialHz.takeIf(PodProtocol::supportsSourceOdr) ?: PodProtocol.NOMINAL_ODR_HZ
        private set
    val dt: Double get() = 1.0 / odrHz
    val spanSeconds: Double get() = spanSec
    var measuredHz: Double? = null
        private set
    val unsupportedRate: Double? get() = measuredHz?.takeUnless(PodProtocol::supportsSourceOdr)
    val isConverged: Boolean get() = spanSec >= MIN_SPAN_SEC && measuredHz?.let(PodProtocol::supportsSourceOdr) == true

    /** Reset after a clock or index restart, e.g. a reboot. Keep the last estimate. */
    fun reset() {
        lastRawT = -1
        tOffset = 0
        idx0 = -1
        n = 0
        sx = 0.0
        sy = 0.0
        sxx = 0.0
        sxy = 0.0
        spanSec = 0.0
        measuredHz = null
    }

    fun add(
        syncIndex: Long,
        syncTimeUsRaw: Long,
    ) {
        if (lastRawT >= 0 && syncTimeUsRaw < lastRawT) tOffset += 1L shl 32 // micros() wrap
        lastRawT = syncTimeUsRaw
        val t = syncTimeUsRaw + tOffset
        if (idx0 < 0) {
            idx0 = syncIndex
            t0 = t
        }
        // Subtract the first point to preserve precision when squaring large values.
        val x = (syncIndex - idx0).toDouble()
        val y = (t - t0) / 1e6
        n++
        sx += x
        sy += y
        sxx += x * x
        sxy += x * y
        spanSec = y
        if (spanSec >= 1.0) {
            val den = n * sxx - sx * sx
            if (den > 0) {
                val secPerSample = (n * sxy - sx * sy) / den
                val hz = 1.0 / secPerSample
                measuredHz = hz.takeIf { it.isFinite() && it > 0 }
                if (PodProtocol.supportsSourceOdr(hz)) odrHz = hz
            }
        }
    }

    companion object {
        const val MIN_SPAN_SEC = 20.0
    }
}

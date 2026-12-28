package com.openrunpod.pipeline

import com.openrunpod.protocol.PodProtocol
import com.openrunpod.protocol.StreamPacket
import java.io.InputStream

/** Opt-in experimental stream. Call from a single worker, reset between workouts. */
internal class E22Stream(input: InputStream) {
    data class Estimate(val index: Long, val timeMs: Long, val speed: Float,
                        val rawGrade: Float, val grade: Float, val events: Int)

    private val accumulator = ModelSampleAccumulator()
    private val net = E22Network(input)
    private val window = Array(12) { FloatArray(3328) }
    private val block = Array(12) { FloatArray(416) }
    private val encoded = Array(8) { FloatArray(32) }
    private var used = 0
    private var blocks = 0
    private var lastTime = -1L
    private var nextIndex = -1L
    private var nextSeq = -1
    private var previous = Float.NaN

    fun reset() {
        accumulator.reset()
        used = 0
        blocks = 0
        lastTime = -1
        nextIndex = -1
        nextSeq = -1
        previous = Float.NaN
    }

    fun accept(packet: StreamPacket, timeMs: Long, dt: Double, emit: (Estimate) -> Unit) {
        val raw = packet.rawBeforeHardwareOffset()
        require(raw.size % 6 == 0)
        if (packet.flags and (PodProtocol.FLAG_FIFO_OVERRUN or PodProtocol.FLAG_PACKET_DROP) != 0 ||
            (lastTime>=0 && (timeMs-lastTime !in 0L..250L || packet.firstSampleIndex!=nextIndex ||
                packet.seq!=nextSeq))) reset()
        lastTime = timeMs
        nextIndex = (packet.firstSampleIndex + packet.sampleCount) and 0xffffffffL
        nextSeq = (packet.seq+1) and 65535
        for (i in 0 until packet.sampleCount) {
            if (!accumulator.push(raw, 6*i, dt)) continue
            for (j in 0..5) {
                block[j][used] = accumulator.samples[j]/32768f
                block[j+6][used] = if (accumulator.mask and (1 shl j) != 0) 1f else 0f
            }
            if (++used<416) continue
            used = 0
            for (j in window.indices) {
                window[j].copyInto(window[j],0,416)
                block[j].copyInto(window[j],2912)
            }
            encoded.copyInto(encoded,0,1)
            encoded[7] = net.encode(block)
            blocks = minOf(8,blocks+1)
            if (blocks<8) continue
            val phase = E22Phase(window)
            val prediction = net.estimate(encoded,phase)
            previous = if (previous.isNaN()) prediction[1] else (previous+prediction[1])*.5f
            emit(Estimate((packet.firstSampleIndex+i) and 0xffffffffL,timeMs,prediction[0],
                prediction[1],previous,phase.count))
        }
    }
}

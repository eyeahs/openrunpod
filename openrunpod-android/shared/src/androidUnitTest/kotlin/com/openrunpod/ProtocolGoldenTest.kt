package com.openrunpod

import com.openrunpod.algo.Vec3
import com.openrunpod.protocol.AccelOffsetSteps
import com.openrunpod.protocol.ImuConverter
import com.openrunpod.protocol.PodProtocol
import com.openrunpod.protocol.RawImuSample
import com.openrunpod.protocol.StreamPacket
import com.openrunpod.protocol.latestRawSamples
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Verify that the firmware and app share the packet format.
 * The firmware packetizer.h generates xiao/test/golden_packet.txt and host_test.cpp checks it.
 * Verify that the app parser extracts the same values from that packet.
 * Keep these expectations in sync with testGoldenPacket in host_test.cpp.
 */
class ProtocolGoldenTest {
    private val golden = File("../../xiao/test/golden_packet.txt")

    @Test
    fun appParsesFirmwarePacket() {
        assertTrue("Missing firmware golden file: ${golden.absolutePath}", golden.exists())
        val hex = golden.readText().trim()
        val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        assertEquals(PodProtocol.HEADER_LEN + 2 * PodProtocol.SAMPLE_LEN, bytes.size)

        val p = StreamPacket.parse(bytes)!!
        assertEquals(PodProtocol.FLAG_FIFO_OVERRUN, p.flags)
        assertEquals(0xFFFE, p.seq)
        assertEquals(0x789ABCDEL, p.firstSampleIndex)
        assertEquals(0xFEDCBA98L, p.syncTimeUs)
        assertEquals(0x789ABCE4L, p.syncSampleIndex)
        assertEquals(2, p.sampleCount)
        // gx gy gz ax ay az
        assertArrayEquals(shortArrayOf(-1, 2, -32768, 32767, 1000, -1000, 100, -200, 300, -400, 500, -600), p.raw)
        assertEquals(
            listOf(RawImuSample(0x789ABCDFL, 100, -200, 300, -400, 500, -600)),
            p.latestRawSamples(1),
        )
    }

    @Test
    fun uuidsMatchFirmware() {
        // ORP_SERVICE_UUID_STR and ORP_STREAM_UUID_STR from protocol.h
        val header = File("../../xiao/openrunpod/protocol.h")
        assertTrue("Missing protocol.h: ${header.absolutePath}", header.exists())
        val text = header.readText()

        fun define(name: String) = Regex("#define $name\\s+\"([0-9a-fA-F-]+)\"").find(text)!!.groupValues[1].lowercase()
        assertEquals(PodProtocol.SERVICE_UUID.toString(), define("ORP_SERVICE_UUID_STR"))
        assertEquals(PodProtocol.STREAM_UUID.toString(), define("ORP_STREAM_UUID_STR"))
        assertEquals(PodProtocol.CALIBRATION_UUID.toString(), define("ORP_CALIBRATION_UUID_STR"))
        assertEquals(PodProtocol.STORED_ACCEL_OFFSET_UUID.toString(), define("ORP_STORED_ACCEL_OFFSET_UUID_STR"))

        // Sample count and header size
        fun const(name: String) = Regex("$name = (\\d+);").find(text)!!.groupValues[1].toInt()
        assertEquals(PodProtocol.VERSION, const("PROTOCOL_VERSION"))
        assertEquals(PodProtocol.HEADER_LEN, const("HEADER_LEN"))
        assertEquals(PodProtocol.SAMPLE_LEN, const("SAMPLE_LEN"))
    }

    @Test
    fun hardwareOffsetTrailerPreservesTheActualSensorSamplesAndFactoryReference() {
        val encoded = ByteBuffer.allocate(PodProtocol.HEADER_LEN + PodProtocol.SAMPLE_LEN + 3).order(ByteOrder.LITTLE_ENDIAN)
        encoded.put(PodProtocol.VERSION.toByte()).put((PodProtocol.FLAG_ACCEL_OFFSET or PodProtocol.FLAG_ACCEL_ZERO_APPLIED).toByte())
        encoded.position(PodProtocol.HEADER_LEN)
        val actual = shortArrayOf(8, -24, 16, 0, 0, 2048)
        actual.forEach { encoded.putShort(it) }
        encoded.put(byteArrayOf(5, -90, -18))

        val packet = requireNotNull(StreamPacket.parse(encoded.array()))
        assertEquals(1, packet.sampleCount)
        assertArrayEquals(actual, packet.raw)
        assertArrayEquals(shortArrayOf(8, -24, 16, -10, 180, 2084), packet.rawBeforeHardwareOffset())
        assertEquals(listOf(RawImuSample(0L, 8, -24, 16, 0, 0, 2048)), packet.latestRawSamples(8))
        assertEquals(null, packet.persistentAccelOffset)
        assertEquals(null, StreamPacket.parse(encoded.array().copyOf(encoded.capacity() - 1)))

        encoded.put(1, (PodProtocol.FLAG_ACCEL_OFFSET or PodProtocol.FLAG_ACCEL_OFFSET_PERSISTENT).toByte())
        val fromPod = requireNotNull(StreamPacket.parse(encoded.array()))
        val steps = checkNotNull(fromPod.persistentAccelOffset)
        assertEquals(AccelOffsetSteps(5, -90, -18), steps)
        assertEquals(steps, AccelOffsetSteps.fromBias(steps.asBiasCalibration().bias))
        assertEquals(null, AccelOffsetSteps.fromBias(Vec3(0.0, 2.0, 0.0)))
        val live = ImuConverter().sample(0L, fromPod.raw, 0).acc
        val replay = ImuConverter(steps.asBiasCalibration()).sample(0L, fromPod.rawBeforeHardwareOffset(), 0).acc
        assertEquals(0.0, (live - replay).norm(), 1e-9)
    }
}

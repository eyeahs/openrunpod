package com.openrunpod

import com.openrunpod.protocol.PodUsbFrames
import com.openrunpod.protocol.StreamPacket
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PodUsbFramesTest {
    private val firmwareGolden = File("../../xiao/test/golden_usb_stream.txt").readText().trim().hexBytes()

    @Test
    fun commandEncodingMatchesFirmware() {
        assertArrayEquals("4f525055010000acfb".hexBytes(), PodUsbFrames.encode(PodUsbFrames.START))
        assertArrayEquals(
            "4f52505504030081007f7165".hexBytes(),
            PodUsbFrames.encode(PodUsbFrames.STORE_OFFSET, byteArrayOf(-127, 0, 127)),
        )
    }

    @Test
    fun fragmentedFramesDeliverTheFirmwarePayloadUnchanged() {
        val frames = mutableListOf<ByteArray>()
        val reader = PodUsbFrames.Reader()
        val stream = "imu=ok stream=0\nOR".encodeToByteArray() + firmwareGolden + firmwareGolden
        stream.asIterable().chunked(17).forEach { chunk ->
            val bytes = chunk.toByteArray()
            reader.push(bytes, bytes.size) { type, payload ->
                assertEquals(PodUsbFrames.STREAM, type)
                frames += payload
            }
        }
        val expected = File("../../xiao/test/golden_packet.txt").readText().trim().hexBytes()
        assertEquals(2, frames.size)
        assertArrayEquals(expected, frames[0])
        assertArrayEquals(expected, frames[1])
        assertEquals(0x789ABCDEL, StreamPacket.parse(frames[0])!!.firstSampleIndex)
    }

    @Test
    fun badCrcAndTruncatedFrameRecoverAtTheNextValidBoundary() {
        val broken = firmwareGolden.copyOf().apply { this[lastIndex] = 0 }
        val busy = "4f525055820000a699".hexBytes()
        val input = broken + firmwareGolden.copyOf(firmwareGolden.size - 2) + busy + firmwareGolden
        val types = mutableListOf<Int>()
        PodUsbFrames.Reader().push(input, input.size) { type, _ -> types += type }
        assertEquals(listOf(PodUsbFrames.BUSY, PodUsbFrames.STREAM), types)
    }

    private fun String.hexBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

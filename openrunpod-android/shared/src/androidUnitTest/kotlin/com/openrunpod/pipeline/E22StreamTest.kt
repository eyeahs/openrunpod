package com.openrunpod.pipeline

import com.openrunpod.protocol.StreamPacket
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class E22StreamTest {
    @Test fun flatWindowHasNoPhase() {
        assertEquals(0, E22Phase(Array(12) { FloatArray(3328) }).count)
    }

    @Test fun malformedModelRejected() {
        assertTrue(runCatching { E22Stream(ByteArray(20).inputStream()) }.isFailure)
    }

    @Test fun discontinuitiesRequireNewHistory() {
        val file = File("../../ml_records/grade-e22/20261209-fp32.bin")
        org.junit.Assume.assumeTrue(file.isFile)
        val corrupt = file.readBytes()
        corrupt[corrupt.lastIndex] = (corrupt.last().toInt() xor 1).toByte()
        assertTrue(runCatching { E22Stream(corrupt.inputStream()) }.isFailure)
        val stream = E22Stream(file.inputStream())
        val outputs = mutableListOf<E22Stream.Estimate>()
        fun push(i: Int, t: Long, flags: Int = 0) {
            stream.accept(StreamPacket(flags,i and 65535,i*832L,0,0,ShortArray(832*6)),t,1.0/832) { outputs.add(it) }
        }
        for (i in 0..7) push(i,i*100L)
        assertEquals(1,outputs.size)
        push(9,800)
        push(10,1200)
        for (i in 11..17) push(i,1200+(i-10)*100L,if (i==11) 2 else 0)
        assertEquals(1,outputs.size)
        push(18,2000)
        assertEquals(2,outputs.size)
        assertTrue(outputs.all { it.speed.isFinite() && it.grade.isFinite() })
        assertEquals(outputs.last().rawGrade, outputs.last().grade, 0f)
    }
}

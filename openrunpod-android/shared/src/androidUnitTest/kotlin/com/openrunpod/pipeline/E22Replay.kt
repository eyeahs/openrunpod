package com.openrunpod.pipeline

import com.openrunpod.protocol.StreamPacket
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reconstruct BLE notifications with recorded arrival times and raw sensor values. */
object E22Replay {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0])
        val out = File(root,"ml_records/grade-e22")
        for (file in out.listFiles()!!.filter { it.name.endsWith("-reference.csv") }.sorted()) {
            val session = file.name.removeSuffix("-reference.csv")
            val dir = File(root,"records/$session")
            val variants = listOf("fp32","fp16","int8")
            val streams = variants.map { E22Stream(File(out,session.take(8)+"-$it.bin").inputStream()) }
            val results = variants.map { File(out,"$session-$it.csv").bufferedWriter() }
            try {
                for (writer in results) writer.write("time,speed,grade,filtered,events,index,ns\n")
                File(dir,"raw.csv").bufferedReader().use { raw ->
                    raw.readLine()
                    File(dir,"packet_timing.csv").bufferedReader().useLines { lines ->
                        lines.drop(1).forEachIndexed { seq, line ->
                            val p = line.split(',')
                            val start = p[0].toLong()
                            val count = p[1].toInt()
                            val t = p[2].toLong()
                            val bytes = ByteBuffer.allocate(16+12*count).order(ByteOrder.LITTLE_ENDIAN)
                            bytes.put(1).put(if (p[4].toBoolean()) 2 else 0).putShort(seq.toShort())
                                .putInt(start.toInt()).putInt(0).putInt(0)
                            repeat(count) { n ->
                                val row = raw.readLine().split(',')
                                check(row[0].toLong()==start+n)
                                for (j in 1..6) bytes.putShort(row[j].toShort())
                            }
                            val packet = checkNotNull(StreamPacket.parse(bytes.array()))
                            for ((k,stream) in streams.withIndex()) {
                                val before = System.nanoTime()
                                stream.accept(packet,t,p[3].toDouble()/1000.0) { r ->
                                    val elapsed = System.nanoTime()-before
                                    results[k].write("${r.timeMs},${r.speed},${r.rawGrade},${r.grade},${r.events},${r.index},$elapsed\n")
                                }
                            }
                        }
                    }
                    check(raw.readLine()==null)
                }
            } finally {
                results.forEach { it.close() }
            }
            println(session)
        }
    }
}

package com.openrunpod.protocol

/** Bluetooth SIG Heart Rate Measurement (0x2A37). RR intervals use units of 1/1024 s. */
data class HeartRateMeasurement(
    val bpm: Int,
    val sensorContact: Boolean?,
    val rrIntervalsMs: List<Double>,
) {
    companion object {
        fun parse(value: ByteArray): HeartRateMeasurement? {
            if (value.size < 2) return null
            val flags = value[0].toInt() and 0xFF
            val wide = flags and 1 != 0
            var offset = if (wide) 3 else 2
            if (value.size < offset) return null

            fun u16(index: Int) = (value[index].toInt() and 0xFF) or ((value[index + 1].toInt() and 0xFF) shl 8)
            val bpm = if (wide) u16(1) else value[1].toInt() and 0xFF
            val contact = if (flags and 4 != 0) flags and 2 != 0 else null
            if (flags and 8 != 0) offset += 2 // Energy Expended
            if (offset > value.size) return null
            val rr = ArrayList<Double>()
            if (flags and 16 != 0) {
                if (value.size - offset < 2 || (value.size - offset) % 2 != 0) return null
                while (offset < value.size) {
                    rr.add(u16(offset) * 1000.0 / 1024.0)
                    offset += 2
                }
            }
            return HeartRateMeasurement(bpm, contact, rr)
        }
    }
}

package com.openrunpod.protocol

/** USB CDC envelope for the unchanged v1 IMU packet. See firmware usb_protocol.h. */
internal object PodUsbFrames {
    const val START = 1
    const val STOP = 2
    const val ACCEL_ZERO = 3
    const val STORE_OFFSET = 4
    const val STREAM = 0x81
    const val BUSY = 0x82
    const val IMU_MISSING = 0x83

    private val magic = byteArrayOf(0x4F, 0x52, 0x50, 0x55)
    private const val HEADER_SIZE = 7
    private const val OVERHEAD = HEADER_SIZE + 2
    private const val MAX_PAYLOAD = 244
    private const val MIN_STREAM_PAYLOAD = PodProtocol.HEADER_LEN + PodProtocol.SAMPLE_LEN

    fun encode(type: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        require(payload.size <= MAX_PAYLOAD)
        return ByteArray(payload.size + OVERHEAD).apply {
            magic.copyInto(this)
            this[4] = type.toByte()
            this[5] = payload.size.toByte()
            this[6] = (payload.size ushr 8).toByte()
            payload.copyInto(this, HEADER_SIZE)
            val crcAt = size - 2
            val crc = crc16(this, magic.size, crcAt)
            this[crcAt] = crc.toByte()
            this[crcAt + 1] = (crc ushr 8).toByte()
        }
    }

    class Reader {
        private val buffer = ByteArray(MAX_PAYLOAD + OVERHEAD)
        private var size = 0

        fun push(bytes: ByteArray, length: Int, onFrame: (type: Int, payload: ByteArray) -> Unit) {
            for (index in 0 until length) {
                buffer[size++] = bytes[index]
                while (size > 0) {
                    if ((0 until minOf(size, magic.size)).all { buffer[it] == magic[it] }) {
                        if (size < HEADER_SIZE) break
                        val type = unsigned(buffer[4])
                        val payloadLength = read16(buffer, 5)
                        if (validFromPod(type, payloadLength)) {
                            val total = payloadLength + OVERHEAD
                            if (size < total) break
                            val crcAt = total - 2
                            if (crc16(buffer, magic.size, crcAt) == read16(buffer, crcAt)) {
                                val payload = buffer.copyOfRange(HEADER_SIZE, crcAt)
                                discard(total)
                                onFrame(type, payload)
                                continue
                            }
                        }
                    }
                    discard(1)
                }
            }
        }

        private fun discard(count: Int) {
            buffer.copyInto(buffer, startIndex = count, endIndex = size)
            size -= count
        }
    }

    private fun validFromPod(type: Int, length: Int): Boolean = when (type) {
        STREAM -> length in MIN_STREAM_PAYLOAD..MAX_PAYLOAD
        BUSY, IMU_MISSING -> length == 0
        else -> false
    }

    private fun unsigned(byte: Byte) = byte.toInt() and 0xFF

    private fun read16(bytes: ByteArray, at: Int) =
        unsigned(bytes[at]) or (unsigned(bytes[at + 1]) shl 8)

    private fun crc16(bytes: ByteArray, start: Int, end: Int): Int {
        var crc = 0xFFFF
        for (index in start until end) {
            crc = crc xor (unsigned(bytes[index]) shl 8)
            repeat(8) {
                val top = crc and 0x8000
                crc = ((crc shl 1) and 0xFFFF) xor if (top != 0) 0x1021 else 0
            }
        }
        return crc
    }
}

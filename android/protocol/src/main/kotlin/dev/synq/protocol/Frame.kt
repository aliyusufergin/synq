package dev.synq.protocol

/** A frame as defined in PROTOCOL.md section 5. */
class Frame(val type: Int, val payload: ByteArray) {
    init {
        require(type in 0..255) { "type must be a byte" }
        require(payload.size + 1 <= MAX_LENGTH) { "frame payload too large" }
    }

    fun encoded(): ByteArray {
        val length = 1 + payload.size
        val out = ByteArray(5 + payload.size)
        out[0] = (length ushr 24).toByte()
        out[1] = (length ushr 16).toByte()
        out[2] = (length ushr 8).toByte()
        out[3] = length.toByte()
        out[4] = type.toByte()
        payload.copyInto(out, 5)
        return out
    }

    companion object {
        const val JSON_TYPE = 0x01
        /** Largest valid value of the length field (type byte + 1 MiB payload). */
        const val MAX_LENGTH = 1 + 1024 * 1024
    }
}

class FrameException(val kind: Kind) : Exception(kind.name) {
    enum class Kind {
        /** Length field is 0 or above [Frame.MAX_LENGTH]. The connection must be closed. */
        INVALID_LENGTH,
        /** The stream ended inside a frame. */
        TRUNCATED,
        /** A message is too large to send in one frame. Nothing was sent. */
        PAYLOAD_TOO_LARGE,
    }
}

/**
 * Incremental frame decoder. Feed bytes as they arrive with [append], then call [next]
 * until it returns null.
 */
class FrameDecoder {
    private var data = ByteArray(4096)
    private var pos = 0  // start of unread bytes
    private var end = 0  // end of unread bytes

    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (end + length > data.size) {
            // Compact, then grow if still needed.
            val unread = end - pos
            val target = if (unread + length > data.size) maxOf(data.size * 2, unread + length) else data.size
            val next = if (target == data.size) data else ByteArray(target)
            data.copyInto(next, 0, pos, end)
            data = next
            pos = 0
            end = unread
        }
        bytes.copyInto(data, end, offset, offset + length)
        end += length
    }

    val bufferedCount: Int get() = end - pos

    /**
     * Returns the next complete frame, or null if more bytes are needed.
     * Throws INVALID_LENGTH as soon as a bad header is seen, without waiting for the payload.
     */
    fun next(): Frame? {
        if (bufferedCount < 4) return null
        val length = ((data[pos].toLong() and 0xFF) shl 24) or ((data[pos + 1].toLong() and 0xFF) shl 16) or
            ((data[pos + 2].toLong() and 0xFF) shl 8) or (data[pos + 3].toLong() and 0xFF)
        if (length < 1 || length > Frame.MAX_LENGTH) throw FrameException(FrameException.Kind.INVALID_LENGTH)
        val len = length.toInt()
        if (bufferedCount < 4 + len) return null
        val type = data[pos + 4].toInt() and 0xFF
        val payload = data.copyOfRange(pos + 5, pos + 4 + len)
        pos += 4 + len
        if (pos == end) { pos = 0; end = 0 }
        return Frame(type, payload)
    }

    /** Call when the stream has ended. Throws TRUNCATED if a partial frame is buffered. */
    fun finish() {
        if (bufferedCount != 0) throw FrameException(FrameException.Kind.TRUNCATED)
    }

    /** Removes and returns all buffered bytes (used on a data connection after the header frame). */
    fun takeRemaining(): ByteArray {
        val rest = data.copyOfRange(pos, end)
        pos = 0
        end = 0
        return rest
    }
}

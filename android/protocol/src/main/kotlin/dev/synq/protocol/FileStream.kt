package dev.synq.protocol

import java.security.MessageDigest

/**
 * Receives the raw part of a data connection (PROTOCOL.md section 8): exactly [size] bytes,
 * then their 32-byte SHA-256. Feed bytes with [consume]; file bytes come back to be written.
 */
class FileStreamReceiver(val size: Long) {
    class StreamException(val kind: Kind) : Exception(kind.name) {
        enum class Kind { HASH_MISMATCH, TRUNCATED, TOO_MUCH_DATA }
    }

    var received: Long = 0
        private set
    private val digest = MessageDigest.getInstance("SHA-256")
    private val trailer = ByteArray(32)
    private var trailerLen = 0

    val isComplete: Boolean get() = received == size && trailerLen == 32

    /**
     * Returns the part of the input that belongs to the file. Throws HASH_MISMATCH when the trailer
     * is complete and wrong, TOO_MUCH_DATA when bytes arrive after the trailer.
     */
    fun consume(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): ByteArray {
        var off = offset
        var len = length
        var fileBytes = ByteArray(0)
        if (received < size) {
            val n = minOf(len.toLong(), size - received).toInt()
            fileBytes = bytes.copyOfRange(off, off + n)
            digest.update(fileBytes)
            received += n
            off += n
            len -= n
        }
        if (len > 0) {
            if (len > 32 - trailerLen) throw StreamException(StreamException.Kind.TOO_MUCH_DATA)
            bytes.copyInto(trailer, trailerLen, off, off + len)
            trailerLen += len
            if (trailerLen == 32 && !MessageDigest.isEqual(digest.digest(), trailer)) {
                throw StreamException(StreamException.Kind.HASH_MISMATCH)
            }
        }
        return fileBytes
    }

    /** Call when the connection ends. */
    fun finish() {
        if (!isComplete) throw StreamException(StreamException.Kind.TRUNCATED)
    }
}

/** Produces the 32-byte trailer for a sent file. */
class FileStreamSender {
    private val digest = MessageDigest.getInstance("SHA-256")
    fun update(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) = digest.update(bytes, offset, length)
    fun trailer(): ByteArray = digest.digest()
}

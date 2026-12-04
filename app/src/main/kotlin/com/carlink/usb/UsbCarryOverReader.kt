package com.carlink.usb

/**
 * Single-threaded carry-over reader for the USB bulk-IN read loop.
 *
 * Solves the chunk-buffer over-read hazard on non-video USB bulk transfers:
 * when a non-video payload lands on an exact 512-byte USB HS packet boundary
 * (no trailing ZLP), a 16 KB bulkTransfer keeps reading straight into the next
 * message's 16-byte header (and possibly its payload). Instead of discarding
 * excess bytes past `header.length` — which drops the next header and desyncs
 * framing — this reader retains trailing bytes in [carryBuffer] and serves them
 * first to the following [readHeader], [readNonVideoPayload], or
 * [readVideoPayloadDirect] call.
 *
 * Threading: owned exclusively by the single USB-ReadLoop thread.
 */
internal class UsbCarryOverReader(
    private val chunkSize: Int = DEFAULT_CHUNK_SIZE,
    private val isActive: () -> Boolean,
    private val bulkRead: (buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int) -> Int,
) {
    private val carryBuffer = ByteArray(chunkSize)
    private var carryOffset = 0
    private var carryLength = 0

    val bufferedBytes: Int get() = carryLength

    /**
     * Read a 16-byte protocol header into [dest].
     *
     * Fast path: when no leftover bytes are buffered, performs a single direct 16-byte
     * bulk read into [dest], preserving exact timeout (`-1`) and short-read semantics.
     * Carry-over path: drains buffered bytes first, topping up via full-[chunkSize]
     * reads into [carryBuffer] only when fewer than 16 bytes were buffered (preserving
     * any excess for the subsequent payload read).
     */
    fun readHeader(
        dest: ByteArray,
        timeoutMs: Int,
    ): Int {
        if (carryLength == 0) {
            return bulkRead(dest, 0, HEADER_SIZE, timeoutMs)
        }

        var copied = drainCarryInto(dest, 0, HEADER_SIZE)
        var consecutiveZeroReads = 0
        var keepReading = true
        while (copied < HEADER_SIZE && keepReading && isActive()) {
            val read = bulkRead(carryBuffer, 0, carryBuffer.size, timeoutMs)
            if (read > 0) {
                consecutiveZeroReads = 0
                carryOffset = 0
                carryLength = read
                copied += drainCarryInto(dest, copied, HEADER_SIZE - copied)
            } else if (read == 0) {
                consecutiveZeroReads++
                keepReading = consecutiveZeroReads < MAX_CONSECUTIVE_ZERO_READS
            } else {
                keepReading = false
            }
        }
        return copied
    }

    /**
     * Read [length] non-video payload bytes into [dest] starting at offset 0.
     *
     * Always issues full-[chunkSize] USB bulk reads into [carryBuffer] (multiple of 512B
     * to avoid USB `-EOVERFLOW` babble) and keeps any trailing bytes past [length] in
     * [carryBuffer] for the next message instead of discarding them.
     */
    fun readNonVideoPayload(
        dest: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): Int {
        var totalRead = drainCarryInto(dest, 0, length)
        var consecutiveZeroReads = 0
        var keepReading = true
        while (totalRead < length && keepReading && isActive()) {
            val read = bulkRead(carryBuffer, 0, carryBuffer.size, timeoutMs)
            if (read > 0) {
                consecutiveZeroReads = 0
                carryOffset = 0
                carryLength = read
                totalRead += drainCarryInto(dest, totalRead, length - totalRead)
            } else if (read == 0) {
                consecutiveZeroReads++
                keepReading = consecutiveZeroReads < MAX_CONSECUTIVE_ZERO_READS
            } else {
                keepReading = false
            }
        }
        return totalRead
    }

    /**
     * Read [length] video payload bytes into [dest] starting at offset 0.
     *
     * Drains any carried-over bytes first (in case a prior bulk transfer coalesced
     * the video header plus leading video bytes), then reads remaining bytes directly
     * into [dest] in chunks up to [chunkSize] for zero-copy direct handoff.
     */
    fun readVideoPayloadDirect(
        dest: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): DirectReadResult {
        var totalRead = drainCarryInto(dest, 0, length)
        var readAttempts = 0
        var lastChunkResult = if (totalRead > 0) totalRead else 0

        while (totalRead < length && isActive()) {
            val remaining = length - totalRead
            val requestSize = minOf(remaining, chunkSize)
            readAttempts++
            val chunkRead = bulkRead(dest, totalRead, requestSize, timeoutMs)
            lastChunkResult = chunkRead
            if (chunkRead > 0) {
                totalRead += chunkRead
            } else {
                break
            }
        }
        return DirectReadResult(
            totalRead = totalRead,
            readAttempts = readAttempts,
            lastChunkResult = lastChunkResult,
        )
    }

    private fun drainCarryInto(
        dest: ByteArray,
        destOffset: Int,
        maxBytes: Int,
    ): Int {
        if (carryLength == 0 || maxBytes <= 0) return 0
        val toCopy = minOf(carryLength, maxBytes)
        System.arraycopy(carryBuffer, carryOffset, dest, destOffset, toCopy)
        carryOffset += toCopy
        carryLength -= toCopy
        if (carryLength == 0) {
            carryOffset = 0
        }
        return toCopy
    }

    data class DirectReadResult(
        val totalRead: Int,
        val readAttempts: Int,
        val lastChunkResult: Int,
    )

    companion object {
        const val DEFAULT_CHUNK_SIZE = 16384
        private const val HEADER_SIZE = 16
        private const val MAX_CONSECUTIVE_ZERO_READS = 8
    }
}

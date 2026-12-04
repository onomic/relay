package com.carlink.usb

import com.carlink.protocol.MessageParser
import com.carlink.protocol.MessageSerializer
import com.carlink.protocol.MessageType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class UsbCarryOverReaderTest {
    @Test
    fun preservesNextAudioHeaderCoalescedAfter512ByteAlignedPayload() {
        // Reproduces Session 1 log bug: a 512-byte-aligned non-video payload arrives
        // in the same USB bulk transfer as the next AUDIO_DATA 16-byte header.
        val firstPayload = ByteArray(512) { idx -> (idx and 0xFF).toByte() }
        val audioPayload = ByteArray(48) { idx -> (0xA0 + (idx % 32)).toByte() }
        val audioHeader = MessageSerializer.createHeader(MessageType.AUDIO_DATA, audioPayload.size)

        val transfers =
            ArrayDeque(
                listOf(
                    firstPayload + audioHeader,
                    audioPayload,
                ),
            )
        var bulkCalls = 0
        val reader =
            UsbCarryOverReader(
                isActive = { true },
                bulkRead = { buf, off, len, _ ->
                    bulkCalls++
                    val next = transfers.removeFirstOrNull() ?: return@UsbCarryOverReader -1
                    val toCopy = minOf(next.size, len)
                    System.arraycopy(next, 0, buf, off, toCopy)
                    toCopy
                },
            )

        val gotFirst = ByteArray(firstPayload.size)
        assertEquals(firstPayload.size, reader.readNonVideoPayload(gotFirst, firstPayload.size, 1000))
        assertArrayEquals(firstPayload, gotFirst)
        assertEquals(16, reader.bufferedBytes)
        assertEquals(1, bulkCalls)

        // Next header must be served entirely from carry-over buffer (zero USB reads)
        val headerBuf = ByteArray(16)
        assertEquals(16, reader.readHeader(headerBuf, 1000))
        assertEquals(1, bulkCalls)
        assertEquals(0, reader.bufferedBytes)

        val parsedHeader = MessageParser.parseHeader(headerBuf)
        assertEquals(MessageType.AUDIO_DATA, parsedHeader.type)
        assertEquals(audioPayload.size, parsedHeader.length)

        val gotAudio = ByteArray(audioPayload.size)
        assertEquals(audioPayload.size, reader.readNonVideoPayload(gotAudio, audioPayload.size, 1000))
        assertArrayEquals(audioPayload, gotAudio)
        assertEquals(2, bulkCalls)
    }

    @Test
    fun preservesCoalescedVideoHeaderAndLeadingVideoBytes() {
        // Reproduces Session 2 log bug: a non-video payload rolls into a VIDEO_DATA
        // 16-byte header plus the leading bytes of the video frame.
        val firstPayload = ByteArray(256) { 0x33 }
        val videoPayload = ByteArray(300) { idx -> ((idx * 7) and 0xFF).toByte() }
        val videoHeader = MessageSerializer.createHeader(MessageType.VIDEO_DATA, videoPayload.size)
        val leadingVideo = videoPayload.copyOfRange(0, 120)
        val trailingVideo = videoPayload.copyOfRange(120, videoPayload.size)

        val transfers =
            ArrayDeque(
                listOf(
                    firstPayload + videoHeader + leadingVideo,
                    trailingVideo,
                ),
            )
        val reader =
            UsbCarryOverReader(
                isActive = { true },
                bulkRead = { buf, off, len, _ ->
                    val next = transfers.removeFirstOrNull() ?: return@UsbCarryOverReader -1
                    val toCopy = minOf(next.size, len)
                    System.arraycopy(next, 0, buf, off, toCopy)
                    toCopy
                },
            )

        val gotFirst = ByteArray(firstPayload.size)
        assertEquals(firstPayload.size, reader.readNonVideoPayload(gotFirst, firstPayload.size, 1000))
        assertEquals(16 + leadingVideo.size, reader.bufferedBytes)

        val headerBuf = ByteArray(16)
        assertEquals(16, reader.readHeader(headerBuf, 1000))
        val parsed = MessageParser.parseHeader(headerBuf)
        assertEquals(MessageType.VIDEO_DATA, parsed.type)
        assertEquals(videoPayload.size, parsed.length)

        val videoBuf = ByteArray(videoPayload.size)
        val directResult = reader.readVideoPayloadDirect(videoBuf, videoPayload.size, 1000)
        assertEquals(videoPayload.size, directResult.totalRead)
        assertEquals(1, directResult.readAttempts)
        assertArrayEquals(videoPayload, videoBuf)
        assertEquals(0, reader.bufferedBytes)
    }

    @Test
    fun stitchesHeaderSplitAcrossCarryOverAndNextTransfer() {
        val firstPayload = ByteArray(32) { 0x11 }
        val secondPayload = ByteArray(24) { idx -> (idx + 1).toByte() }
        val secondHeader = MessageSerializer.createHeader(MessageType.COMMAND, secondPayload.size)

        val transfers =
            ArrayDeque(
                listOf(
                    firstPayload + secondHeader.copyOfRange(0, 6),
                    secondHeader.copyOfRange(6, 16) + secondPayload,
                ),
            )
        val reader =
            UsbCarryOverReader(
                isActive = { true },
                bulkRead = { buf, off, len, _ ->
                    val next = transfers.removeFirstOrNull() ?: return@UsbCarryOverReader -1
                    val toCopy = minOf(next.size, len)
                    System.arraycopy(next, 0, buf, off, toCopy)
                    toCopy
                },
            )

        val gotFirst = ByteArray(firstPayload.size)
        assertEquals(firstPayload.size, reader.readNonVideoPayload(gotFirst, firstPayload.size, 1000))
        assertEquals(6, reader.bufferedBytes)

        val headerBuf = ByteArray(16)
        assertEquals(16, reader.readHeader(headerBuf, 1000))
        val parsed = MessageParser.parseHeader(headerBuf)
        assertEquals(MessageType.COMMAND, parsed.type)
        assertEquals(secondPayload.size, parsed.length)
        assertEquals(secondPayload.size, reader.bufferedBytes)

        val gotSecond = ByteArray(secondPayload.size)
        assertEquals(secondPayload.size, reader.readNonVideoPayload(gotSecond, secondPayload.size, 1000))
        assertArrayEquals(secondPayload, gotSecond)
        assertEquals(0, reader.bufferedBytes)
    }

    @Test
    fun fastPathHeaderReadPreservesDirectTimeoutSemantics() {
        var requestedLength = 0
        val reader =
            UsbCarryOverReader(
                isActive = { true },
                bulkRead = { _, _, len, _ ->
                    requestedLength = len
                    -1
                },
            )
        val headerBuf = ByteArray(16)
        assertEquals(-1, reader.readHeader(headerBuf, 30_000))
        assertEquals(16, requestedLength)
    }
}

package org.siloserver.silo.common.player.subtitle

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import android.net.Uri
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.libass.LibassBridge

@UnstableApi
@RunWith(RobolectricTestRunner::class)
class StreamingAssExtractorTest {
    @Test
    fun `streams line-aligned chunks including oversized vector lines and deduplicates seeks`() {
        val longDrawing = "Dialogue: 0,0:00:05.00,0:00:06.00,Sign,,0,0,0,,{\\p1}" +
            "m 0 0 l 10 10 ".repeat(12_000) + "\r\n"
        val script = buildString {
            append("[Script Info]\r\nPlayResX: 1920\r\nPlayResY: 1080\r\n")
            append("[Events]\r\n")
            repeat(500) { idx ->
                append("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Line $idx\r\n")
            }
            append(longDrawing)
            append("Dialogue: 0,0:00:07.00,0:00:08.00,Default,,0,0,0,,Final line without newline")
        }
        val bytes = script.encodeToByteArray()

        val fedChunks = mutableListOf<String>()
        var finishCalls = 0
        val sink = object : LibassBridge.StreamingAssSink {
            override fun feed(data: ByteArray, offset: Int, length: Int) {
                fedChunks.add(String(data, offset, length, Charsets.UTF_8))
            }

            override fun finish() {
                finishCalls++
            }
        }
        val extractor = StreamingAssExtractor(
            sink = sink,
            sourceFormat = Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build(),
            cueReplacementBehavior = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
            maxBytes = 16L * 1024L * 1024L,
        )
        extractor.init(NoOpExtractorOutput())

        readAll(extractor, bytes)

        // Every chunk except possibly the final chunk (whose source had no trailing newline)
        // must end on a complete line boundary.
        assertTrue(fedChunks.size > 1)
        for (i in 0 until fedChunks.lastIndex) {
            val chunk = fedChunks[i]
            assertTrue(
                chunk.endsWith("\n") || chunk.endsWith("\r"),
                "Chunk $i split a line mid-way",
            )
        }
        assertEquals(script, fedChunks.joinToString(separator = ""))
        assertEquals(1, finishCalls)

        // Subsequent Media3 start/resume seek must be a no-op and never duplicate events.
        extractor.seek(0L, 120_000_000L)
        readAll(extractor, bytes)
        assertEquals(script, fedChunks.joinToString(separator = ""))
        assertEquals(1, finishCalls)
    }

    @Test
    fun `resumes interrupted partial load without duplicating already-fed lines`() {
        val script = buildString {
            append("[Script Info]\n")
            repeat(4_000) { idx ->
                append("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Row $idx padding text\n")
            }
        }
        val bytes = script.encodeToByteArray()
        assertTrue(bytes.size > 150_000)

        val fed = StringBuilder()
        var finishCalls = 0
        val sink = object : LibassBridge.StreamingAssSink {
            override fun feed(data: ByteArray, offset: Int, length: Int) {
                fed.append(String(data, offset, length, Charsets.UTF_8))
            }

            override fun finish() {
                finishCalls++
            }
        }
        val extractor = StreamingAssExtractor(
            sink = sink,
            sourceFormat = Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build(),
            cueReplacementBehavior = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
            maxBytes = 16L * 1024L * 1024L,
        )
        extractor.init(NoOpExtractorOutput())

        // Read only the first chunk, then interrupt with a seek back to byte 0.
        val firstInput = openExtractorInput(bytes)
        val posHolder = PositionHolder()
        assertEquals(Extractor.RESULT_CONTINUE, extractor.read(firstInput, posHolder))
        assertTrue(fed.isNotEmpty())
        assertEquals(0, finishCalls)

        extractor.seek(0L, 60_000_000L)
        readAll(extractor, bytes)

        assertEquals(script, fed.toString())
        assertEquals(1, finishCalls)
    }

    @Test
    fun `throws IOException instead of silently truncating when maxBytes is exceeded`() {
        val script = "[Script Info]\n" + "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,abc\n".repeat(20)
        val bytes = script.encodeToByteArray()

        var finishCalls = 0
        val sink = object : LibassBridge.StreamingAssSink {
            override fun feed(data: ByteArray, offset: Int, length: Int) = Unit
            override fun finish() {
                finishCalls++
            }
        }
        val extractor = StreamingAssExtractor(
            sink = sink,
            sourceFormat = Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build(),
            cueReplacementBehavior = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
            maxBytes = 128L,
        )
        extractor.init(NoOpExtractorOutput())

        var threw = false
        try {
            readAll(extractor, bytes)
        } catch (_: java.io.IOException) {
            threw = true
        }
        assertTrue(threw, "Expected IOException when stripped ASS exceeds maxBytes")
        assertEquals(0, finishCalls)
    }

    @Test
    fun `keeps UTF-16LE chunks aligned to 2-byte code units even with CJK 0x0A and 0x0D bytes`() {
        // U+4E0A ('上') encodes as 0x0A 0x4E in UTF-16LE; U+4E0D ('不') encodes as 0x0D 0x4E.
        // Byte-wise ASCII scanning would split mid-code-unit on those bytes.
        val script = buildString {
            append("[Script Info]\r\nPlayResX: 1920\r\n[Events]\r\n")
            repeat(2_000) { idx ->
                append("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,上不Line $idx\r\n")
            }
        }
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val payload = bom + script.toByteArray(Charsets.UTF_16LE)
        assertTrue(payload.size > 160_000)

        val chunks = mutableListOf<ByteArray>()
        var finishCalls = 0
        val sink = object : LibassBridge.StreamingAssSink {
            override fun feed(data: ByteArray, offset: Int, length: Int) {
                chunks.add(data.copyOfRange(offset, offset + length))
            }

            override fun finish() {
                finishCalls++
            }
        }
        val extractor = StreamingAssExtractor(
            sink = sink,
            sourceFormat = Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build(),
            cueReplacementBehavior = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE,
            maxBytes = 16L * 1024L * 1024L,
        )
        extractor.init(NoOpExtractorOutput())

        readAll(extractor, payload)

        assertTrue(chunks.size > 1)
        for ((index, chunk) in chunks.withIndex()) {
            assertEquals(0, chunk.size % 2, "UTF-16LE chunk $index split a 2-byte code unit")
            assertTrue(
                chunk.size >= 2 && chunk[chunk.size - 2] == '\n'.code.toByte() && chunk[chunk.size - 1] == 0.toByte(),
                "UTF-16LE chunk $index did not end on a UTF-16LE newline",
            )
        }
        val combined = java.io.ByteArrayOutputStream().apply {
            chunks.forEach { write(it) }
        }.toByteArray()
        assertEquals(script, String(combined, 2, combined.size - 2, Charsets.UTF_16LE))
        assertEquals(1, finishCalls)
    }

    private fun openExtractorInput(bytes: ByteArray): DefaultExtractorInput {
        val ds = ByteArrayDataSource(bytes)
        ds.open(DataSpec(Uri.parse("https://example.test/sub.ass")))
        return DefaultExtractorInput(ds, 0L, bytes.size.toLong())
    }

    private fun readAll(extractor: Extractor, bytes: ByteArray) {
        val input = openExtractorInput(bytes)
        val posHolder = PositionHolder()
        while (true) {
            val res = extractor.read(input, posHolder)
            if (res == Extractor.RESULT_END_OF_INPUT) break
        }
    }

    private class NoOpExtractorOutput : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput = androidx.media3.extractor.DiscardingTrackOutput()
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) = Unit
    }
}

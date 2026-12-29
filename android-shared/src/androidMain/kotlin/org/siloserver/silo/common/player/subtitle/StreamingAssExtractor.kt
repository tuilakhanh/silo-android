package org.siloserver.silo.common.player.subtitle

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.IndexSeekMap
import androidx.media3.extractor.PositionHolder
import java.io.IOException
import org.siloserver.silo.libass.LibassBridge

/**
 * Incrementally streams a sidecar ASS/SSA script into native libass in
 * line-aligned chunks without buffering the whole script in Java ART heap.
 *
 * Media3's stock [androidx.media3.extractor.text.SubtitleExtractor] reads the
 * entire sidecar into a single growing `byte[]` before invoking the parser once.
 * On Android devices with a standard 256 MiB ART heap (where video buffering
 * already holds ~100 MiB), heavy fansub `.ass` scripts with 35–150 MiB of
 * vector typesetting or `[Graphics]` immediately hit `OutOfMemoryError`.
 *
 * libass's `ass_process_data` retains parser state across calls as long as each
 * chunk ends on a line boundary. This extractor therefore reads fixed 128 KiB
 * buffers, splits on line breaks, feeds each aligned slice straight to native
 * C++ memory via [LibassBridge.StreamingAssSink], and emits zero Media3 cues
 * (overlay rendering is driven directly by libass).
 */
@UnstableApi
internal class StreamingAssExtractor(
    private val sink: LibassBridge.StreamingAssSink,
    private val sourceFormat: Format,
    private val cueReplacementBehavior: Int,
    private val maxBytes: Long,
    private val onLoadingChanged: ((Boolean) -> Unit)? = null,
) : Extractor {
    private val readBuffer = ByteArray(READ_BUFFER_BYTES)
    private var pendingLine = ByteArray(INITIAL_PENDING_LINE_BYTES)
    private var pendingLen = 0

    private var bytesSeen = 0L
    private var fedStreamOffset = 0L
    private var remainingSkipBytes = 0L
    private var alignToNextLine = false
    private var parsedComplete = false
    private var reportedLoading = false

    private val seekMap = IndexSeekMap(
        longArrayOf(0L),
        longArrayOf(0L),
        C.TIME_UNSET,
    )

    override fun sniff(input: ExtractorInput): Boolean = true

    override fun init(output: ExtractorOutput) {
        val track = output.track(0, C.TRACK_TYPE_TEXT)
        track.format(
            sourceFormat.buildUpon()
                .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
                .setCodecs(sourceFormat.sampleMimeType)
                .setCueReplacementBehavior(cueReplacementBehavior)
                .build(),
        )
        output.endTracks()
        output.seekMap(seekMap)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (parsedComplete) return Extractor.RESULT_END_OF_INPUT
        setLoading(true)
        return try {
            readNextChunk(input)
        } catch (error: Throwable) {
            setLoading(false)
            throw error
        }
    }

    private fun readNextChunk(input: ExtractorInput): Int {
        val read = input.read(readBuffer, 0, readBuffer.size)
        if (read == C.RESULT_END_OF_INPUT) {
            if (remainingSkipBytes > 0L) {
                throw IOException(
                    "Unexpected EOF while resuming ASS stream ($remainingSkipBytes skip bytes remaining)",
                )
            }
            if (!alignToNextLine && pendingLen > 0) {
                sink.feed(pendingLine, 0, pendingLen)
                fedStreamOffset += pendingLen
                pendingLen = 0
            }
            parsedComplete = true
            pendingLine = ByteArray(0)
            sink.finish()
            setLoading(false)
            org.siloserver.silo.common.player.SubDiag.log(
                "streaming ASS complete bytes=$fedStreamOffset",
            )
            return Extractor.RESULT_END_OF_INPUT
        }
        if (read <= 0) return Extractor.RESULT_CONTINUE

        var srcOff = 0
        var srcLen = read
        if (remainingSkipBytes > 0L) {
            if (srcLen.toLong() <= remainingSkipBytes) {
                remainingSkipBytes -= srcLen.toLong()
                bytesSeen += srcLen.toLong()
                return Extractor.RESULT_CONTINUE
            }
            val skip = remainingSkipBytes.toInt()
            srcOff += skip
            srcLen -= skip
            bytesSeen += skip.toLong()
            remainingSkipBytes = 0L
        }

        if (alignToNextLine) {
            val srcEnd = srcOff + srcLen
            val firstBreakEnd = findFirstLineBreakEnd(readBuffer, srcOff, srcEnd)
            if (firstBreakEnd >= srcEnd &&
                readBuffer[srcEnd - 1] != '\n'.code.toByte() &&
                readBuffer[srcEnd - 1] != '\r'.code.toByte()
            ) {
                bytesSeen += srcLen.toLong()
                fedStreamOffset = maxOf(fedStreamOffset, bytesSeen)
                return Extractor.RESULT_CONTINUE
            }
            val discarded = firstBreakEnd - srcOff
            srcOff = firstBreakEnd
            srcLen -= discarded
            bytesSeen += discarded.toLong()
            fedStreamOffset = maxOf(fedStreamOffset, bytesSeen)
            alignToNextLine = false
            if (srcLen <= 0) return Extractor.RESULT_CONTINUE
        }

        bytesSeen += srcLen.toLong()
        if (maxBytes > 0L && bytesSeen > maxBytes) {
            pendingLen = 0
            throw IOException("Stripped ASS subtitle exceeded $maxBytes byte limit")
        }

        val srcEnd = srcOff + srcLen
        val lastBreakEnd = findLastSafeLineBreakEnd(readBuffer, srcOff, srcEnd)
        if (lastBreakEnd <= srcOff) {
            // No complete line break in this chunk yet: carry into pendingLine.
            appendPendingOrThrow(readBuffer, srcOff, srcLen)
            return Extractor.RESULT_CONTINUE
        }

        var directStart = srcOff
        if (pendingLen > 0) {
            val firstBreakEnd = findFirstLineBreakEnd(readBuffer, srcOff, lastBreakEnd)
            val headLen = firstBreakEnd - srcOff
            appendPendingOrThrow(readBuffer, srcOff, headLen)
            sink.feed(pendingLine, 0, pendingLen)
            fedStreamOffset += pendingLen
            pendingLen = 0
            shrinkPendingIfOversized()
            directStart = firstBreakEnd
        }

        if (directStart < lastBreakEnd) {
            val directLen = lastBreakEnd - directStart
            sink.feed(readBuffer, directStart, directLen)
            fedStreamOffset += directLen
        }

        val tailLen = srcEnd - lastBreakEnd
        if (tailLen > 0) {
            appendPendingOrThrow(readBuffer, lastBreakEnd, tailLen)
        }
        return Extractor.RESULT_CONTINUE
    }

    override fun seek(position: Long, timeUs: Long) {
        if (parsedComplete) {
            // Track is already fully loaded in native libass; never re-feed and
            // duplicate dialogue events on Media3 start/resume seeks.
            return
        }
        val targetPos = position.coerceAtLeast(0L)
        pendingLen = 0
        if (targetPos <= fedStreamOffset) {
            remainingSkipBytes = fedStreamOffset - targetPos
            alignToNextLine = false
        } else {
            remainingSkipBytes = 0L
            alignToNextLine = true
            fedStreamOffset = targetPos
        }
        bytesSeen = targetPos
    }

    override fun release() {
        setLoading(false)
        pendingLen = 0
        pendingLine = ByteArray(0)
    }

    private fun setLoading(active: Boolean) {
        if (reportedLoading == active) return
        reportedLoading = active
        onLoadingChanged?.invoke(active)
    }

    private fun appendPendingOrThrow(src: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        val needed = pendingLen.toLong() + len.toLong()
        if (needed > MAX_SINGLE_LINE_BYTES) {
            pendingLen = 0
            shrinkPendingIfOversized()
            throw IOException("Single ASS subtitle line exceeded $MAX_SINGLE_LINE_BYTES byte limit")
        }
        val neededInt = needed.toInt()
        if (neededInt > pendingLine.size) {
            val grown = minOf(
                MAX_SINGLE_LINE_BYTES.toLong(),
                maxOf(needed, pendingLine.size.toLong() * 2L),
            ).toInt()
            pendingLine = pendingLine.copyOf(grown)
        }
        src.copyInto(pendingLine, destinationOffset = pendingLen, startIndex = off, endIndex = off + len)
        pendingLen = neededInt
    }

    private fun shrinkPendingIfOversized() {
        if (pendingLine.size > MAX_RETAINED_PENDING_LINE_BYTES) {
            pendingLine = ByteArray(INITIAL_PENDING_LINE_BYTES)
        }
    }

    private companion object {
        const val READ_BUFFER_BYTES = 128 * 1024
        const val INITIAL_PENDING_LINE_BYTES = 16 * 1024
        const val MAX_RETAINED_PENDING_LINE_BYTES = 2 * 1024 * 1024
        const val MAX_SINGLE_LINE_BYTES = 16 * 1024 * 1024

        /**
         * Returns the index immediately after the last complete line break in
         * `buf[start..end)`. A lone `\r` at `end - 1` is kept in carryover so a
         * `\r\n` split across chunk boundaries is never broken in half.
         */
        fun findLastSafeLineBreakEnd(buf: ByteArray, start: Int, end: Int): Int {
            var i = end - 1
            while (i >= start) {
                val b = buf[i]
                if (b == '\n'.code.toByte()) {
                    return i + 1
                }
                if (b == '\r'.code.toByte() && i < end - 1) {
                    return i + 1
                }
                i--
            }
            return start
        }

        /** Returns the index immediately after the first line break in `buf[start..end)`. */
        fun findFirstLineBreakEnd(buf: ByteArray, start: Int, end: Int): Int {
            var i = start
            while (i < end) {
                val b = buf[i]
                if (b == '\n'.code.toByte()) {
                    return i + 1
                }
                if (b == '\r'.code.toByte()) {
                    return if (i + 1 < end && buf[i + 1] == '\n'.code.toByte()) i + 2 else i + 1
                }
                i++
            }
            return end
        }
    }
}

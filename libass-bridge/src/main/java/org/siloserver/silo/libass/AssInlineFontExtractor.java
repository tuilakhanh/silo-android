package org.siloserver.silo.libass;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Extracts UUencoded embedded fonts from an ASS/SSA script's {@code [Fonts]}
 * section and returns a copy of the script with that section stripped.
 *
 * <p>libass's own {@code ass_process_data} extracts {@code [Fonts]} directly
 * into {@code ASS_Library->fontdata} without deduplication, byte budgets, or
 * notifying {@link AssFontSession}. Extracting them here first routes every
 * inline font through {@link AssFontSession} (deduplicated across retries,
 * bounded per-font and cumulatively, and guaranteed to be cleared via
 * {@code ass_clear_fonts()} on playlist replacement) while avoiding a second
 * duplicate copy inside libass.
 *
 * <p>The 4-character-to-3-byte offset-33 decoding matches the SSA v4+ / libass
 * {@code decode_chars} / {@code decode_font} specification.
 */
final class AssInlineFontExtractor {

    interface FontConsumer {
        boolean accept(String fontName, byte[] fontData);
    }

    static final class Result {
        static final Result NONE = new Result(false, 0, 0, null);

        final boolean foundFontsSection;
        final int decodedFontCount;
        final int acceptedFontCount;
        /** Script bytes with {@code [Fonts]} removed, or null when no {@code [Fonts]} section was present. */
        final byte[] strippedScript;

        Result(boolean foundFontsSection, int decodedFontCount, int acceptedFontCount, byte[] strippedScript) {
            this.foundFontsSection = foundFontsSection;
            this.decodedFontCount = decodedFontCount;
            this.acceptedFontCount = acceptedFontCount;
            this.strippedScript = strippedScript;
        }
    }

    private static final byte[] SECTION_FONTS_LOWER = "[fonts]".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FONTNAME_PREFIX = "fontname:".getBytes(StandardCharsets.US_ASCII);
    private static final byte[][] KNOWN_OTHER_SECTIONS_LOWER = new byte[][] {
            "[script info]".getBytes(StandardCharsets.US_ASCII),
            "[v4 styles]".getBytes(StandardCharsets.US_ASCII),
            "[v4+ styles]".getBytes(StandardCharsets.US_ASCII),
            "[v4++ styles]".getBytes(StandardCharsets.US_ASCII),
            "[events]".getBytes(StandardCharsets.US_ASCII),
            "[graphics]".getBytes(StandardCharsets.US_ASCII),
            "[aegisub project garbage]".getBytes(StandardCharsets.US_ASCII),
            "[aegisub extradata]".getBytes(StandardCharsets.US_ASCII),
    };

    private AssInlineFontExtractor() {
    }

    /**
     * Fast zero-allocation check for a {@code [Fonts]} section header at any
     * line boundary in {@code data[offset..offset+length)}.
     */
    static boolean containsFontsSection(byte[] data, int offset, int length) {
        if (data == null || length < SECTION_FONTS_LOWER.length) return false;
        int end = Math.min(data.length, offset + length);
        int pos = Math.max(0, offset);
        while (pos < end) {
            int lineEnd = findLineEnd(data, pos, end);
            int scanStart = skipUtf8Boms(data, pos, lineEnd);
            int trimmedStart = skipLeadingSpaces(data, scanStart, lineEnd);
            if (isFontsSectionHeader(data, trimmedStart, lineEnd)) {
                return true;
            }
            pos = advancePastLineBreak(data, lineEnd, end);
        }
        return false;
    }

    /**
     * Scans {@code data[offset..offset+length)} for any {@code [Fonts]}
     * section, decodes each {@code fontname:} payload up to
     * {@code maxSingleFontBytes}, delivers it to {@code consumer}, and returns
     * the script without the {@code [Fonts]} section.
     *
     * <p>When no {@code [Fonts]} section exists, returns {@link Result#NONE}
     * without allocating a copy of the script.
     */
    static Result extract(
            byte[] data,
            int offset,
            int length,
            FontConsumer consumer,
            int maxSingleFontBytes
    ) {
        if (data == null || length <= 0 || offset < 0 || offset >= data.length) {
            return Result.NONE;
        }
        int end = Math.min(data.length, offset + length);
        int safeLen = end - offset;
        if (!containsFontsSection(data, offset, safeLen)) {
            return Result.NONE;
        }

        // Maximum UUencoded ASCII length that can decode to maxSingleFontBytes.
        long maxEncodedBytes = maxSingleFontBytes <= 0
                ? 0L
                : (((long) maxSingleFontBytes + 2L) / 3L) * 4L;

        ByteArrayOutputStream stripped = new ByteArrayOutputStream(Math.min(safeLen, 64 * 1024));
        ByteArrayOutputStream encodedBuffer = new ByteArrayOutputStream();
        boolean inFontsSection = false;
        String currentFontName = null;
        boolean currentFontOversized = false;
        int decodedCount = 0;
        int acceptedCount = 0;

        int pos = offset;
        while (pos < end) {
            int lineStart = pos;
            int lineEnd = findLineEnd(data, pos, end);
            int nextPos = advancePastLineBreak(data, lineEnd, end);

            // Mirror libass process_text(): strip UTF-8 BOM at the start of any line.
            int scanStart = skipUtf8Boms(data, lineStart, lineEnd);
            int trimmedStart = skipLeadingSpaces(data, scanStart, lineEnd);
            int trimmedEnd = skipTrailingSpaces(data, trimmedStart, lineEnd);

            if (isFontsSectionHeader(data, trimmedStart, trimmedEnd)) {
                if (inFontsSection && currentFontName != null) {
                    int[] counts = flushCurrentFont(
                            currentFontName,
                            currentFontOversized,
                            encodedBuffer,
                            maxSingleFontBytes,
                            consumer
                    );
                    decodedCount += counts[0];
                    acceptedCount += counts[1];
                }
                inFontsSection = true;
                currentFontName = null;
                currentFontOversized = false;
                encodedBuffer.reset();
                pos = nextPos;
                continue;
            }

            if (inFontsSection) {
                if (isOtherSectionHeader(data, trimmedStart, trimmedEnd)) {
                    if (currentFontName != null) {
                        int[] counts = flushCurrentFont(
                                currentFontName,
                                currentFontOversized,
                                encodedBuffer,
                                maxSingleFontBytes,
                                consumer
                        );
                        decodedCount += counts[0];
                        acceptedCount += counts[1];
                        currentFontName = null;
                        currentFontOversized = false;
                        encodedBuffer.reset();
                    }
                    inFontsSection = false;
                    stripped.write(data, lineStart, nextPos - lineStart);
                } else if (trimmedStart < trimmedEnd) {
                    // Notice: ';' (ASCII 59) is a valid ASS UUencoded byte (value 26),
                    // so we must NEVER treat ';' as a comment once inside [Fonts].
                    // Likewise, exact lowercase "fontname:" cannot collide with UUencoded
                    // lines because lowercase a-z (97..122) lie outside ASCII 33..96.
                    if (startsWithExact(data, trimmedStart, trimmedEnd, FONTNAME_PREFIX)) {
                        if (currentFontName != null) {
                            int[] counts = flushCurrentFont(
                                    currentFontName,
                                    currentFontOversized,
                                    encodedBuffer,
                                    maxSingleFontBytes,
                                    consumer
                            );
                            decodedCount += counts[0];
                            acceptedCount += counts[1];
                        }
                        int nameStart = skipLeadingSpaces(
                                data,
                                trimmedStart + FONTNAME_PREFIX.length,
                                trimmedEnd
                        );
                        currentFontName = nameStart < trimmedEnd
                                ? new String(data, nameStart, trimmedEnd - nameStart, StandardCharsets.UTF_8)
                                : null;
                        currentFontOversized = false;
                        encodedBuffer.reset();
                    } else if (currentFontName != null && !currentFontOversized) {
                        int linePayloadLen = trimmedEnd - trimmedStart;
                        if ((long) encodedBuffer.size() + linePayloadLen > maxEncodedBytes) {
                            currentFontOversized = true;
                            encodedBuffer.reset();
                        } else {
                            encodedBuffer.write(data, trimmedStart, linePayloadLen);
                        }
                    }
                }
            } else {
                stripped.write(data, lineStart, nextPos - lineStart);
            }
            pos = nextPos;
        }

        if (inFontsSection && currentFontName != null) {
            int[] counts = flushCurrentFont(
                    currentFontName,
                    currentFontOversized,
                    encodedBuffer,
                    maxSingleFontBytes,
                    consumer
            );
            decodedCount += counts[0];
            acceptedCount += counts[1];
        }

        return new Result(true, decodedCount, acceptedCount, stripped.toByteArray());
    }

    private static int[] flushCurrentFont(
            String fontName,
            boolean oversized,
            ByteArrayOutputStream encodedBuffer,
            int maxSingleFontBytes,
            FontConsumer consumer
    ) {
        if (oversized || fontName == null || fontName.isEmpty() || encodedBuffer.size() == 0) {
            encodedBuffer.reset();
            return new int[] {0, 0};
        }
        byte[] encoded = encodedBuffer.toByteArray();
        encodedBuffer.reset();
        byte[] decoded = decodeUuencodedFont(encoded, encoded.length);
        if (decoded == null || decoded.length == 0 || decoded.length > maxSingleFontBytes) {
            return new int[] {0, 0};
        }
        boolean accepted = consumer != null && consumer.accept(fontName, decoded);
        return new int[] {1, accepted ? 1 : 0};
    }

    /**
     * Decodes ASS/SSA {@code [Fonts]} UUencoded bytes (6-bit offset-33).
     * Returns {@code null} when the encoded payload is empty or has an invalid
     * length ({@code length % 4 == 1}).
     */
    static byte[] decodeUuencodedFont(byte[] encoded, int encodedLength) {
        if (encoded == null || encodedLength <= 0) return null;
        int len = Math.min(encoded.length, encodedLength);
        int remainder = len % 4;
        if (remainder == 1) {
            return null;
        }
        int decodedSize = (len / 4) * 3 + Math.max(remainder, 1) - 1;
        byte[] out = new byte[decodedSize];
        int src = 0;
        int dst = 0;
        int fullGroups = len / 4;
        for (int g = 0; g < fullGroups; g++) {
            int v0 = ((encoded[src++] & 0xFF) - 33) & 0x3F;
            int v1 = ((encoded[src++] & 0xFF) - 33) & 0x3F;
            int v2 = ((encoded[src++] & 0xFF) - 33) & 0x3F;
            int v3 = ((encoded[src++] & 0xFF) - 33) & 0x3F;
            int value = (v0 << 18) | (v1 << 12) | (v2 << 6) | v3;
            out[dst++] = (byte) (value >>> 16);
            out[dst++] = (byte) ((value >>> 8) & 0xFF);
            out[dst++] = (byte) (value & 0xFF);
        }
        if (remainder == 2) {
            int v0 = ((encoded[src++] & 0xFF) - 33) & 0x3F;
            int v1 = ((encoded[src] & 0xFF) - 33) & 0x3F;
            int value = (v0 << 18) | (v1 << 12);
            out[dst] = (byte) (value >>> 16);
        } else if (remainder == 3) {
            int v0 = ((encoded[src++] & 0xFF) - 33) & 0x3F;
            int v1 = ((encoded[src++] & 0xFF) - 33) & 0x3F;
            int v2 = ((encoded[src] & 0xFF) - 33) & 0x3F;
            int value = (v0 << 18) | (v1 << 12) | (v2 << 6);
            out[dst++] = (byte) (value >>> 16);
            out[dst] = (byte) ((value >>> 8) & 0xFF);
        }
        return out;
    }

    private static int skipUtf8Boms(byte[] data, int pos, int end) {
        int i = pos;
        while (i + 3 <= end
                && (data[i] & 0xFF) == 0xEF
                && (data[i + 1] & 0xFF) == 0xBB
                && (data[i + 2] & 0xFF) == 0xBF) {
            i += 3;
        }
        return i;
    }

    private static int findLineEnd(byte[] data, int pos, int end) {
        int i = pos;
        while (i < end && data[i] != '\n' && data[i] != '\r') {
            i++;
        }
        return i;
    }

    private static int advancePastLineBreak(byte[] data, int lineEnd, int end) {
        if (lineEnd >= end) return end;
        if (data[lineEnd] == '\r') {
            return (lineEnd + 1 < end && data[lineEnd + 1] == '\n') ? lineEnd + 2 : lineEnd + 1;
        }
        return lineEnd + 1;
    }

    private static int skipLeadingSpaces(byte[] data, int start, int end) {
        int i = start;
        while (i < end && (data[i] == ' ' || data[i] == '\t')) {
            i++;
        }
        return i;
    }

    private static int skipTrailingSpaces(byte[] data, int start, int end) {
        int i = end;
        while (i > start && (data[i - 1] == ' ' || data[i - 1] == '\t')) {
            i--;
        }
        return i;
    }

    /** Matches libass's {@code ass_strncasecmp(str, "[Fonts]", 7)} prefix check. */
    private static boolean isFontsSectionHeader(byte[] data, int start, int end) {
        return startsWithIgnoreCase(data, start, end, SECTION_FONTS_LOWER);
    }

    /**
     * Matches known ASS/SSA/Aegisub section headers by prefix (matching
     * libass's {@code process_line} state transitions) so random UUencoded
     * lines cannot accidentally terminate a font block.
     */
    private static boolean isOtherSectionHeader(byte[] data, int start, int end) {
        if (end - start < 8 || data[start] != '[') {
            return false;
        }
        for (byte[] known : KNOWN_OTHER_SECTIONS_LOWER) {
            if (startsWithIgnoreCase(data, start, end, known)) {
                return true;
            }
        }
        return false;
    }

    private static boolean startsWithExact(byte[] data, int start, int end, byte[] prefix) {
        if (end - start < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[start + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean startsWithIgnoreCase(byte[] data, int start, int end, byte[] lowerPrefix) {
        if (end - start < lowerPrefix.length) return false;
        for (int i = 0; i < lowerPrefix.length; i++) {
            int b = data[start + i] & 0xFF;
            if (b >= 'A' && b <= 'Z') {
                b = b + ('a' - 'A');
            }
            if (b != (lowerPrefix[i] & 0xFF)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Single-pass, zero-per-line-allocation streaming {@code [Fonts]} extractor
     * and stripper.
     *
     * <p>External ASS files with embedded CJK/stylized fonts can exceed 170 MiB
     * (~2.2M lines). Scanning line slices directly inside each incoming chunk
     * and batch-decoding 4-to-3 UUencoded groups into an unsynchronized raw
     * byte buffer avoids millions of {@code synchronized ByteArrayOutputStream}
     * calls and per-line array allocations, processing 170 MiB in a fraction of
     * a second while keeping peak JVM heap to the compact stripped script plus
     * one decoded font at a time.
     */
    static final class StreamingExtractor {
        private static final int INITIAL_STRIPPED_CAP = 32 * 1024;
        private static final int SINK_STAGE_CAP = 64 * 1024;
        private static final int INITIAL_LINE_CAP = 256;
        private static final int MAX_RETAINED_LINE_CAP = 1024 * 1024;
        private static final int MAX_SINGLE_LINE_BYTES = 16 * 1024 * 1024;
        private static final int INITIAL_FONT_CAP = 64 * 1024;
        private static final int LINEAR_FONT_GROWTH_THRESHOLD = 2 * 1024 * 1024;
        private static final int LINEAR_FONT_GROWTH_STEP = 2 * 1024 * 1024;

        private final FontConsumer consumer;
        private final int maxSingleFontBytes;
        private final long maxStrippedScriptBytes;
        private final OutputStream strippedSink;

        private byte[] strippedBuf;
        private int strippedLen = 0;
        private long strippedBytesWritten = 0L;

        private byte[] lineBuf = new byte[INITIAL_LINE_CAP];
        private int lineLen = 0;

        private byte[] decodedBuf = new byte[INITIAL_FONT_CAP];
        private int decodedLen = 0;

        private final byte[] carry = new byte[4];
        private int carryCount = 0;

        private boolean pendingCr = false;
        private boolean inFontsSection = false;
        private String currentFontName = null;
        private boolean currentFontOversized = false;
        private int decodedFontCount = 0;
        private int acceptedFontCount = 0;
        private int droppedFontCount = 0;
        private long decodedFontBytes = 0L;
        private boolean foundFontsSection = false;

        StreamingExtractor(
                FontConsumer consumer,
                int maxSingleFontBytes,
                long maxStrippedScriptBytes
        ) {
            this(consumer, maxSingleFontBytes, maxStrippedScriptBytes, null);
        }

        StreamingExtractor(
                FontConsumer consumer,
                int maxSingleFontBytes,
                long maxStrippedScriptBytes,
                OutputStream strippedSink
        ) {
            this.consumer = consumer;
            this.maxSingleFontBytes = Math.max(0, maxSingleFontBytes);
            this.maxStrippedScriptBytes = Math.max(0L, maxStrippedScriptBytes);
            this.strippedSink = strippedSink;
            this.strippedBuf = new byte[strippedSink != null ? SINK_STAGE_CAP : INITIAL_STRIPPED_CAP];
        }

        void feed(byte[] chunk, int offset, int length) throws IOException {
            if (chunk == null || length <= 0) return;
            int pos = Math.max(0, offset);
            int end = Math.min(chunk.length, pos + length);

            if (pendingCr && pos < end) {
                if (chunk[pos] == '\n') {
                    processLine(lineBuf, 0, lineLen, true, true);
                    resetLineBuf();
                    pendingCr = false;
                    pos++;
                } else {
                    processLine(lineBuf, 0, lineLen, true, false);
                    resetLineBuf();
                    pendingCr = false;
                }
            }

            while (pos < end) {
                int lineEnd = pos;
                while (lineEnd < end && chunk[lineEnd] != '\n' && chunk[lineEnd] != '\r') {
                    lineEnd++;
                }
                int segLen = lineEnd - pos;

                if (lineEnd == end) {
                    // Partial line at end of chunk: stash in lineBuf until next chunk or finish().
                    appendToLineBuf(chunk, pos, segLen);
                    return;
                }

                byte delim = chunk[lineEnd];
                if (delim == '\r') {
                    if (lineEnd + 1 < end) {
                        boolean hadLf = chunk[lineEnd + 1] == '\n';
                        dispatchLine(chunk, pos, segLen, true, hadLf);
                        pos = lineEnd + (hadLf ? 2 : 1);
                    } else {
                        // '\r' at exact end of chunk: wait for next chunk to check for '\n'.
                        appendToLineBuf(chunk, pos, segLen);
                        pendingCr = true;
                        return;
                    }
                } else {
                    // '\n'
                    dispatchLine(chunk, pos, segLen, false, true);
                    pos = lineEnd + 1;
                }
            }
        }

        byte[] finish() throws IOException {
            finishInternal();
            if (strippedSink != null) {
                flushStrippedSink();
                return new byte[0];
            }
            return Arrays.copyOf(strippedBuf, strippedLen);
        }

        long finishToSink() throws IOException {
            finishInternal();
            if (strippedSink != null) {
                flushStrippedSink();
            }
            return strippedBytesWritten;
        }

        private void finishInternal() throws IOException {
            if (pendingCr) {
                processLine(lineBuf, 0, lineLen, true, false);
                lineLen = 0;
                pendingCr = false;
            } else if (lineLen > 0) {
                processLine(lineBuf, 0, lineLen, false, false);
                lineLen = 0;
            }
            if (inFontsSection && currentFontName != null) {
                flushFont();
            }
            lineBuf = new byte[0];
            decodedBuf = new byte[0];
        }

        private void flushStrippedSink() throws IOException {
            if (strippedSink == null) return;
            if (strippedLen > 0) {
                strippedSink.write(strippedBuf, 0, strippedLen);
                strippedLen = 0;
            }
            strippedSink.flush();
        }

        boolean foundFontsSection() {
            return foundFontsSection;
        }

        int decodedFontCount() {
            return decodedFontCount;
        }

        int acceptedFontCount() {
            return acceptedFontCount;
        }

        long decodedFontBytes() {
            return decodedFontBytes;
        }

        long strippedBytesWritten() {
            return strippedBytesWritten;
        }

        private void dispatchLine(
                byte[] chunk,
                int segStart,
                int segLen,
                boolean hadCr,
                boolean hadLf
        ) throws IOException {
            if (lineLen == 0) {
                // Fast path: full line lies contiguously inside chunk[] -> zero copy!
                processLine(chunk, segStart, segLen, hadCr, hadLf);
            } else {
                appendToLineBuf(chunk, segStart, segLen);
                processLine(lineBuf, 0, lineLen, hadCr, hadLf);
                resetLineBuf();
            }
        }

        private void appendToLineBuf(byte[] src, int off, int len) throws IOException {
            if (len <= 0) return;
            long neededLong = (long) lineLen + len;
            if (neededLong > MAX_SINGLE_LINE_BYTES) {
                resetLineBuf();
                throw new IOException(
                        "ASS subtitle line exceeds " + MAX_SINGLE_LINE_BYTES + " byte limit"
                );
            }
            int needed = (int) neededLong;
            if (needed > lineBuf.length) {
                long grown = Math.min(
                        (long) MAX_SINGLE_LINE_BYTES,
                        Math.max((long) needed, (long) lineBuf.length * 2L)
                );
                lineBuf = Arrays.copyOf(lineBuf, (int) grown);
            }
            System.arraycopy(src, off, lineBuf, lineLen, len);
            lineLen = needed;
        }

        private void resetLineBuf() {
            lineLen = 0;
            if (lineBuf.length > MAX_RETAINED_LINE_CAP) {
                lineBuf = new byte[INITIAL_LINE_CAP];
            }
        }

        private void processLine(
                byte[] buf,
                int start,
                int len,
                boolean hadCr,
                boolean hadLf
        ) throws IOException {
            int end = start + len;

            // Fast hot-path for UUencoded font payload lines inside [Fonts]:
            // 99.9% of lines in a 170 MiB ASS file start with ASCII 33..96 (not '[', 'f', space, or BOM).
            if (inFontsSection && currentFontName != null && len > 0) {
                int first = buf[start] & 0xFF;
                if (first != '[' && first != 'f' && first != ' ' && first != '\t' && first != 0xEF) {
                    if (!currentFontOversized) {
                        int trimmedEnd = skipTrailingSpaces(buf, start, end);
                        feedEncodedSlice(buf, start, trimmedEnd);
                    }
                    return;
                }
            }

            int scanStart = skipUtf8Boms(buf, start, end);
            int trimmedStart = skipLeadingSpaces(buf, scanStart, end);
            int trimmedEnd = skipTrailingSpaces(buf, trimmedStart, end);

            if (isFontsSectionHeader(buf, trimmedStart, trimmedEnd)) {
                if (inFontsSection && currentFontName != null) {
                    flushFont();
                }
                foundFontsSection = true;
                inFontsSection = true;
                currentFontName = null;
                currentFontOversized = false;
                resetFontAccumulators();
                return;
            }

            if (inFontsSection) {
                if (isOtherSectionHeader(buf, trimmedStart, trimmedEnd)) {
                    if (currentFontName != null) {
                        flushFont();
                    }
                    inFontsSection = false;
                    currentFontName = null;
                    currentFontOversized = false;
                    resetFontAccumulators();
                    appendStrippedLine(buf, start, len, hadCr, hadLf);
                    return;
                }
                if (trimmedStart >= trimmedEnd) {
                    return;
                }
                if (startsWithExact(buf, trimmedStart, trimmedEnd, FONTNAME_PREFIX)) {
                    if (currentFontName != null) {
                        flushFont();
                    }
                    int nameStart = skipLeadingSpaces(
                            buf,
                            trimmedStart + FONTNAME_PREFIX.length,
                            trimmedEnd
                    );
                    currentFontName = nameStart < trimmedEnd
                            ? new String(buf, nameStart, trimmedEnd - nameStart, StandardCharsets.UTF_8)
                            : null;
                    currentFontOversized = false;
                    resetFontAccumulators();
                } else if (currentFontName != null && !currentFontOversized) {
                    feedEncodedSlice(buf, trimmedStart, trimmedEnd);
                }
                return;
            }

            appendStrippedLine(buf, start, len, hadCr, hadLf);
        }

        private void appendStrippedLine(
                byte[] buf,
                int start,
                int len,
                boolean hadCr,
                boolean hadLf
        ) throws IOException {
            int extra = (hadCr ? 1 : 0) + (hadLf ? 1 : 0);
            long lineBytes = (long) len + extra;
            long nextSize = strippedBytesWritten + lineBytes;
            if (maxStrippedScriptBytes > 0L && nextSize > maxStrippedScriptBytes) {
                throw new IOException(
                        "Stripped ASS subtitle script exceeds " + maxStrippedScriptBytes + " byte limit"
                );
            }
            if (strippedSink != null) {
                if (strippedLen + lineBytes > strippedBuf.length) {
                    if (strippedLen > 0) {
                        strippedSink.write(strippedBuf, 0, strippedLen);
                        strippedLen = 0;
                    }
                    if (lineBytes > strippedBuf.length) {
                        if (len > 0) {
                            strippedSink.write(buf, start, len);
                        }
                        if (hadCr) strippedBuf[strippedLen++] = '\r';
                        if (hadLf) strippedBuf[strippedLen++] = '\n';
                        strippedBytesWritten = nextSize;
                        return;
                    }
                }
                if (len > 0) {
                    System.arraycopy(buf, start, strippedBuf, strippedLen, len);
                    strippedLen += len;
                }
                if (hadCr) strippedBuf[strippedLen++] = '\r';
                if (hadLf) strippedBuf[strippedLen++] = '\n';
                strippedBytesWritten = nextSize;
                return;
            }

            int needed = (int) nextSize;
            if (needed > strippedBuf.length) {
                long grown = Math.max((long) needed, (long) strippedBuf.length * 2L);
                if (maxStrippedScriptBytes > 0L) {
                    grown = Math.min(grown, maxStrippedScriptBytes);
                }
                strippedBuf = Arrays.copyOf(strippedBuf, (int) grown);
            }
            if (len > 0) {
                System.arraycopy(buf, start, strippedBuf, strippedLen, len);
                strippedLen += len;
            }
            if (hadCr) strippedBuf[strippedLen++] = '\r';
            if (hadLf) strippedBuf[strippedLen++] = '\n';
            strippedBytesWritten = nextSize;
        }

        private void feedEncodedSlice(byte[] line, int start, int end) {
            int i = start;
            int totalChars = carryCount + (end - start);
            int groupsToEmit = totalChars / 4;
            if (groupsToEmit > 0) {
                int outBytes = groupsToEmit * 3;
                if ((long) decodedLen + outBytes > maxSingleFontBytes) {
                    currentFontOversized = true;
                    resetFontAccumulators();
                    return;
                }
                ensureDecodedCapacity(decodedLen + outBytes);
            }

            // Finish any partial 4-char group carried over from previous line.
            if (carryCount > 0) {
                while (carryCount < 4 && i < end) {
                    carry[carryCount++] = line[i++];
                }
                if (carryCount == 4) {
                    int v0 = ((carry[0] & 0xFF) - 33) & 0x3F;
                    int v1 = ((carry[1] & 0xFF) - 33) & 0x3F;
                    int v2 = ((carry[2] & 0xFF) - 33) & 0x3F;
                    int v3 = ((carry[3] & 0xFF) - 33) & 0x3F;
                    int value = (v0 << 18) | (v1 << 12) | (v2 << 6) | v3;
                    byte[] out = decodedBuf;
                    int d = decodedLen;
                    out[d] = (byte) (value >>> 16);
                    out[d + 1] = (byte) (value >>> 8);
                    out[d + 2] = (byte) value;
                    decodedLen = d + 3;
                    carryCount = 0;
                }
            }

            // Tight inner loop: batch-decode all full 4-char groups directly into decodedBuf.
            byte[] out = decodedBuf;
            int d = decodedLen;
            int limit = end - 3;
            while (i < limit) {
                int v0 = ((line[i] & 0xFF) - 33) & 0x3F;
                int v1 = ((line[i + 1] & 0xFF) - 33) & 0x3F;
                int v2 = ((line[i + 2] & 0xFF) - 33) & 0x3F;
                int v3 = ((line[i + 3] & 0xFF) - 33) & 0x3F;
                i += 4;
                int value = (v0 << 18) | (v1 << 12) | (v2 << 6) | v3;
                out[d] = (byte) (value >>> 16);
                out[d + 1] = (byte) (value >>> 8);
                out[d + 2] = (byte) value;
                d += 3;
            }
            decodedLen = d;

            while (i < end) {
                carry[carryCount++] = line[i++];
            }
        }

        private void ensureDecodedCapacity(int needed) {
            if (needed <= decodedBuf.length) return;
            long grown;
            if (decodedBuf.length < LINEAR_FONT_GROWTH_THRESHOLD) {
                grown = Math.max((long) needed, (long) decodedBuf.length * 2L);
            } else {
                grown = Math.max((long) needed, (long) decodedBuf.length + LINEAR_FONT_GROWTH_STEP);
            }
            grown = Math.min(grown, maxSingleFontBytes);
            decodedBuf = Arrays.copyOf(decodedBuf, (int) grown);
        }

        int droppedFontCount() {
            return droppedFontCount;
        }

        private void flushFont() {
            if (currentFontName == null || currentFontName.isEmpty()) {
                resetFontAccumulators();
                return;
            }
            if (currentFontOversized) {
                droppedFontCount++;
                resetFontAccumulators();
                return;
            }
            if (carryCount == 1) {
                // Invalid remainder (size % 4 == 1), matching libass decode_font.
                droppedFontCount++;
                resetFontAccumulators();
                return;
            }
            if (carryCount == 2) {
                if (decodedLen + 1 > maxSingleFontBytes) {
                    droppedFontCount++;
                    resetFontAccumulators();
                    return;
                }
                ensureDecodedCapacity(decodedLen + 1);
                int v0 = ((carry[0] & 0xFF) - 33) & 0x3F;
                int v1 = ((carry[1] & 0xFF) - 33) & 0x3F;
                int value = (v0 << 18) | (v1 << 12);
                decodedBuf[decodedLen++] = (byte) (value >>> 16);
            } else if (carryCount == 3) {
                if (decodedLen + 2 > maxSingleFontBytes) {
                    droppedFontCount++;
                    resetFontAccumulators();
                    return;
                }
                ensureDecodedCapacity(decodedLen + 2);
                int v0 = ((carry[0] & 0xFF) - 33) & 0x3F;
                int v1 = ((carry[1] & 0xFF) - 33) & 0x3F;
                int v2 = ((carry[2] & 0xFF) - 33) & 0x3F;
                int value = (v0 << 18) | (v1 << 12) | (v2 << 6);
                decodedBuf[decodedLen++] = (byte) (value >>> 16);
                decodedBuf[decodedLen++] = (byte) (value >>> 8);
            }
            if (decodedLen == 0 || decodedLen > maxSingleFontBytes) {
                if (decodedLen > maxSingleFontBytes) {
                    droppedFontCount++;
                }
                resetFontAccumulators();
                return;
            }
            byte[] decoded;
            if (decodedLen == decodedBuf.length) {
                decoded = decodedBuf;
                decodedBuf = new byte[INITIAL_FONT_CAP];
                decodedLen = 0;
                carryCount = 0;
            } else {
                decoded = Arrays.copyOf(decodedBuf, decodedLen);
                resetFontAccumulators();
            }
            decodedFontCount++;
            decodedFontBytes += decoded.length;
            if (consumer != null && consumer.accept(currentFontName, decoded)) {
                acceptedFontCount++;
            }
        }

        private void resetFontAccumulators() {
            if (decodedBuf.length > 512 * 1024) {
                decodedBuf = new byte[INITIAL_FONT_CAP];
            }
            decodedLen = 0;
            carryCount = 0;
        }
    }
}

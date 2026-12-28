package org.siloserver.silo.libass;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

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
     * Single-pass streaming {@code [Fonts]} extractor and stripper.
     *
     * <p>External ASS files with embedded CJK/stylized fonts routinely exceed
     * 100 MiB on the wire while the actual script text is under 2 MiB. Feeding
     * network chunks through this stripper decodes each font directly into its
     * raw bytes one font at a time (never buffering the full encoded file in
     * JVM heap) and emits only the stripped script bytes for Media3 and
     * replay caching.
     */
    static final class StreamingExtractor {
        private final FontConsumer consumer;
        private final int maxSingleFontBytes;
        private final long maxStrippedScriptBytes;

        private final ByteArrayOutputStream strippedOut = new ByteArrayOutputStream(16 * 1024);
        private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
        private ByteArrayOutputStream decodedFontBuf = new ByteArrayOutputStream();
        private final byte[] carry = new byte[4];
        private int carryCount = 0;

        private boolean pendingCr = false;
        private boolean inFontsSection = false;
        private String currentFontName = null;
        private boolean currentFontOversized = false;
        private int decodedFontCount = 0;
        private int acceptedFontCount = 0;
        private boolean foundFontsSection = false;

        StreamingExtractor(
                FontConsumer consumer,
                int maxSingleFontBytes,
                long maxStrippedScriptBytes
        ) {
            this.consumer = consumer;
            this.maxSingleFontBytes = Math.max(0, maxSingleFontBytes);
            this.maxStrippedScriptBytes = Math.max(0L, maxStrippedScriptBytes);
        }

        void feed(byte[] chunk, int offset, int length) throws IOException {
            if (chunk == null || length <= 0) return;
            int end = Math.min(chunk.length, offset + length);
            for (int i = Math.max(0, offset); i < end; i++) {
                byte b = chunk[i];
                if (pendingCr) {
                    if (b == '\n') {
                        processLine(true, true);
                        pendingCr = false;
                        continue;
                    } else {
                        processLine(true, false);
                        pendingCr = false;
                    }
                }
                if (b == '\r') {
                    pendingCr = true;
                } else if (b == '\n') {
                    processLine(false, true);
                } else {
                    lineBuf.write(b);
                }
            }
        }

        byte[] finish() throws IOException {
            if (pendingCr) {
                processLine(true, false);
                pendingCr = false;
            } else if (lineBuf.size() > 0) {
                processLine(false, false);
            }
            if (inFontsSection && currentFontName != null) {
                flushFont();
            }
            return strippedOut.toByteArray();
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

        private void processLine(boolean hadCr, boolean hadLf) throws IOException {
            byte[] line = lineBuf.toByteArray();
            lineBuf.reset();
            int lineLen = line.length;
            int scanStart = skipUtf8Boms(line, 0, lineLen);
            int trimmedStart = skipLeadingSpaces(line, scanStart, lineLen);
            int trimmedEnd = skipTrailingSpaces(line, trimmedStart, lineLen);

            if (isFontsSectionHeader(line, trimmedStart, trimmedEnd)) {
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
                if (isOtherSectionHeader(line, trimmedStart, trimmedEnd)) {
                    if (currentFontName != null) {
                        flushFont();
                    }
                    inFontsSection = false;
                    currentFontName = null;
                    currentFontOversized = false;
                    resetFontAccumulators();
                    appendStrippedLine(line, hadCr, hadLf);
                    return;
                }
                if (trimmedStart >= trimmedEnd) {
                    return;
                }
                if (startsWithExact(line, trimmedStart, trimmedEnd, FONTNAME_PREFIX)) {
                    if (currentFontName != null) {
                        flushFont();
                    }
                    int nameStart = skipLeadingSpaces(
                            line,
                            trimmedStart + FONTNAME_PREFIX.length,
                            trimmedEnd
                    );
                    currentFontName = nameStart < trimmedEnd
                            ? new String(line, nameStart, trimmedEnd - nameStart, StandardCharsets.UTF_8)
                            : null;
                    currentFontOversized = false;
                    resetFontAccumulators();
                } else if (currentFontName != null && !currentFontOversized) {
                    feedEncodedSlice(line, trimmedStart, trimmedEnd);
                }
                return;
            }

            appendStrippedLine(line, hadCr, hadLf);
        }

        private void appendStrippedLine(byte[] line, boolean hadCr, boolean hadLf) throws IOException {
            int extra = (hadCr ? 1 : 0) + (hadLf ? 1 : 0);
            long nextSize = (long) strippedOut.size() + line.length + extra;
            if (maxStrippedScriptBytes > 0L && nextSize > maxStrippedScriptBytes) {
                throw new IOException(
                        "Stripped ASS subtitle script exceeds " + maxStrippedScriptBytes + " byte limit"
                );
            }
            if (line.length > 0) {
                strippedOut.write(line, 0, line.length);
            }
            if (hadCr) strippedOut.write('\r');
            if (hadLf) strippedOut.write('\n');
        }

        private void feedEncodedSlice(byte[] line, int start, int end) {
            for (int i = start; i < end; i++) {
                carry[carryCount++] = line[i];
                if (carryCount == 4) {
                    if (decodedFontBuf.size() + 3 > maxSingleFontBytes) {
                        currentFontOversized = true;
                        resetFontAccumulators();
                        return;
                    }
                    int v0 = ((carry[0] & 0xFF) - 33) & 0x3F;
                    int v1 = ((carry[1] & 0xFF) - 33) & 0x3F;
                    int v2 = ((carry[2] & 0xFF) - 33) & 0x3F;
                    int v3 = ((carry[3] & 0xFF) - 33) & 0x3F;
                    int value = (v0 << 18) | (v1 << 12) | (v2 << 6) | v3;
                    decodedFontBuf.write((value >>> 16) & 0xFF);
                    decodedFontBuf.write((value >>> 8) & 0xFF);
                    decodedFontBuf.write(value & 0xFF);
                    carryCount = 0;
                }
            }
        }

        private void flushFont() {
            if (currentFontOversized || currentFontName == null || currentFontName.isEmpty()) {
                resetFontAccumulators();
                return;
            }
            if (carryCount == 1) {
                // Invalid remainder (size % 4 == 1), matching libass decode_font.
                resetFontAccumulators();
                return;
            }
            if (carryCount == 2) {
                if (decodedFontBuf.size() + 1 > maxSingleFontBytes) {
                    resetFontAccumulators();
                    return;
                }
                int v0 = ((carry[0] & 0xFF) - 33) & 0x3F;
                int v1 = ((carry[1] & 0xFF) - 33) & 0x3F;
                int value = (v0 << 18) | (v1 << 12);
                decodedFontBuf.write((value >>> 16) & 0xFF);
            } else if (carryCount == 3) {
                if (decodedFontBuf.size() + 2 > maxSingleFontBytes) {
                    resetFontAccumulators();
                    return;
                }
                int v0 = ((carry[0] & 0xFF) - 33) & 0x3F;
                int v1 = ((carry[1] & 0xFF) - 33) & 0x3F;
                int v2 = ((carry[2] & 0xFF) - 33) & 0x3F;
                int value = (v0 << 18) | (v1 << 12) | (v2 << 6);
                decodedFontBuf.write((value >>> 16) & 0xFF);
                decodedFontBuf.write((value >>> 8) & 0xFF);
            }
            byte[] decoded = decodedFontBuf.toByteArray();
            // Release large backing buffer immediately so heap stays bounded between fonts.
            decodedFontBuf = new ByteArrayOutputStream();
            carryCount = 0;
            if (decoded.length == 0 || decoded.length > maxSingleFontBytes) {
                return;
            }
            decodedFontCount++;
            if (consumer != null && consumer.accept(currentFontName, decoded)) {
                acceptedFontCount++;
            }
        }

        private void resetFontAccumulators() {
            if (decodedFontBuf.size() > 64 * 1024) {
                decodedFontBuf = new ByteArrayOutputStream();
            } else {
                decodedFontBuf.reset();
            }
            carryCount = 0;
        }
    }
}

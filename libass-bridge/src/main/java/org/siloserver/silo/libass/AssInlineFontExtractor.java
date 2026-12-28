package org.siloserver.silo.libass;

import java.io.ByteArrayOutputStream;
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
        pos = skipUtf8Bom(data, pos, end);
        while (pos < end) {
            int lineEnd = findLineEnd(data, pos, end);
            int trimmedStart = skipLeadingSpaces(data, pos, lineEnd);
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
        boolean firstLine = true;
        while (pos < end) {
            int lineStart = pos;
            int lineEnd = findLineEnd(data, pos, end);
            int nextPos = advancePastLineBreak(data, lineEnd, end);

            int scanStart = firstLine ? skipUtf8Bom(data, lineStart, lineEnd) : lineStart;
            firstLine = false;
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

    private static int skipUtf8Bom(byte[] data, int pos, int end) {
        if (pos + 3 <= end
                && (data[pos] & 0xFF) == 0xEF
                && (data[pos + 1] & 0xFF) == 0xBB
                && (data[pos + 2] & 0xFF) == 0xBF) {
            return pos + 3;
        }
        return pos;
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

    private static boolean isFontsSectionHeader(byte[] data, int start, int end) {
        if (!startsWithIgnoreCase(data, start, end, SECTION_FONTS_LOWER)) {
            return false;
        }
        int after = skipLeadingSpaces(data, start + SECTION_FONTS_LOWER.length, end);
        return after == end;
    }

    private static boolean isOtherSectionHeader(byte[] data, int start, int end) {
        if (end - start < 3 || data[start] != '[' || data[end - 1] != ']') {
            return false;
        }
        for (byte[] known : KNOWN_OTHER_SECTIONS_LOWER) {
            if (end - start == known.length && startsWithIgnoreCase(data, start, end, known)) {
                return true;
            }
        }
        // Any custom section header like [V4++ Styles] or [Custom Section] contains
        // at least one lowercase letter or space, neither of which can appear in
        // a valid ASS UUencoded font data line (ASCII 33..96).
        for (int i = start + 1; i < end - 1; i++) {
            int b = data[i] & 0xFF;
            if (b == ' ' || (b >= 'a' && b <= 'z')) {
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
}

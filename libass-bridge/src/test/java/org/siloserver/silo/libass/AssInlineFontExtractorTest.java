package org.siloserver.silo.libass;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class AssInlineFontExtractorTest {

    /** Encodes raw bytes using the SSA v4+ / ASS 6-bit offset-33 format. */
    private static String uuencodeAss(byte[] raw, int wrapColumns) {
        StringBuilder out = new StringBuilder();
        int col = 0;
        int i = 0;
        while (i + 3 <= raw.length) {
            int v = ((raw[i] & 0xFF) << 16)
                    | ((raw[i + 1] & 0xFF) << 8)
                    | (raw[i + 2] & 0xFF);
            i += 3;
            col = appendChar(out, (char) (((v >>> 18) & 0x3F) + 33), col, wrapColumns);
            col = appendChar(out, (char) (((v >>> 12) & 0x3F) + 33), col, wrapColumns);
            col = appendChar(out, (char) (((v >>> 6) & 0x3F) + 33), col, wrapColumns);
            col = appendChar(out, (char) ((v & 0x3F) + 33), col, wrapColumns);
        }
        int rem = raw.length - i;
        if (rem == 1) {
            int v = (raw[i] & 0xFF) << 16;
            col = appendChar(out, (char) (((v >>> 18) & 0x3F) + 33), col, wrapColumns);
            appendChar(out, (char) (((v >>> 12) & 0x3F) + 33), col, wrapColumns);
        } else if (rem == 2) {
            int v = ((raw[i] & 0xFF) << 16) | ((raw[i + 1] & 0xFF) << 8);
            col = appendChar(out, (char) (((v >>> 18) & 0x3F) + 33), col, wrapColumns);
            col = appendChar(out, (char) (((v >>> 12) & 0x3F) + 33), col, wrapColumns);
            appendChar(out, (char) (((v >>> 6) & 0x3F) + 33), col, wrapColumns);
        }
        return out.toString();
    }

    private static int appendChar(StringBuilder out, char ch, int col, int wrapColumns) {
        out.append(ch);
        col++;
        if (wrapColumns > 0 && col >= wrapColumns) {
            out.append("\r\n");
            return 0;
        }
        return col;
    }

    @Test
    public void roundTripsAllLengthsIncludingPartialFinalGroupsAndSpecialChars() {
        // Specifically include bytes that encode to ';' (value 26 -> 0x68..), '[' (58), ']' (60), '!' (0), '`' (63).
        byte[] sample1 = new byte[] {(byte) 0x68}; // rem=1 -> 2 encoded chars, starts with ';'
        byte[] sample2 = new byte[] {(byte) 0xE8, (byte) 0xF0}; // rem=2 -> 3 encoded chars, starts with '['
        byte[] sample3 = new byte[256];
        for (int i = 0; i < sample3.length; i++) {
            sample3[i] = (byte) i;
        }

        for (byte[] sample : new byte[][] {sample1, sample2, sample3}) {
            String encoded = uuencodeAss(sample, 0);
            byte[] encodedBytes = encoded.getBytes(StandardCharsets.US_ASCII);
            byte[] decoded = AssInlineFontExtractor.decodeUuencodedFont(encodedBytes, encodedBytes.length);
            assertArrayEquals(sample, decoded);
        }

        // Invalid length (mod 4 == 1) returns null without throwing.
        byte[] bad = "ABCDE".getBytes(StandardCharsets.US_ASCII);
        assertNull(AssInlineFontExtractor.decodeUuencodedFont(bad, bad.length));
    }

    @Test
    public void extractsMultipleFontsIncludingSemicolonAndBracketLinesAndPreservesSurroundingSections() {
        byte[] fontA = new byte[121]; // rem=1
        byte[] fontB = new byte[122]; // rem=2
        // Force first byte of fontA to encode to ';' (26 << 2 = 104 = 0x68)
        fontA[0] = 0x68;
        for (int i = 1; i < fontA.length; i++) fontA[i] = (byte) (i * 7 + 3);
        // Force first byte of fontB to encode to '[' (58 << 2 = 232 = 0xE8)
        fontB[0] = (byte) 0xE8;
        for (int i = 1; i < fontB.length; i++) fontB[i] = (byte) (255 - i);

        String script = "\uFEFF[Script Info]\r\n"
                + "Title: Embedded Font Test\r\n"
                + "\r\n"
                + "[Fonts]\r\n"
                + "fontname: CustomTitle_0.ttf\r\n"
                + uuencodeAss(fontA, 80) + "\r\n"
                + "fontname: DialogueSans_B0.otf\r\n"
                + uuencodeAss(fontB, 80) + "\r\n"
                + "[Events]\r\n"
                + "Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,Hello\r\n";
        byte[] bytes = script.getBytes(StandardCharsets.UTF_8);

        assertTrue(AssInlineFontExtractor.containsFontsSection(bytes, 0, bytes.length));

        List<String> names = new ArrayList<>();
        List<byte[]> payloads = new ArrayList<>();
        AssInlineFontExtractor.Result result = AssInlineFontExtractor.extract(
                bytes,
                0,
                bytes.length,
                (name, data) -> {
                    names.add(name);
                    payloads.add(data);
                    return true;
                },
                AssFontSession.MAX_SINGLE_FONT_BYTES
        );

        assertTrue(result.foundFontsSection);
        assertEquals(2, result.decodedFontCount);
        assertEquals(2, result.acceptedFontCount);
        assertEquals("CustomTitle_0.ttf", names.get(0));
        assertEquals("DialogueSans_B0.otf", names.get(1));
        assertArrayEquals(fontA, payloads.get(0));
        assertArrayEquals(fontB, payloads.get(1));

        assertNotNull(result.strippedScript);
        String stripped = new String(result.strippedScript, StandardCharsets.UTF_8);
        assertTrue(stripped.contains("[Script Info]"));
        assertTrue(stripped.contains("[Events]"));
        assertTrue(stripped.contains("Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,Hello"));
        assertFalse(stripped.contains("[Fonts]"));
        assertFalse(stripped.contains("fontname:"));
    }

    @Test
    public void scriptWithoutFontsSectionReturnsNoneWithoutCopying() {
        byte[] script = ("[Script Info]\nPlayResX: 1920\n[Events]\nDialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,Hi\n")
                .getBytes(StandardCharsets.UTF_8);
        assertFalse(AssInlineFontExtractor.containsFontsSection(script, 0, script.length));
        AssInlineFontExtractor.Result result = AssInlineFontExtractor.extract(
                script, 0, script.length, (n, d) -> true, AssFontSession.MAX_SINGLE_FONT_BYTES
        );
        assertFalse(result.foundFontsSection);
        assertNull(result.strippedScript);
    }

    @Test
    public void enforcesSingleFontByteCapAndStripsOversizedFontBlock() {
        byte[] smallFont = new byte[] {1, 2, 3, 4, 5, 6};
        byte[] hugeFont = new byte[64];
        for (int i = 0; i < hugeFont.length; i++) hugeFont[i] = (byte) i;

        String script = "[Script Info]\n[Fonts]\n"
                + "fontname: huge.ttf\n" + uuencodeAss(hugeFont, 80) + "\n"
                + "fontname: small.ttf\n" + uuencodeAss(smallFont, 80) + "\n"
                + "[Events]\n";
        byte[] bytes = script.getBytes(StandardCharsets.UTF_8);

        List<String> names = new ArrayList<>();
        List<byte[]> payloads = new ArrayList<>();
        AssInlineFontExtractor.Result result = AssInlineFontExtractor.extract(
                bytes,
                0,
                bytes.length,
                (name, data) -> {
                    names.add(name);
                    payloads.add(data);
                    return true;
                },
                /* maxSingleFontBytes= */ 16
        );

        assertTrue(result.foundFontsSection);
        assertEquals(1, result.decodedFontCount);
        assertEquals(1, names.size());
        assertEquals("small.ttf", names.get(0));
        assertArrayEquals(smallFont, payloads.get(0));
        assertFalse(new String(result.strippedScript, StandardCharsets.UTF_8).contains("[Fonts]"));
    }

    @Test
    public void handlesUtf8BomOnLaterLineAndTrailingTextOnFontsHeader() {
        byte[] font = new byte[] {42, 43, 44, 45};
        String script = "[Script Info]\nTitle: BOM Later\n"
                + "\uFEFF[Fonts] ; embedded\n"
                + "fontname: bom.ttf\n"
                + uuencodeAss(font, 80) + "\n"
                + "[Events]\nDialogue: 0,0:00:00.00,0:00:01.00,Default,,0,0,0,,Ok\n";
        byte[] bytes = script.getBytes(StandardCharsets.UTF_8);

        assertTrue(AssInlineFontExtractor.containsFontsSection(bytes, 0, bytes.length));
        List<String> names = new ArrayList<>();
        List<byte[]> payloads = new ArrayList<>();
        AssInlineFontExtractor.Result result = AssInlineFontExtractor.extract(
                bytes,
                0,
                bytes.length,
                (name, data) -> {
                    names.add(name);
                    payloads.add(data);
                    return true;
                },
                AssFontSession.MAX_SINGLE_FONT_BYTES
        );
        assertTrue(result.foundFontsSection);
        assertEquals(1, names.size());
        assertEquals("bom.ttf", names.get(0));
        assertArrayEquals(font, payloads.get(0));
        String stripped = new String(result.strippedScript, StandardCharsets.UTF_8);
        assertTrue(stripped.contains("[Events]"));
        assertFalse(stripped.contains("[Fonts]"));
    }

    @Test
    public void streamingExtractorMatchesBatchAcrossArbitraryChunkSplitsAndEnforcesScriptCap() throws Exception {
        byte[] font1 = new byte[125]; // rem=2
        byte[] font2 = new byte[121]; // rem=1
        font1[0] = 0x68; // encodes starting with ';'
        font2[0] = (byte) 0xE8; // encodes starting with '['
        for (int i = 1; i < font1.length; i++) font1[i] = (byte) (i * 11 + 5);
        for (int i = 1; i < font2.length; i++) font2[i] = (byte) (i * 17 + 9);

        String script = "\uFEFF[Script Info]\r\nTitle: Big External ASS\r\n"
                + "[Fonts]\r\n"
                + "fontname: CJKMain_0.otf\r\n"
                + uuencodeAss(font1, 80) + "\r\n"
                + "fontname: Signs_B0.ttf\r\n"
                + uuencodeAss(font2, 80) + "\r\n"
                + "[Events]\r\n"
                + "Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,Line 1\r\n";
        byte[] raw = script.getBytes(StandardCharsets.UTF_8);

        List<String> names = new ArrayList<>();
        List<byte[]> payloads = new ArrayList<>();
        AssInlineFontExtractor.StreamingExtractor streamer =
                new AssInlineFontExtractor.StreamingExtractor(
                        (name, data) -> {
                            names.add(name);
                            payloads.add(data);
                            return true;
                        },
                        AssFontSession.MAX_SINGLE_FONT_BYTES,
                        1024L * 1024L
                );

        // Feed in adversarial 7-byte chunks splitting across CRLF, BOM, fontname:, and 4-char groups.
        for (int pos = 0; pos < raw.length; pos += 7) {
            int len = Math.min(7, raw.length - pos);
            streamer.feed(raw, pos, len);
        }
        byte[] strippedBytes = streamer.finish();

        assertTrue(streamer.foundFontsSection());
        assertEquals(2, streamer.decodedFontCount());
        assertEquals(2, streamer.acceptedFontCount());
        assertEquals("CJKMain_0.otf", names.get(0));
        assertEquals("Signs_B0.ttf", names.get(1));
        assertArrayEquals(font1, payloads.get(0));
        assertArrayEquals(font2, payloads.get(1));

        String stripped = new String(strippedBytes, StandardCharsets.UTF_8);
        assertTrue(stripped.contains("[Script Info]"));
        assertTrue(stripped.contains("Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,Line 1"));
        assertFalse(stripped.contains("[Fonts]"));
        assertFalse(stripped.contains("fontname:"));
    }

    @Test
    public void streamingExtractorSinkModeHandlesLargeStrippedLinesAndExactFontBytes() throws Exception {
        byte[] font = new byte[4096];
        for (int i = 0; i < font.length; i++) {
            font[i] = (byte) (i * 31 + 7);
        }
        StringBuilder hugeDrawing = new StringBuilder();
        hugeDrawing.append("Dialogue: 0,0:00:01.00,0:00:02.00,Sign,,0,0,0,,{\\p1}");
        for (int i = 0; i < 8000; i++) {
            hugeDrawing.append("m 0 0 l 10 10 ");
        }
        String script = "[Script Info]\r\n"
                + "[Fonts]\r\n"
                + "fontname: Large_0.ttf\r\n"
                + uuencodeAss(font, 80) + "\r\n"
                + "[Events]\r\n"
                + hugeDrawing + "\r\n";
        byte[] raw = script.getBytes(StandardCharsets.UTF_8);

        java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
        List<byte[]> decodedFonts = new ArrayList<>();
        AssInlineFontExtractor.StreamingExtractor streamer =
                new AssInlineFontExtractor.StreamingExtractor(
                        (name, data) -> {
                            decodedFonts.add(data);
                            return true;
                        },
                        AssFontSession.MAX_SINGLE_FONT_BYTES,
                        10L * 1024L * 1024L,
                        sink
                );

        for (int pos = 0; pos < raw.length; pos += 4096) {
            streamer.feed(raw, pos, Math.min(4096, raw.length - pos));
        }
        long written = streamer.finishToSink();

        assertEquals(sink.size(), written);
        assertEquals(1, streamer.decodedFontCount());
        assertEquals(font.length, streamer.decodedFontBytes());
        assertArrayEquals(font, decodedFonts.get(0));
        String stripped = new String(sink.toByteArray(), StandardCharsets.UTF_8);
        assertTrue(stripped.contains("[Events]"));
        assertTrue(stripped.contains(hugeDrawing.toString()));
        assertFalse(stripped.contains("[Fonts]"));
    }
}

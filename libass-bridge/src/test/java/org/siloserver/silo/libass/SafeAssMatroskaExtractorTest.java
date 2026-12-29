package org.siloserver.silo.libass;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.media3.common.ParserException;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DiscardingTrackOutput;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;

import org.junit.Test;

import io.github.peerless2012.ass.media.AssHandler;
import io.github.peerless2012.ass.media.AssHandlerConfig;
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor;
import io.github.peerless2012.ass.media.type.AssRenderType;

@UnstableApi
public final class SafeAssMatroskaExtractorTest {

    private static final class RecordingSink implements AssFontSession.NativeSink {
        final List<String> names = new ArrayList<>();
        final List<byte[]> payloads = new ArrayList<>();

        @Override
        public void addFont(String name, byte[] data) {
            names.add(name);
            payloads.add(data);
        }

        @Override
        public boolean isNativeAssInitialized() {
            return false;
        }

        @Override
        public void clearNativeFonts() {
        }

        @Override
        public void release() {
        }
    }

    private static final class FakeExtractorInput implements ExtractorInput {
        private final byte[] bytes;
        private int position = 0;
        private int peekPosition = 0;
        int readFullyCalls = 0;
        int skipFullyCalls = 0;
        IOException failReadWith = null;
        IOException failSkipWith = null;

        FakeExtractorInput(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean readFully(byte[] target, int offset, int length, boolean allowEndOfInput)
                throws IOException {
            readFully(target, offset, length);
            return true;
        }

        @Override
        public void readFully(byte[] target, int offset, int length) throws IOException {
            readFullyCalls += 1;
            if (failReadWith != null) throw failReadWith;
            if (position + length > bytes.length) throw new EOFException();
            System.arraycopy(bytes, position, target, offset, length);
            position += length;
        }

        @Override
        public int skip(int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean skipFully(int length, boolean allowEndOfInput) throws IOException {
            skipFully(length);
            return true;
        }

        @Override
        public void skipFully(int length) throws IOException {
            skipFullyCalls += 1;
            if (failSkipWith != null) throw failSkipWith;
            if (length < 0) throw new IllegalArgumentException("negative skip: " + length);
            position += length;
        }

        @Override
        public int peek(byte[] target, int offset, int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean peekFully(byte[] target, int offset, int length, boolean allowEndOfInput) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void peekFully(byte[] target, int offset, int length) throws IOException {
            if (failReadWith != null) throw failReadWith;
            if (peekPosition + length > bytes.length) throw new EOFException();
            System.arraycopy(bytes, peekPosition, target, offset, length);
            peekPosition += length;
        }

        @Override
        public boolean advancePeekPosition(int length, boolean allowEndOfInput) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void advancePeekPosition(int length) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void resetPeekPosition() {
            peekPosition = position;
        }

        @Override
        public long getPeekPosition() {
            return peekPosition;
        }

        @Override
        public long getPosition() {
            return position;
        }

        @Override
        public long getLength() {
            return bytes.length;
        }

        @Override
        public <E extends Throwable> void setRetryPosition(long position, E e) throws E {
            throw e;
        }
    }

    private SafeAssMatroskaExtractor newExtractor(AssFontSession session, long generation) {
        AssHandler lazyHandler = new AssHandler(
                AssRenderType.OVERLAY_CANVAS,
                new AssHandlerConfig()
        );
        return new SafeAssMatroskaExtractor(
                new DefaultSubtitleParserFactory(),
                lazyHandler,
                session,
                generation,
                0
        );
    }

    @Test
    public void reorderedFileDataBeforeMetadataLoadsFontWithoutCrash() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());
        byte[] fontBytes = "OTF-REORDERED".getBytes(StandardCharsets.UTF_8);
        FakeExtractorInput input = new FakeExtractorInput(fontBytes);

        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, fontBytes.length, input);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/otf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "Reordered.otf");
        assertEquals(0, sink.names.size());
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        assertEquals(1, sink.names.size());
        assertEquals("Reordered.otf", sink.names.get(0));
        assertArrayEquals(fontBytes, sink.payloads.get(0));
    }

    @Test
    public void reorderedCoverImageAndMissingMetadataDoNotCrashOrAddFont() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());

        // Case 1: FileData before image/jpeg MIME.
        byte[] coverBytes = "JPEGDATA".getBytes(StandardCharsets.UTF_8);
        FakeExtractorInput coverInput = new FakeExtractorInput(coverBytes);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, coverBytes.length, coverInput);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "cover.jpg");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "image/jpeg");
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        // Case 2: Missing FileName and FileMimeType entirely.
        FakeExtractorInput incompleteInput = new FakeExtractorInput(coverBytes);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, coverBytes.length, incompleteInput);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        // Case 3: Stray FileData outside AttachedFile.
        FakeExtractorInput strayInput = new FakeExtractorInput(coverBytes);
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, coverBytes.length, strayInput);

        assertEquals(0, sink.names.size());
        assertEquals(0, strayInput.readFullyCalls);
        assertEquals(1, strayInput.skipFullyCalls);
    }

    @Test
    public void oversizedSingleAttachmentAndCumulativeBudgetSkipWithoutAllocating() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink, /* maxSingleFontBytes= */ 10, /* maxTotalFontBytes= */ 16);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());

        // 11-byte attachment exceeds 10-byte single-font cap -> skipped without reading.
        FakeExtractorInput oversized = new FakeExtractorInput(new byte[0]);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "huge.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 11, oversized);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);
        assertEquals(0, oversized.readFullyCalls);
        assertEquals(1, oversized.skipFullyCalls);

        // 10-byte font fits (remaining = 6).
        byte[] font1 = new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        FakeExtractorInput input1 = new FakeExtractorInput(font1);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "one.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, font1.length, input1);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        // 7-byte font exceeds remaining 6-byte cumulative budget -> skipped without reading.
        FakeExtractorInput overBudget = new FakeExtractorInput(new byte[0]);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "two.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 7, overBudget);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);
        assertEquals(0, overBudget.readFullyCalls);
        assertEquals(1, overBudget.skipFullyCalls);

        // 6-byte font fits the remaining budget.
        byte[] font3 = new byte[] {11, 12, 13, 14, 15, 16};
        FakeExtractorInput input3 = new FakeExtractorInput(font3);
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "three.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, font3.length, input3);
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        assertEquals(2, sink.names.size());
        assertEquals("one.ttf", sink.names.get(0));
        assertEquals("three.ttf", sink.names.get(1));
    }

    @Test
    public void ioAndEofExceptionsPropagateUnwrappedToMedia3Loader() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());

        // EOFException during readFully propagates unwrapped.
        FakeExtractorInput eofRead = new FakeExtractorInput(new byte[0]);
        eofRead.failReadWith = new EOFException("truncated font");
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "cut.ttf");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "font/ttf");
        try {
            extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 8, eofRead);
            fail("Expected EOFException");
        } catch (Throwable thrown) {
            assertTrue(
                    "Expected unwrapped EOFException, got " + thrown.getClass(),
                    thrown instanceof EOFException
            );
        }
        extractor.endMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE);

        // IOException during skipFully propagates unwrapped.
        FakeExtractorInput ioSkip = new FakeExtractorInput(new byte[0]);
        ioSkip.failSkipWith = new IOException("socket reset");
        extractor.startMasterElement(AssMatroskaExtractor.ID_ATTACHED_FILE, 0L, 64L);
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_NAME, "cover.jpg");
        extractor.stringElement(AssMatroskaExtractor.ID_FILE_MIME_TYPE, "image/jpeg");
        try {
            extractor.binaryElement(AssMatroskaExtractor.ID_FILE_DATA, 1024, ioSkip);
            fail("Expected IOException");
        } catch (Throwable thrown) {
            assertTrue(
                    "Expected unwrapped IOException, got " + thrown.getClass(),
                    thrown instanceof IOException && !(thrown instanceof EOFException)
            );
        }
    }

    private static byte[] deflateZlib(byte[] plain) {
        Deflater deflater = new Deflater();
        try {
            deflater.setInput(plain);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    @Test
    public void inflateZlibRoundTripsUtf8MultiChunkAndEmptyPayloads() throws Exception {
        byte[] chunk = new byte[32];

        // Typical MKV ASS dialogue payload with Vietnamese UTF-8 and ASS override tags.
        byte[] dialogue = "42,0,TPN_Default,,0,0,0,,{\\an8}Xin chào thế giới\\NLine 2"
                .getBytes(StandardCharsets.UTF_8);
        byte[] compressed = deflateZlib(dialogue);
        assertArrayEquals(
                dialogue,
                SafeAssMatroskaExtractor.inflateZlib(chunk, compressed, 0, compressed.length, 4096)
        );

        // Non-zero offset inside a larger buffer (mirrors subtitleSample layout after SSA_PREFIX).
        byte[] prefixed = new byte[32 + compressed.length + 5];
        System.arraycopy(compressed, 0, prefixed, 32, compressed.length);
        assertArrayEquals(
                dialogue,
                SafeAssMatroskaExtractor.inflateZlib(chunk, prefixed, 32, compressed.length, 4096)
        );

        // Empty payload compressed with zlib.
        byte[] emptyCompressed = deflateZlib(new byte[0]);
        assertArrayEquals(
                new byte[0],
                SafeAssMatroskaExtractor.inflateZlib(
                        chunk, emptyCompressed, 0, emptyCompressed.length, 4096
                )
        );
    }

    @Test
    public void inflateZlibRejectsCorruptTruncatedAndOversizedStreams() {
        byte[] chunk = new byte[64];

        // Plain uncompressed bytes are not a valid zlib stream.
        byte[] garbage = "0,0,Default,,0,0,0,,NotZlib".getBytes(StandardCharsets.UTF_8);
        try {
            SafeAssMatroskaExtractor.inflateZlib(chunk, garbage, 0, garbage.length, 4096);
            fail("Expected DataFormatException for non-zlib bytes");
        } catch (DataFormatException expected) {
            // Expected.
        } catch (IOException unexpected) {
            fail("Unexpected IOException: " + unexpected);
        }

        // Truncated zlib stream (missing Adler-32 trailer).
        byte[] valid = deflateZlib("0,0,Default,,0,0,0,,Hello".getBytes(StandardCharsets.UTF_8));
        byte[] truncated = new byte[valid.length - 4];
        System.arraycopy(valid, 0, truncated, 0, truncated.length);
        try {
            SafeAssMatroskaExtractor.inflateZlib(chunk, truncated, 0, truncated.length, 4096);
            fail("Expected DataFormatException for truncated zlib stream");
        } catch (DataFormatException expected) {
            // Expected.
        } catch (IOException unexpected) {
            fail("Unexpected IOException: " + unexpected);
        }

        // Zip bomb: highly compressible zeros exceeding maxOutputBytes.
        byte[] zeros = new byte[8192];
        byte[] bomb = deflateZlib(zeros);
        try {
            SafeAssMatroskaExtractor.inflateZlib(chunk, bomb, 0, bomb.length, 512);
            fail("Expected IOException when decompressed output exceeds cap");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("512"));
        } catch (DataFormatException unexpected) {
            fail("Unexpected DataFormatException: " + unexpected);
        }
    }

    @Test
    public void subtitlePrefixLengthMatchesSupportedTextCodecsOnly() {
        assertEquals(32, SafeAssMatroskaExtractor.subtitlePrefixLength("S_TEXT/ASS"));
        assertEquals(32, SafeAssMatroskaExtractor.subtitlePrefixLength("S_TEXT/SSA"));
        assertEquals(32, SafeAssMatroskaExtractor.subtitlePrefixLength("S_TEXT/UTF8"));
        assertEquals(38, SafeAssMatroskaExtractor.subtitlePrefixLength("S_TEXT/WEBVTT"));
        assertEquals(0, SafeAssMatroskaExtractor.subtitlePrefixLength("S_VOBSUB"));
        assertEquals(0, SafeAssMatroskaExtractor.subtitlePrefixLength("S_HDMV/PGS"));
        assertEquals(0, SafeAssMatroskaExtractor.subtitlePrefixLength("V_MPEGH/ISO/HEVC"));
        assertEquals(0, SafeAssMatroskaExtractor.subtitlePrefixLength(null));
    }

    @Test
    public void decompressSubtitleSampleReplacesCompressedPayloadPreservingPrefix() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());

        byte[] prefix = "Dialogue: 0:00:00:00,0:00:00:00,".getBytes(StandardCharsets.UTF_8);
        assertEquals(32, prefix.length);
        byte[] dialogue = "15,0,Default,,0,0,0,,Line with embedded\\Nbreak and UTF-8: Tiếng Việt"
                .getBytes(StandardCharsets.UTF_8);
        byte[] compressed = deflateZlib(dialogue);

        // Populate extractor's underlying subtitleSample exactly as MatroskaExtractor does.
        ParsableByteArray sample = extractor.getSubtitleSample$lib_ass_media_release();
        byte[] raw = new byte[prefix.length + compressed.length];
        System.arraycopy(prefix, 0, raw, 0, prefix.length);
        System.arraycopy(compressed, 0, raw, prefix.length, compressed.length);
        sample.reset(raw, raw.length);

        extractor.decompressSubtitleSample(prefix.length, compressed.length);

        assertEquals(0, sample.getPosition());
        assertEquals(prefix.length + dialogue.length, sample.limit());
        String decoded = new String(sample.getData(), 0, sample.limit(), StandardCharsets.UTF_8);
        assertEquals(
                "Dialogue: 0:00:00:00,0:00:00:00,15,0,Default,,0,0,0,,Line with embedded\\Nbreak and UTF-8: Tiếng Việt",
                decoded
        );

        // Corrupt zlib block clears payload down to prefix without throwing.
        byte[] corrupt = new byte[] {0x00, 0x01, 0x02, 0x03, 0x04};
        byte[] corruptRaw = new byte[prefix.length + corrupt.length];
        System.arraycopy(prefix, 0, corruptRaw, 0, prefix.length);
        System.arraycopy(corrupt, 0, corruptRaw, prefix.length, corrupt.length);
        sample.reset(corruptRaw, corruptRaw.length);

        extractor.decompressSubtitleSample(prefix.length, corrupt.length);

        assertEquals(0, sample.getPosition());
        assertEquals(prefix.length, sample.limit());

        // Large expansion that forces backing array reallocation + VTT 38-byte prefix.
        byte[] vttPrefix = "WEBVTT\n\n00:00:00.000 --> 00:00:00.000\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(38, vttPrefix.length);
        StringBuilder repeated = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            repeated.append("Repetitive VTT line ");
        }
        byte[] largeVtt = repeated.toString().getBytes(StandardCharsets.UTF_8);
        byte[] compressedVtt = deflateZlib(largeVtt);
        assertTrue(compressedVtt.length < largeVtt.length / 4);
        byte[] smallBacking = new byte[vttPrefix.length + compressedVtt.length];
        System.arraycopy(vttPrefix, 0, smallBacking, 0, vttPrefix.length);
        System.arraycopy(compressedVtt, 0, smallBacking, vttPrefix.length, compressedVtt.length);
        sample.reset(smallBacking, smallBacking.length);

        extractor.decompressSubtitleSample(vttPrefix.length, compressedVtt.length);
        assertEquals(0, sample.getPosition());
        assertEquals(vttPrefix.length + largeVtt.length, sample.limit());
        assertEquals(
                new String(vttPrefix, StandardCharsets.UTF_8) + repeated,
                new String(sample.getData(), 0, sample.limit(), StandardCharsets.UTF_8)
        );
    }

    @Test
    public void peekZlibSubtitleBlockMatchesSingleAndMultiByteTrackNumbersAndSkipsLaced()
            throws Exception {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = newExtractor(session, session.currentMediaGeneration());

        extractor.registerZlibSubtitleTrackForTest(3, 32);
        extractor.registerZlibSubtitleTrackForTest(200, 38);

        // Track 3 (1-byte VINT: 0x83), timecode 0x0000, flags 0x00 (no lacing), 5-byte payload.
        byte[] track3Block = new byte[] {(byte) 0x83, 0x00, 0x00, 0x00, 1, 2, 3, 4, 5};
        FakeExtractorInput input3 = new FakeExtractorInput(track3Block);
        long packed3 = extractor.peekZlibSubtitleBlock(track3Block.length, input3);
        assertEquals(32, (int) (packed3 >>> 32));
        assertEquals(5, (int) packed3);
        assertEquals(0, input3.getPosition());
        assertEquals(0, input3.getPeekPosition());

        // Track 1 (video, not registered): fast-exits with 0.
        byte[] track1Block = new byte[] {(byte) 0x81, 0x00, 0x00, 0x00, 1, 2, 3};
        FakeExtractorInput input1 = new FakeExtractorInput(track1Block);
        assertEquals(0L, extractor.peekZlibSubtitleBlock(track1Block.length, input1));
        assertEquals(0, input1.getPeekPosition());

        // Track 3 with Xiph lacing (flags 0x02): skipped (returns 0).
        byte[] lacedBlock = new byte[] {(byte) 0x83, 0x00, 0x00, 0x02, 1, 2, 3, 4, 5};
        FakeExtractorInput lacedInput = new FakeExtractorInput(lacedBlock);
        assertEquals(0L, extractor.peekZlibSubtitleBlock(lacedBlock.length, lacedInput));
        assertEquals(0, lacedInput.getPeekPosition());

        // Track 200 (2-byte VINT: 0x40 0xC8), timecode 0x0000, flags 0x00, 4-byte payload.
        byte[] track200Block = new byte[] {0x40, (byte) 0xC8, 0x00, 0x00, 0x00, 1, 2, 3, 4};
        FakeExtractorInput input200 = new FakeExtractorInput(track200Block);
        long packed200 = extractor.peekZlibSubtitleBlock(track200Block.length, input200);
        assertEquals(38, (int) (packed200 >>> 32));
        assertEquals(4, (int) packed200);
        assertEquals(0, input200.getPeekPosition());

        // resetTrackEncodingState (called by seek) preserves registered zlib tracks.
        extractor.resetTrackEncodingState();
        assertTrue(extractor.isZlibSubtitleTrack(3));
        assertTrue(extractor.isZlibSubtitleTrack(200));
        assertFalse(extractor.isZlibSubtitleTrack(1));
    }

    private static ExtractorOutput dummyExtractorOutput() {
        return new ExtractorOutput() {
            @Override
            public TrackOutput track(int id, int type) {
                return new DiscardingTrackOutput();
            }

            @Override
            public void endTracks() {
            }

            @Override
            public void seekMap(SeekMap seekMap) {
            }
        };
    }

    private SafeAssMatroskaExtractor newInitializedExtractor() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        SafeAssMatroskaExtractor extractor = new SafeAssMatroskaExtractor(
                new DefaultSubtitleParserFactory(),
                new AssHandler(AssRenderType.OVERLAY_CANVAS, new AssHandlerConfig()),
                session,
                session.currentMediaGeneration(),
                MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA
        );
        extractor.init(dummyExtractorOutput());
        return extractor;
    }

    private static final int ID_TRACK_NUMBER = 0xD7;
    private static final int ID_CODEC_ID = 0x86;
    private static final int ID_CODEC_PRIVATE = 0x63A2;
    private static final int ID_CONTENT_ENCRYPTION = 0x5035;

    @Test
    public void implicitDefaultAndExplicitZlibRegisterTextSubtitleTracks() throws Exception {
        SafeAssMatroskaExtractor extractor = newInitializedExtractor();

        // Track 3: S_TEXT/ASS with empty <ContentCompression/> (mkvmerge default algo=0).
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 64L);
        extractor.integerElement(ID_TRACK_NUMBER, 3L);
        extractor.stringElement(ID_CODEC_ID, "S_TEXT/ASS");
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 16L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 8L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        extractor.finalizeTrackZlibEncoding();
        extractor.resetTrackEncodingState();

        assertTrue(extractor.isZlibSubtitleTrack(3));

        // Track 4: S_TEXT/UTF8 with explicit ContentCompAlgo = 0 (ContentEncodings before CodecID).
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 64L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 16L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 12L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 4L);
        extractor.integerElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION_ALGORITHM, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        extractor.integerElement(ID_TRACK_NUMBER, 4L);
        extractor.stringElement(ID_CODEC_ID, "S_TEXT/UTF8");
        extractor.finalizeTrackZlibEncoding();
        extractor.resetTrackEncodingState();

        assertTrue(extractor.isZlibSubtitleTrack(4));
    }

    @Test
    public void zlibScopedCodecPrivateDecompressesHeaderBeforeFormatInit() throws Exception {
        SafeAssMatroskaExtractor extractor = newInitializedExtractor();
        byte[] assHeader = "[Script Info]\nScriptType: v4.00+\n".getBytes(StandardCharsets.UTF_8);
        byte[] compressedHeader = deflateZlib(assHeader);

        // Scope = 3 (frames + CodecPrivate).
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 128L);
        extractor.integerElement(ID_TRACK_NUMBER, 5L);
        extractor.stringElement(ID_CODEC_ID, "S_TEXT/ASS");
        extractor.binaryElement(
                ID_CODEC_PRIVATE,
                compressedHeader.length,
                new FakeExtractorInput(compressedHeader)
        );
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 32L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 24L);
        extractor.integerElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING_SCOPE, 3L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 4L);
        extractor.integerElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION_ALGORITHM, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        extractor.finalizeTrackZlibEncoding();

        assertArrayEquals(assHeader, extractor.currentTrackCodecPrivateForTest());
        assertTrue(extractor.isZlibSubtitleTrack(5));
        extractor.resetTrackEncodingState();

        // Scope = 2 (CodecPrivate only, frames uncompressed).
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 128L);
        extractor.integerElement(ID_TRACK_NUMBER, 6L);
        extractor.stringElement(ID_CODEC_ID, "S_TEXT/ASS");
        extractor.binaryElement(
                ID_CODEC_PRIVATE,
                compressedHeader.length,
                new FakeExtractorInput(compressedHeader)
        );
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 32L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 24L);
        extractor.integerElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING_SCOPE, 2L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        extractor.finalizeTrackZlibEncoding();

        assertArrayEquals(assHeader, extractor.currentTrackCodecPrivateForTest());
        assertFalse(extractor.isZlibSubtitleTrack(6));
    }

    @Test
    public void nonTextSubtitleZlibAndInvalidCombinationsPreserveMedia3RejectionRules()
            throws Exception {
        SafeAssMatroskaExtractor extractor = newInitializedExtractor();

        // Implicit <ContentCompression/> on S_VOBSUB does not throw and does not register.
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 64L);
        extractor.integerElement(ID_TRACK_NUMBER, 7L);
        extractor.stringElement(ID_CODEC_ID, "S_VOBSUB");
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 16L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 8L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        extractor.finalizeTrackZlibEncoding();
        extractor.resetTrackEncodingState();
        assertFalse(extractor.isZlibSubtitleTrack(7));

        // Explicit ContentCompAlgo = 0 on video track throws ParserException.
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 64L);
        extractor.integerElement(ID_TRACK_NUMBER, 1L);
        extractor.stringElement(ID_CODEC_ID, "V_MPEGH/ISO/HEVC");
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 16L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 12L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 4L);
        extractor.integerElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION_ALGORITHM, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        try {
            extractor.finalizeTrackZlibEncoding();
            fail("Expected ParserException for explicit zlib on video track");
        } catch (Throwable thrown) {
            assertTrue("Expected ParserException, got " + thrown, thrown instanceof ParserException);
            assertTrue(thrown.getMessage().contains("ContentCompAlgo 0"));
        }
        extractor.resetTrackEncodingState();

        // Combining encryption and zlib compression throws ParserException.
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 64L);
        extractor.integerElement(ID_TRACK_NUMBER, 8L);
        extractor.stringElement(ID_CODEC_ID, "S_TEXT/ASS");
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 32L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 8L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 24L);
        extractor.startMasterElement(ID_CONTENT_ENCRYPTION, 0L, 16L);
        extractor.binaryElement(
                0x47E2, // ID_CONTENT_ENCRYPTION_KEY_ID
                16,
                new FakeExtractorInput(new byte[16])
        );
        extractor.endMasterElement(ID_CONTENT_ENCRYPTION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        try {
            extractor.finalizeTrackZlibEncoding();
            fail("Expected ParserException for combined encryption + zlib");
        } catch (Throwable thrown) {
            assertTrue("Expected ParserException, got " + thrown, thrown instanceof ParserException);
            assertTrue(thrown.getMessage().contains("encryption and compression"));
        }
        extractor.resetTrackEncodingState();

        // Negative block contentSize is rejected with ParserException.
        try {
            extractor.binaryElement(
                    SafeAssMatroskaExtractor.ID_BLOCK,
                    -1,
                    new FakeExtractorInput(new byte[0])
            );
            fail("Expected ParserException for negative ID_BLOCK contentSize");
        } catch (Throwable thrown) {
            assertTrue("Expected ParserException, got " + thrown, thrown instanceof ParserException);
        }
    }

    @Test
    public void disjointZlibScopesAndReorderedHeaderStrippingAndStaleTrackCleanup()
            throws Exception {
        SafeAssMatroskaExtractor extractor = newInitializedExtractor();
        byte[] assHeader = "[Script Info]\nTitle: Disjoint\n".getBytes(StandardCharsets.UTF_8);
        byte[] compressedHeader = deflateZlib(assHeader);

        // Two disjoint zlib ContentEncoding entries: scope 1 (frames) + scope 2 (CodecPrivate).
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 128L);
        extractor.integerElement(ID_TRACK_NUMBER, 9L);
        extractor.stringElement(ID_CODEC_ID, "S_TEXT/ASS");
        extractor.binaryElement(
                ID_CODEC_PRIVATE,
                compressedHeader.length,
                new FakeExtractorInput(compressedHeader)
        );
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 64L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 16L);
        extractor.integerElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING_SCOPE, 1L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 16L);
        extractor.integerElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING_SCOPE, 2L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 0L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        extractor.finalizeTrackZlibEncoding();

        assertArrayEquals(assHeader, extractor.currentTrackCodecPrivateForTest());
        assertTrue(extractor.isZlibSubtitleTrack(9));
        extractor.resetTrackEncodingState();

        // Redefining track 9 as a non-text track clears the stale zlib registration.
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 64L);
        extractor.integerElement(ID_TRACK_NUMBER, 9L);
        extractor.stringElement(ID_CODEC_ID, "A_OPUS");
        extractor.finalizeTrackZlibEncoding();
        extractor.resetTrackEncodingState();
        assertFalse(extractor.isZlibSubtitleTrack(9));

        // Reordered ContentCompSettings BEFORE ContentCompAlgo = 3 preserves sampleStrippedBytes.
        byte[] strippedHeader = new byte[] {0x00, 0x00, 0x01};
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_TRACK_ENTRY, 0L, 64L);
        extractor.integerElement(ID_TRACK_NUMBER, 10L);
        extractor.stringElement(ID_CODEC_ID, "V_MPEG4/ISO/AVC");
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS, 0L, 32L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING, 0L, 24L);
        extractor.startMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION, 0L, 16L);
        extractor.binaryElement(
                SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION_SETTINGS,
                strippedHeader.length,
                new FakeExtractorInput(strippedHeader)
        );
        extractor.integerElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION_ALGORITHM, 3L);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_COMPRESSION);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODING);
        extractor.endMasterElement(SafeAssMatroskaExtractor.ID_CONTENT_ENCODINGS);
        extractor.finalizeTrackZlibEncoding();
        assertArrayEquals(strippedHeader, extractor.currentTrackSampleStrippedBytesForTest());
        extractor.resetTrackEncodingState();
    }
}

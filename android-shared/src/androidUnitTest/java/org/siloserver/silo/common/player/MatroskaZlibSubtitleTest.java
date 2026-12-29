package org.siloserver.silo.common.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.CueDecoder;
import androidx.media3.extractor.text.CuesWithTiming;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.siloserver.silo.libass.LibassBridge;

/**
 * End-to-end synthetic Matroska tests driving {@code SafeAssMatroskaExtractor.read}
 * through Media3's {@code DefaultEbmlReader}, {@code MatroskaExtractor},
 * {@code SubtitleTranscodingExtractorOutput}, and {@code AssSubtitleExtractorOutput}
 * under Robolectric with production flags ({@code 0}).
 */
@UnstableApi
@RunWith(RobolectricTestRunner.class)
public final class MatroskaZlibSubtitleTest {

    private static final String ASS_CODEC_PRIVATE =
            "[Script Info]\n"
                    + "ScriptType: v4.00+\n"
                    + "PlayResX: 1920\n"
                    + "PlayResY: 1080\n"
                    + "\n"
                    + "[V4+ Styles]\n"
                    + "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
                    + "Style: Default,Arial,48,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,2,2,10,10,10,1\n"
                    + "\n"
                    + "[Events]\n"
                    + "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n";

    private static final class RecordingTrackOutput implements TrackOutput {
        final List<byte[]> samples = new ArrayList<>();
        final List<Long> timesUs = new ArrayList<>();
        private final ByteArrayOutputStream currentSample = new ByteArrayOutputStream();
        Format format;

        @Override
        public void format(Format format) {
            this.format = format;
        }

        @Override
        public int sampleData(DataReader input, int length, boolean allowEndOfInput, int sampleDataPart)
                throws IOException {
            byte[] buf = new byte[length];
            int read = input.read(buf, 0, length);
            if (read > 0) {
                currentSample.write(buf, 0, read);
            }
            return read;
        }

        @Override
        public void sampleData(ParsableByteArray data, int length, int sampleDataPart) {
            byte[] buf = new byte[length];
            data.readBytes(buf, 0, length);
            currentSample.write(buf, 0, length);
        }

        @Override
        public void sampleMetadata(
                long timeUs,
                int flags,
                int size,
                int offset,
                CryptoData cryptoData
        ) {
            byte[] all = currentSample.toByteArray();
            currentSample.reset();
            int start = Math.max(0, all.length - offset - size);
            int end = Math.min(all.length, start + size);
            samples.add(Arrays.copyOfRange(all, start, end));
            timesUs.add(timeUs);
        }
    }

    private static final class RecordingExtractorOutput implements ExtractorOutput {
        final List<RecordingTrackOutput> trackOutputs = new ArrayList<>();
        final List<Integer> trackIds = new ArrayList<>();

        @Override
        public TrackOutput track(int id, int type) {
            RecordingTrackOutput output = new RecordingTrackOutput();
            trackIds.add(id);
            trackOutputs.add(output);
            return output;
        }

        @Override
        public void endTracks() {
        }

        @Override
        public void seekMap(SeekMap seekMap) {
        }

        RecordingTrackOutput trackById(int id) {
            for (int i = 0; i < trackIds.size(); i++) {
                if (trackIds.get(i) == id) return trackOutputs.get(i);
            }
            throw new AssertionError("No track output for id " + id);
        }
    }

    private static final class ArrayDataReader implements DataReader {
        private final byte[] data;
        private int pos = 0;

        ArrayDataReader(byte[] data) {
            this.data = data;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (pos >= data.length) return C.RESULT_END_OF_INPUT;
            int n = Math.min(length, data.length - pos);
            System.arraycopy(data, pos, buffer, offset, n);
            pos += n;
            return n;
        }
    }

    /**
     * Wraps an {@link ExtractorInput} and throws a single transient {@link IOException}
     * the first time {@code readFully} is called at or after {@code failAtPosition}
     * (after the Matroska block header has already been consumed).
     */
    private static final class FailOnceAtPositionExtractorInput implements ExtractorInput {
        private final ExtractorInput delegate;
        private final long failAtPosition;
        boolean injectedFailure = false;

        FailOnceAtPositionExtractorInput(ExtractorInput delegate, long failAtPosition) {
            this.delegate = delegate;
            this.failAtPosition = failAtPosition;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            return delegate.read(buffer, offset, length);
        }

        @Override
        public boolean readFully(byte[] target, int offset, int length, boolean allowEndOfInput)
                throws IOException {
            return delegate.readFully(target, offset, length, allowEndOfInput);
        }

        @Override
        public void readFully(byte[] target, int offset, int length) throws IOException {
            if (!injectedFailure && delegate.getPosition() >= failAtPosition) {
                injectedFailure = true;
                throw new IOException("simulated mid-block transient read error");
            }
            delegate.readFully(target, offset, length);
        }

        @Override
        public int skip(int length) throws IOException {
            return delegate.skip(length);
        }

        @Override
        public boolean skipFully(int length, boolean allowEndOfInput) throws IOException {
            return delegate.skipFully(length, allowEndOfInput);
        }

        @Override
        public void skipFully(int length) throws IOException {
            delegate.skipFully(length);
        }

        @Override
        public int peek(byte[] target, int offset, int length) throws IOException {
            return delegate.peek(target, offset, length);
        }

        @Override
        public boolean peekFully(byte[] target, int offset, int length, boolean allowEndOfInput)
                throws IOException {
            return delegate.peekFully(target, offset, length, allowEndOfInput);
        }

        @Override
        public void peekFully(byte[] target, int offset, int length) throws IOException {
            delegate.peekFully(target, offset, length);
        }

        @Override
        public boolean advancePeekPosition(int length, boolean allowEndOfInput) throws IOException {
            return delegate.advancePeekPosition(length, allowEndOfInput);
        }

        @Override
        public void advancePeekPosition(int length) throws IOException {
            delegate.advancePeekPosition(length);
        }

        @Override
        public void resetPeekPosition() {
            delegate.resetPeekPosition();
        }

        @Override
        public long getPeekPosition() {
            return delegate.getPeekPosition();
        }

        @Override
        public long getPosition() {
            return delegate.getPosition();
        }

        @Override
        public long getLength() {
            return delegate.getLength();
        }

        @Override
        public <E extends Throwable> void setRetryPosition(long position, E e) throws E {
            delegate.setRetryPosition(position, e);
        }
    }

    private static byte[] deflateZlib(byte[] plain) {
        Deflater deflater = new Deflater();
        try {
            deflater.setInput(plain);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n > 0) out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] uintBytes(long value) {
        if (value == 0) return new byte[] {0};
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean started = false;
        for (int shift = 56; shift >= 0; shift -= 8) {
            int b = (int) ((value >>> shift) & 0xFF);
            if (b != 0 || started) {
                started = true;
                out.write(b);
            }
        }
        return out.toByteArray();
    }

    private static byte[] ebmlId(int id) {
        return uintBytes(id & 0xFFFFFFFFL);
    }

    private static byte[] ebmlSize(int size) {
        // 8-byte VINT size so any payload size encodes uniformly.
        byte[] out = new byte[8];
        long encoded = (1L << 56) | (size & 0x00FF_FFFF_FFFF_FFFFL);
        for (int i = 0; i < 8; i++) {
            out[i] = (byte) ((encoded >>> (56 - i * 8)) & 0xFF);
        }
        return out;
    }

    private static byte[] ebml(int id, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] idBytes = ebmlId(id);
        byte[] sizeBytes = ebmlSize(content.length);
        out.write(idBytes, 0, idBytes.length);
        out.write(sizeBytes, 0, sizeBytes.length);
        out.write(content, 0, content.length);
        return out.toByteArray();
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    private static byte[] blockPayload(int trackNumber, int relativeTimecodeMs, byte[] frameBytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // Single-byte track number VINT (tracks 1..126).
        out.write(0x80 | (trackNumber & 0x7F));
        out.write((relativeTimecodeMs >> 8) & 0xFF);
        out.write(relativeTimecodeMs & 0xFF);
        out.write(0x00); // flags: no lacing
        out.write(frameBytes, 0, frameBytes.length);
        return out.toByteArray();
    }

    private static byte[] buildMkv(byte[] tracksContent, byte[] clusterContent) {
        byte[] ebmlHeader = ebml(
                0x1A45DFA3, // ID_EBML
                ebml(0x4282, "matroska".getBytes(StandardCharsets.US_ASCII)) // DocType
        );
        byte[] info = ebml(
                0x1549A966, // ID_INFO
                ebml(0x2AD7B1, uintBytes(1_000_000L)) // TimecodeScale = 1ms
        );
        byte[] tracks = ebml(0x1654AE6B, tracksContent); // ID_TRACKS
        byte[] cluster = ebml(0x1F43B675, clusterContent); // ID_CLUSTER
        byte[] segment = ebml(0x18538067, concat(info, tracks, cluster)); // ID_SEGMENT
        return concat(ebmlHeader, segment);
    }

    private static Extractor newProductionExtractor(RecordingExtractorOutput output) {
        Extractor extractor = LibassBridge.createMatroskaExtractorForTest(
                new DefaultSubtitleParserFactory()
        );
        extractor.init(output);
        return extractor;
    }

    @Test
    public void readsImplicitAndExplicitZlibAssAndSrtTracksEndToEndWithProductionFlags()
            throws Exception {
        // Choose an ASS dialogue whose zlib stream contains at least one 0x00 byte so we prove
        // inflation happens before MatroskaExtractor's NUL-truncation loop.
        String assDialogue = "1,0,Default,,0,0,0,,Xin chào thế giới — line 1\\NLine 2";
        byte[] compressedAss = deflateZlib(assDialogue.getBytes(StandardCharsets.UTF_8));

        String srtCue = "Hello from zlib SRT";
        byte[] compressedSrt = deflateZlib(srtCue.getBytes(StandardCharsets.UTF_8));

        // Track 3: S_TEXT/ASS with empty <ContentCompression/> (mkvmerge default algo=0).
        byte[] assTrack = ebml(
                0xAE,
                concat(
                        ebml(0xD7, uintBytes(3)),
                        ebml(0x83, uintBytes(17)), // subtitle
                        ebml(0x86, "S_TEXT/ASS".getBytes(StandardCharsets.US_ASCII)),
                        ebml(0x63A2, ASS_CODEC_PRIVATE.getBytes(StandardCharsets.UTF_8)),
                        ebml(0x6D80, ebml(0x6240, ebml(0x5034, new byte[0])))
                )
        );
        // Track 4: S_TEXT/UTF8 with explicit ContentCompAlgo = 0.
        byte[] srtTrack = ebml(
                0xAE,
                concat(
                        ebml(0xD7, uintBytes(4)),
                        ebml(0x83, uintBytes(17)),
                        ebml(0x86, "S_TEXT/UTF8".getBytes(StandardCharsets.US_ASCII)),
                        ebml(0x6D80, ebml(0x6240, ebml(0x5034, ebml(0x4254, uintBytes(0)))))
                )
        );

        byte[] assBlockGroup = ebml(
                0xA0, // ID_BLOCK_GROUP
                concat(
                        ebml(0xA1, blockPayload(3, 1000, compressedAss)), // ID_BLOCK
                        ebml(0x9B, uintBytes(2500)) // ID_BLOCK_DURATION = 2.5s
                )
        );
        byte[] srtBlockGroup = ebml(
                0xA0,
                concat(
                        ebml(0xA1, blockPayload(4, 2000, compressedSrt)),
                        ebml(0x9B, uintBytes(1500))
                )
        );
        byte[] clusterContent = concat(
                ebml(0xE7, uintBytes(0)), // Cluster Timecode = 0ms
                assBlockGroup,
                srtBlockGroup
        );
        byte[] mkv = buildMkv(concat(assTrack, srtTrack), clusterContent);

        RecordingExtractorOutput output = new RecordingExtractorOutput();
        Extractor extractor = newProductionExtractor(output);
        ExtractorInput input = new DefaultExtractorInput(new ArrayDataReader(mkv), 0, mkv.length);
        PositionHolder seekPos = new PositionHolder();
        while (extractor.read(input, seekPos) == Extractor.RESULT_CONTINUE) {
            // Drain full MKV.
        }

        CueDecoder cueDecoder = new CueDecoder();

        RecordingTrackOutput assOut = output.trackById(3);
        assertEquals(1, assOut.samples.size());
        byte[] assSample = assOut.samples.get(0);
        CuesWithTiming assCues = cueDecoder.decode(assOut.timesUs.get(0), assSample, 0, assSample.length);
        assertEquals(1, assCues.cues.size());
        assertEquals("Xin chào thế giới — line 1\nLine 2", assCues.cues.get(0).text.toString());
        assertEquals(1_000_000L, assCues.startTimeUs);
        assertEquals(2_500_000L, assCues.durationUs);

        RecordingTrackOutput srtOut = output.trackById(4);
        assertEquals(1, srtOut.samples.size());
        byte[] srtSample = srtOut.samples.get(0);
        CuesWithTiming srtCues = cueDecoder.decode(srtOut.timesUs.get(0), srtSample, 0, srtSample.length);
        assertEquals(1, srtCues.cues.size());
        assertEquals("Hello from zlib SRT", srtCues.cues.get(0).text.toString());
        assertEquals(2_000_000L, srtCues.startTimeUs);
        assertEquals(1_500_000L, srtCues.durationUs);

        // Seek back to start of Cluster and confirm zlib track registration survives seek().
        long clusterPos = mkv.length - ebml(0x1F43B675, clusterContent).length;
        extractor.seek(clusterPos, 0L);
        ExtractorInput seekInput = new DefaultExtractorInput(
                new ArrayDataReader(Arrays.copyOfRange(mkv, (int) clusterPos, mkv.length)),
                clusterPos,
                mkv.length
        );
        while (extractor.read(seekInput, seekPos) == Extractor.RESULT_CONTINUE) {
            // Drain after seek.
        }
        assertEquals(2, assOut.samples.size());
        byte[] assSeekSample = assOut.samples.get(1);
        CuesWithTiming assCuesAfterSeek = cueDecoder.decode(assOut.timesUs.get(1), assSeekSample, 0, assSeekSample.length);
        assertEquals("Xin chào thế giới — line 1\nLine 2", assCuesAfterSeek.cues.get(0).text.toString());
    }

    @Test
    public void midBlockRetryPreservesZlibDecompressionInsteadOfPeekingPayload() throws Exception {
        String assDialogue = "7,0,Default,,0,0,0,,Survived interrupted read";
        byte[] compressedAss = deflateZlib(assDialogue.getBytes(StandardCharsets.UTF_8));

        byte[] assTrack = ebml(
                0xAE,
                concat(
                        ebml(0xD7, uintBytes(3)),
                        ebml(0x83, uintBytes(17)),
                        ebml(0x86, "S_TEXT/ASS".getBytes(StandardCharsets.US_ASCII)),
                        ebml(0x63A2, ASS_CODEC_PRIVATE.getBytes(StandardCharsets.UTF_8)),
                        ebml(0x6D80, ebml(0x6240, ebml(0x5034, new byte[0])))
                )
        );
        byte[] rawBlock = blockPayload(3, 500, compressedAss);
        byte[] clusterContent = concat(
                ebml(0xE7, uintBytes(0)),
                ebml(0xA0, concat(ebml(0xA1, rawBlock), ebml(0x9B, uintBytes(3000))))
        );
        byte[] mkv = buildMkv(assTrack, clusterContent);

        // Locate the exact byte offset where the compressed payload starts inside the Block.
        int payloadOffset = indexOf(mkv, compressedAss);
        assertTrue("Expected compressed payload in synthetic MKV", payloadOffset > 0);

        RecordingExtractorOutput output = new RecordingExtractorOutput();
        Extractor extractor = newProductionExtractor(output);
        FailOnceAtPositionExtractorInput flakyInput = new FailOnceAtPositionExtractorInput(
                new DefaultExtractorInput(new ArrayDataReader(mkv), 0, mkv.length),
                payloadOffset
        );
        PositionHolder seekPos = new PositionHolder();
        int retries = 0;
        while (true) {
            try {
                if (extractor.read(flakyInput, seekPos) != Extractor.RESULT_CONTINUE) {
                    break;
                }
            } catch (IOException expectedOnce) {
                retries += 1;
                assertEquals(1, retries);
            }
        }
        assertTrue(flakyInput.injectedFailure);
        assertEquals(1, retries);

        RecordingTrackOutput assOut = output.trackById(3);
        assertEquals(1, assOut.samples.size());
        byte[] retrySample = assOut.samples.get(0);
        CuesWithTiming cues = new CueDecoder().decode(assOut.timesUs.get(0), retrySample, 0, retrySample.length);
        assertEquals(1, cues.cues.size());
        assertEquals("Survived interrupted read", cues.cues.get(0).text.toString());
    }

    @Test
    public void simpleBlockZlibAssDecompressesIntoSubtitleSample() throws Exception {
        String assDialogue = "9,0,Default,,0,0,0,,SimpleBlock zlib text";
        byte[] compressedAss = deflateZlib(assDialogue.getBytes(StandardCharsets.UTF_8));

        byte[] assTrack = ebml(
                0xAE,
                concat(
                        ebml(0xD7, uintBytes(3)),
                        ebml(0x83, uintBytes(17)),
                        ebml(0x86, "S_TEXT/ASS".getBytes(StandardCharsets.US_ASCII)),
                        ebml(0x63A2, ASS_CODEC_PRIVATE.getBytes(StandardCharsets.UTF_8)),
                        ebml(0x6D80, ebml(0x6240, ebml(0x5034, new byte[0])))
                )
        );
        byte[] clusterContent = concat(
                ebml(0xE7, uintBytes(0)),
                ebml(0xA3, blockPayload(3, 500, compressedAss)) // ID_SIMPLE_BLOCK
        );
        byte[] mkv = buildMkv(assTrack, clusterContent);

        RecordingExtractorOutput output = new RecordingExtractorOutput();
        Extractor extractor = newProductionExtractor(output);
        ExtractorInput input = new DefaultExtractorInput(new ArrayDataReader(mkv), 0, mkv.length);
        PositionHolder seekPos = new PositionHolder();
        while (extractor.read(input, seekPos) == Extractor.RESULT_CONTINUE) {
            // Drain MKV.
        }

        ParsableByteArray sample = LibassBridge.matroskaSubtitleSampleForTest(extractor);
        String decoded = new String(sample.getData(), 0, sample.limit(), StandardCharsets.UTF_8);
        assertEquals("Dialogue: 0:00:00:00,0:00:00:00," + assDialogue, decoded);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}

package org.siloserver.silo.libass;

import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.SubtitleParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import io.github.peerless2012.ass.media.AssHandler;
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor;

/**
 * Hardened {@link AssMatroskaExtractor} subclass for Matroska attachment
 * extraction and zlib-compressed text subtitle tracks.
 *
 * Upstream {@code AssMatroskaExtractor.binaryElement(ID_FILE_DATA)} assumes
 * {@code FileName} and {@code FileMimeType} always precede {@code FileData}
 * (throwing {@code IllegalArgumentException} otherwise — crashing playback on
 * valid reordered MKVs or cover images with missing metadata) and allocates
 * {@code new byte[contentSize]} with no size bound.
 *
 * Media3's {@link MatroskaExtractor} also does not decompress Matroska
 * {@code ContentCompression} algorithm {@code 0} (zlib), which {@code mkvmerge}
 * enables by default on {@code S_TEXT/ASS} and other text subtitle tracks
 * (omitting the default {@code ContentCompAlgo = 0} child inside
 * {@code ContentCompression}, or writing {@code ContentCompAlgo = 0}
 * explicitly). Without decompression, raw zlib bytes are written into
 * {@code subtitleSample}, truncated at the first NUL byte, and passed directly
 * to libass or Media3's subtitle parsers.
 *
 * This subclass:
 * <ul>
 *   <li>Handles any EBML child order inside {@code AttachedFile}, deferring
 *       buffered font bytes until {@code endMasterElement(ID_ATTACHED_FILE)}
 *       and silently discarding incomplete or non-font attachments.</li>
 *   <li>Skips non-font attachments, stray {@code FileData} outside
 *       {@code AttachedFile}, and attachments exceeding the single-font or
 *       cumulative session byte budgets without allocating.</li>
 *   <li>Rejects negative {@code contentSize} (produced when Media3's
 *       {@code DefaultEbmlReader} narrows a &gt;2 GiB EBML size to {@code int})
 *       with an unwrapped {@link ParserException}.</li>
 *   <li>Propagates {@link IOException} (including {@code EOFException} and
 *       {@link ParserException}) unwrapped so Media3's {@code Loader} retry and
 *       EOF semantics remain intact.</li>
 *   <li>Routes accepted fonts through {@link AssFontSession} for generation
 *       fencing, retirement safety, and deduplication across retries.</li>
 *   <li>Detects zlib {@code ContentCompression} (both implicit default and
 *       explicit {@code ContentCompAlgo = 0}) on text subtitle tracks
 *       ({@code S_TEXT/ASS}, {@code S_TEXT/SSA}, {@code S_TEXT/UTF8},
 *       {@code S_TEXT/WEBVTT}) and inflates their {@code Block} payloads (and
 *       compressed {@code CodecPrivate} when scoped) with bounded output caps
 *       before {@code commitSampleToOutput} / {@code AssTrackOutput} runs.</li>
 * </ul>
 */
@UnstableApi
final class SafeAssMatroskaExtractor extends AssMatroskaExtractor {

    private static final String TAG = "SafeAssMatroskaExtractor";

    static final int ID_BLOCK_GROUP = 0xA0;
    static final int ID_BLOCK = 0xA1;
    static final int ID_SIMPLE_BLOCK = 0xA3;
    static final int ID_TRACK_ENTRY = 0xAE;
    static final int ID_CONTENT_ENCODINGS = 0x6D80;
    static final int ID_CONTENT_ENCODING = 0x6240;
    static final int ID_CONTENT_ENCODING_SCOPE = 0x5032;
    static final int ID_CONTENT_COMPRESSION = 0x5034;
    static final int ID_CONTENT_COMPRESSION_ALGORITHM = 0x4254;
    static final int ID_CONTENT_COMPRESSION_SETTINGS = 0x4255;

    private static final long CONTENT_ENCODING_SCOPE_FRAMES = 1L;
    private static final long CONTENT_ENCODING_SCOPE_CODEC_PRIVATE = 2L;
    private static final long CONTENT_ENCODING_SCOPE_ALL =
            CONTENT_ENCODING_SCOPE_FRAMES | CONTENT_ENCODING_SCOPE_CODEC_PRIVATE;
    private static final long CONTENT_COMP_ALGO_ZLIB = 0L;

    private static final String CODEC_ID_SUBRIP = "S_TEXT/UTF8";
    private static final String CODEC_ID_ASS = "S_TEXT/ASS";
    private static final String CODEC_ID_SSA = "S_TEXT/SSA";
    private static final String CODEC_ID_VTT = "S_TEXT/WEBVTT";

    private static final int SUBRIP_PREFIX_LENGTH = 32;
    private static final int SSA_PREFIX_LENGTH = 32;
    private static final int VTT_PREFIX_LENGTH = 38;

    static final int MAX_DECOMPRESSED_SAMPLE_BYTES = 1024 * 1024;
    static final int MAX_DECOMPRESSED_CODEC_PRIVATE_BYTES = 16 * 1024 * 1024;
    private static final int INITIAL_INFLATE_BUFFER_CAP_BYTES = 64 * 1024;
    private static final int INFLATE_CHUNK_BYTES = 4096;

    private static final Set<String> FONT_MIME_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "font/ttf",
                    "font/otf",
                    "font/sfnt",
                    "font/woff",
                    "font/woff2",
                    "font/collection",
                    "application/font-sfnt",
                    "application/font-woff",
                    "application/x-truetype-font",
                    "application/x-font-truetype",
                    "application/vnd.ms-opentype",
                    "application/x-font-opentype",
                    "application/x-font-otf",
                    "application/x-font-ttf"
            ))
    );

    private final AssFontSession fontSession;
    private final long mediaGeneration;

    // Track numbers whose Block payloads are zlib-compressed text subtitles -> Media3 prefix length.
    private final Map<Integer, Integer> zlibSubtitlePrefixLengths = new HashMap<>();

    // Per-TrackEntry ContentEncoding parsing state.
    private boolean inTrackEntry = false;
    private boolean inContentEncoding = false;
    private boolean inContentCompression = false;
    private long currentEncodingScope = CONTENT_ENCODING_SCOPE_FRAMES;
    private boolean currentEncodingHasCompression = false;
    private long currentEncodingCompAlgo = CONTENT_COMP_ALGO_ZLIB;
    private boolean currentEncodingExplicitAlgoZero = false;
    private boolean trackZlibFrames = false;
    private boolean trackZlibCodecPrivate = false;
    private boolean trackHadExplicitZlibAlgo = false;
    private boolean trackHasNonZlibCompression = false;
    private int trackZlibFramesEncodingCount = 0;
    private int trackZlibCodecPrivateEncodingCount = 0;
    private long trackUnsupportedScope = -1L;

    // Pending ID_BLOCK decompression metadata preserved across interrupted reads/retries when
    // DefaultEbmlReader / MatroskaExtractor re-enter binaryElement(ID_BLOCK) at the payload offset.
    private boolean pendingBlockActive = false;
    private long pendingBlockStartPosition = -1L;
    private long pendingBlockPacked = 0L;

    // Reusable scratch for zlib subtitle block peeking and inflation.
    private final byte[] blockHeaderPeek = new byte[11];
    private byte[] inflateChunkBuffer = null;
    private boolean loggedDecompressFailure = false;

    private int attachedFileDepth = 0;
    private String attachmentName = null;
    private String attachmentMime = null;
    private byte[] deferredAttachmentData = null;

    SafeAssMatroskaExtractor(
            SubtitleParser.Factory subtitleParserFactory,
            AssHandler assHandler,
            AssFontSession fontSession,
            long mediaGeneration,
            int flags
    ) {
        super(subtitleParserFactory, assHandler, flags);
        this.fontSession = Objects.requireNonNull(fontSession, "fontSession");
        this.mediaGeneration = mediaGeneration;
    }

    @Override
    public void seek(long position, long timeUs) {
        resetAttachmentState();
        resetTrackEncodingState();
        resetPendingBlockState();
        super.seek(position, timeUs);
    }

    void resetAttachmentState() {
        attachedFileDepth = 0;
        clearSafeAttachment();
    }

    private void resetPendingBlockState() {
        pendingBlockActive = false;
        pendingBlockStartPosition = -1L;
        pendingBlockPacked = 0L;
    }

    void resetTrackEncodingState() {
        inTrackEntry = false;
        inContentEncoding = false;
        inContentCompression = false;
        currentEncodingScope = CONTENT_ENCODING_SCOPE_FRAMES;
        currentEncodingHasCompression = false;
        currentEncodingCompAlgo = CONTENT_COMP_ALGO_ZLIB;
        currentEncodingExplicitAlgoZero = false;
        trackZlibFrames = false;
        trackZlibCodecPrivate = false;
        trackHadExplicitZlibAlgo = false;
        trackHasNonZlibCompression = false;
        trackZlibFramesEncodingCount = 0;
        trackZlibCodecPrivateEncodingCount = 0;
        trackUnsupportedScope = -1L;
    }

    @Override
    protected void startMasterElement(int id, long contentPosition, long contentSize) {
        if (id == ID_ATTACHED_FILE) {
            attachedFileDepth += 1;
            clearSafeAttachment();
            return;
        }
        if (id == ID_TRACK_ENTRY) {
            resetTrackEncodingState();
            inTrackEntry = true;
        } else if (id == ID_CONTENT_ENCODING && inTrackEntry) {
            inContentEncoding = true;
            currentEncodingScope = CONTENT_ENCODING_SCOPE_FRAMES;
            currentEncodingHasCompression = false;
            currentEncodingCompAlgo = CONTENT_COMP_ALGO_ZLIB;
            currentEncodingExplicitAlgoZero = false;
        } else if (id == ID_CONTENT_COMPRESSION && inContentEncoding) {
            inContentCompression = true;
            currentEncodingHasCompression = true;
            currentEncodingCompAlgo = CONTENT_COMP_ALGO_ZLIB;
            currentEncodingExplicitAlgoZero = false;
        }
        super.startMasterElement(id, contentPosition, contentSize);
    }

    @Override
    protected void integerElement(int id, long value) throws ParserException {
        if (id == ID_CONTENT_ENCODING_SCOPE && inContentEncoding) {
            currentEncodingScope = value;
            if (value == CONTENT_ENCODING_SCOPE_FRAMES) {
                super.integerElement(id, value);
                return;
            }
            if (value == CONTENT_ENCODING_SCOPE_CODEC_PRIVATE
                    || value == CONTENT_ENCODING_SCOPE_ALL) {
                // Defer validation until TrackEntry ends so CodecID and compression algo are known.
                return;
            }
            super.integerElement(id, value);
            return;
        }
        if (id == ID_CONTENT_COMPRESSION_ALGORITHM && inContentCompression) {
            currentEncodingCompAlgo = value;
            if (value == CONTENT_COMP_ALGO_ZLIB) {
                currentEncodingExplicitAlgoZero = true;
                // Defer validation until TrackEntry ends so text subtitles can use zlib while
                // unsupported codecs keep Media3's ParserException behavior.
                return;
            }
        }
        super.integerElement(id, value);
    }

    @Override
    protected void stringElement(int id, String value) {
        if (id == ID_FILE_NAME) {
            if (attachedFileDepth > 0) {
                attachmentName = value;
            }
            return;
        }
        if (id == ID_FILE_MIME_TYPE) {
            if (attachedFileDepth > 0) {
                attachmentMime = value;
                if (deferredAttachmentData != null && !isFontMimeType(value)) {
                    deferredAttachmentData = null;
                }
            }
            return;
        }
        super.stringElement(id, value);
    }

    @Override
    protected void binaryElement(int id, int contentSize, ExtractorInput input) {
        if (id == ID_FILE_DATA) {
            handleAttachmentFileData(contentSize, input);
            return;
        }
        if (id == ID_BLOCK || id == ID_SIMPLE_BLOCK) {
            if (contentSize < 0) {
                sneakyThrow(ParserException.createForMalformedContainer(
                        "Matroska block payload size overflow: " + contentSize,
                        /* cause= */ null
                ));
                return;
            }
            if (!zlibSubtitlePrefixLengths.isEmpty() && contentSize > 4) {
                if (id == ID_BLOCK) {
                    handleZlibAwareBlock(id, contentSize, input);
                    return;
                }
                handleZlibAwareSimpleBlock(id, contentSize, input);
                return;
            }
        }
        super.binaryElement(id, contentSize, input);
    }

    private void handleZlibAwareBlock(int id, int contentSize, ExtractorInput input) {
        long position = input.getPosition();
        long packed;
        if (pendingBlockActive && position >= pendingBlockStartPosition) {
            // Interrupted read retry: DefaultEbmlReader re-enters binaryElement(ID_BLOCK)
            // while MatroskaExtractor.blockState is already past the header. Reuse the
            // metadata captured on the first attempt instead of peeking payload bytes.
            packed = pendingBlockPacked;
        } else {
            try {
                packed = peekZlibSubtitleBlock(contentSize, input);
            } catch (IOException error) {
                sneakyThrow(error);
                return;
            }
            pendingBlockActive = true;
            pendingBlockStartPosition = position;
            pendingBlockPacked = packed;
        }
        super.binaryElement(id, contentSize, input);
        resetPendingBlockState();
        if (packed != 0L) {
            int expectedPrefixLength = (int) (packed >>> 32);
            int compressedPayloadSize = (int) packed;
            decompressSubtitleSample(expectedPrefixLength, compressedPayloadSize);
        }
    }

    private void handleZlibAwareSimpleBlock(int id, int contentSize, ExtractorInput input) {
        long packed;
        try {
            packed = peekZlibSubtitleBlock(contentSize, input);
        } catch (IOException error) {
            sneakyThrow(error);
            return;
        }
        if (packed == 0L) {
            super.binaryElement(id, contentSize, input);
            return;
        }
        int compressedPayloadSize = (int) packed;
        int headerLength = contentSize - compressedPayloadSize;
        if (headerLength < 4 || compressedPayloadSize > MAX_DECOMPRESSED_SAMPLE_BYTES) {
            super.binaryElement(id, contentSize, input);
            return;
        }
        byte[] rawBlock = new byte[contentSize];
        try {
            input.readFully(rawBlock, 0, contentSize);
        } catch (IOException error) {
            sneakyThrow(error);
            return;
        }
        byte[] inflated;
        try {
            inflated = inflateZlib(
                    ensureInflateChunkBuffer(),
                    rawBlock,
                    headerLength,
                    compressedPayloadSize,
                    MAX_DECOMPRESSED_SAMPLE_BYTES
            );
        } catch (DataFormatException | IOException error) {
            logDecompressFailureOnce(error);
            inflated = new byte[0];
        }
        byte[] syntheticBlock = new byte[headerLength + inflated.length];
        System.arraycopy(rawBlock, 0, syntheticBlock, 0, headerLength);
        System.arraycopy(inflated, 0, syntheticBlock, headerLength, inflated.length);
        ExtractorInput syntheticInput = new DefaultExtractorInput(
                new ByteArrayDataReader(syntheticBlock),
                0L,
                syntheticBlock.length
        );
        super.binaryElement(id, syntheticBlock.length, syntheticInput);
    }

    private void handleAttachmentFileData(int contentSize, ExtractorInput input) {
        if (contentSize < 0) {
            sneakyThrow(ParserException.createForMalformedContainer(
                    "Matroska attachment payload size overflow: " + contentSize,
                    /* cause= */ null
            ));
            return;
        }
        if (contentSize == 0) {
            return;
        }
        boolean shouldRead = attachedFileDepth > 0
                && deferredAttachmentData == null
                && !fontSession.isRetired()
                && (attachmentMime == null || isFontMimeType(attachmentMime))
                && contentSize <= fontSession.maxSingleFontBytes()
                && contentSize <= fontSession.remainingFontBudgetBytes();
        if (!shouldRead) {
            try {
                input.skipFully(contentSize);
            } catch (IOException error) {
                sneakyThrow(error);
            }
            return;
        }
        byte[] data = new byte[contentSize];
        try {
            input.readFully(data, 0, contentSize);
        } catch (IOException error) {
            sneakyThrow(error);
            return;
        }
        if (attachmentName != null && attachmentMime != null) {
            if (!attachmentName.isEmpty() && isFontMimeType(attachmentMime)) {
                fontSession.addFontIfCurrent(mediaGeneration, attachmentName, data);
            }
        } else {
            // Reordered EBML: FileData appeared before FileName or FileMimeType.
            deferredAttachmentData = data;
        }
    }

    @Override
    protected void endMasterElement(int id) {
        if (id == ID_ATTACHED_FILE) {
            if (attachedFileDepth > 0) {
                attachedFileDepth -= 1;
                if (deferredAttachmentData != null
                        && attachmentName != null
                        && !attachmentName.isEmpty()
                        && isFontMimeType(attachmentMime)) {
                    fontSession.addFontIfCurrent(
                            mediaGeneration,
                            attachmentName,
                            deferredAttachmentData
                    );
                }
                clearSafeAttachment();
            }
            return;
        }
        if (id == ID_BLOCK_GROUP) {
            resetPendingBlockState();
            super.endMasterElement(id);
            return;
        }
        if (id == ID_CONTENT_COMPRESSION) {
            if (inContentCompression
                    && currentEncodingCompAlgo == CONTENT_COMP_ALGO_ZLIB
                    && !trackHasNonZlibCompression) {
                // ContentCompSettings is unused for zlib; clearing sampleStrippedBytes here
                // allows reordered ContentCompSettings-before-ContentCompAlgo=3 to still work
                // for header-stripping tracks while keeping zlib tracks clean.
                try {
                    getCurrentTrack(ID_CONTENT_COMPRESSION).sampleStrippedBytes = null;
                } catch (ParserException error) {
                    sneakyThrow(error);
                    return;
                }
            }
            inContentCompression = false;
            super.endMasterElement(id);
            return;
        }
        if (id == ID_CONTENT_ENCODING) {
            if (inContentEncoding) {
                if (currentEncodingHasCompression) {
                    if (currentEncodingCompAlgo == CONTENT_COMP_ALGO_ZLIB) {
                        if ((currentEncodingScope & CONTENT_ENCODING_SCOPE_FRAMES) != 0L) {
                            trackZlibFrames = true;
                            trackZlibFramesEncodingCount += 1;
                        }
                        if ((currentEncodingScope & CONTENT_ENCODING_SCOPE_CODEC_PRIVATE) != 0L) {
                            trackZlibCodecPrivate = true;
                            trackZlibCodecPrivateEncodingCount += 1;
                        }
                        if (currentEncodingExplicitAlgoZero) {
                            trackHadExplicitZlibAlgo = true;
                        }
                    } else {
                        trackHasNonZlibCompression = true;
                        if (currentEncodingScope != CONTENT_ENCODING_SCOPE_FRAMES) {
                            trackUnsupportedScope = currentEncodingScope;
                        }
                    }
                } else if (currentEncodingScope != CONTENT_ENCODING_SCOPE_FRAMES) {
                    trackUnsupportedScope = currentEncodingScope;
                }
                inContentEncoding = false;
            }
            super.endMasterElement(id);
            return;
        }
        if (id == ID_TRACK_ENTRY) {
            try {
                finalizeTrackZlibEncoding();
                super.endMasterElement(id);
            } finally {
                resetTrackEncodingState();
            }
            return;
        }
        super.endMasterElement(id);
    }

    void finalizeTrackZlibEncoding() {
        if (!inTrackEntry) return;
        MatroskaExtractor.Track track;
        try {
            track = getCurrentTrack(ID_TRACK_ENTRY);
        } catch (ParserException error) {
            sneakyThrow(error);
            return;
        }
        zlibSubtitlePrefixLengths.remove(track.number);
        int prefixLength = subtitlePrefixLength(track.codecId);
        boolean trackUsesZlib = trackZlibFrames || trackZlibCodecPrivate;
        if (trackUsesZlib) {
            if (track.hasContentEncryption) {
                sneakyThrow(ParserException.createForMalformedContainer(
                        "Combining encryption and compression is not supported",
                        /* cause= */ null
                ));
                return;
            }
            if (prefixLength > 0) {
                if (trackHasNonZlibCompression || track.sampleStrippedBytes != null) {
                    sneakyThrow(ParserException.createForMalformedContainer(
                            "Combining multiple compression algorithms is not supported",
                            /* cause= */ null
                    ));
                    return;
                }
                if (trackZlibFramesEncodingCount > 1 || trackZlibCodecPrivateEncodingCount > 1) {
                    sneakyThrow(ParserException.createForMalformedContainer(
                            "Multiple zlib ContentEncoding entries on the same scope are not supported",
                            /* cause= */ null
                    ));
                    return;
                }
                if (trackUnsupportedScope != -1L) {
                    sneakyThrow(ParserException.createForMalformedContainer(
                            "ContentEncodingScope " + trackUnsupportedScope + " not supported",
                            /* cause= */ null
                    ));
                    return;
                }
                if (trackZlibCodecPrivate
                        && track.codecPrivate != null
                        && track.codecPrivate.length > 0) {
                    try {
                        track.codecPrivate = inflateZlib(
                                ensureInflateChunkBuffer(),
                                track.codecPrivate,
                                0,
                                track.codecPrivate.length,
                                MAX_DECOMPRESSED_CODEC_PRIVATE_BYTES
                        );
                    } catch (DataFormatException | IOException error) {
                        sneakyThrow(ParserException.createForMalformedContainer(
                                "Failed to decompress Matroska subtitle CodecPrivate",
                                error
                        ));
                        return;
                    }
                }
                if (trackZlibFrames) {
                    zlibSubtitlePrefixLengths.put(track.number, prefixLength);
                }
                return;
            }
            // Non-text-subtitle track: preserve Media3's exact rejection rules.
            if (trackUnsupportedScope != -1L || trackZlibCodecPrivate) {
                long badScope = trackUnsupportedScope != -1L
                        ? trackUnsupportedScope
                        : (trackZlibFrames
                                ? CONTENT_ENCODING_SCOPE_ALL
                                : CONTENT_ENCODING_SCOPE_CODEC_PRIVATE);
                sneakyThrow(ParserException.createForMalformedContainer(
                        "ContentEncodingScope " + badScope + " not supported",
                        /* cause= */ null
                ));
                return;
            }
            if (trackHadExplicitZlibAlgo) {
                sneakyThrow(ParserException.createForMalformedContainer(
                        "ContentCompAlgo 0 not supported",
                        /* cause= */ null
                ));
            }
            return;
        }
        if (trackUnsupportedScope != -1L) {
            sneakyThrow(ParserException.createForMalformedContainer(
                    "ContentEncodingScope " + trackUnsupportedScope + " not supported",
                    /* cause= */ null
            ));
        }
    }

    /**
     * Peeks a Matroska {@code Block} header without advancing the read position.
     *
     * Returns {@code ((long) prefixLength << 32) | (payloadSize & 0xFFFFFFFFL)}
     * when the block belongs to a non-laced zlib-compressed text subtitle track,
     * or {@code 0L} otherwise. Fast-exits after peeking 1 byte for single-byte
     * track numbers belonging to non-zlib tracks (typical video/audio).
     */
    long peekZlibSubtitleBlock(int contentSize, ExtractorInput input) throws IOException {
        input.resetPeekPosition();
        try {
            input.peekFully(blockHeaderPeek, 0, 1);
            int firstByte = blockHeaderPeek[0] & 0xFF;
            if (firstByte == 0) {
                return 0L;
            }
            int vintLength = Integer.numberOfLeadingZeros(firstByte) - 24 + 1;
            if (vintLength < 1 || vintLength > 8 || contentSize <= vintLength + 3) {
                return 0L;
            }
            long trackNumberLong;
            if (vintLength == 1) {
                trackNumberLong = firstByte & 0x7F;
                Integer prefix = zlibSubtitlePrefixLengths.get((int) trackNumberLong);
                if (prefix == null) {
                    return 0L;
                }
                input.peekFully(blockHeaderPeek, 1, 3);
                int flags = blockHeaderPeek[3] & 0xFF;
                if ((flags & 0x06) != 0) {
                    return 0L;
                }
                int payloadSize = contentSize - 4;
                return packPrefixAndPayload(prefix, payloadSize);
            }
            input.peekFully(blockHeaderPeek, 1, vintLength + 2);
            trackNumberLong = firstByte & (0xFF >>> vintLength);
            for (int i = 1; i < vintLength; i++) {
                trackNumberLong = (trackNumberLong << 8) | (blockHeaderPeek[i] & 0xFFL);
            }
            if (trackNumberLong > Integer.MAX_VALUE) {
                return 0L;
            }
            Integer prefix = zlibSubtitlePrefixLengths.get((int) trackNumberLong);
            if (prefix == null) {
                return 0L;
            }
            int flags = blockHeaderPeek[vintLength + 2] & 0xFF;
            if ((flags & 0x06) != 0) {
                return 0L;
            }
            int payloadSize = contentSize - vintLength - 3;
            return packPrefixAndPayload(prefix, payloadSize);
        } finally {
            input.resetPeekPosition();
        }
    }

    private static long packPrefixAndPayload(int prefixLength, int payloadSize) {
        if (prefixLength <= 0 || payloadSize <= 0) return 0L;
        return (((long) prefixLength) << 32) | (payloadSize & 0xFFFFFFFFL);
    }

    void decompressSubtitleSample(int expectedPrefixLength, int compressedPayloadSize) {
        ParsableByteArray sample = getSubtitleSample$lib_ass_media_release();
        if (sample == null
                || sample.getPosition() != 0
                || sample.limit() != expectedPrefixLength + compressedPayloadSize) {
            return;
        }
        byte[] inflated;
        try {
            inflated = inflateZlib(
                    ensureInflateChunkBuffer(),
                    sample.getData(),
                    expectedPrefixLength,
                    compressedPayloadSize,
                    MAX_DECOMPRESSED_SAMPLE_BYTES
            );
        } catch (DataFormatException | IOException error) {
            logDecompressFailureOnce(error);
            // Clear the corrupt compressed payload down to Media3's prefix so downstream
            // commitSampleToOutput / AssTrackOutput sees an empty payload instead of binary
            // garbage without failing playback.
            sample.setPosition(0);
            sample.setLimit(expectedPrefixLength);
            return;
        }
        int newLimit = expectedPrefixLength + inflated.length;
        if (sample.capacity() < newLimit) {
            byte[] resized = new byte[newLimit];
            System.arraycopy(sample.getData(), 0, resized, 0, expectedPrefixLength);
            System.arraycopy(inflated, 0, resized, expectedPrefixLength, inflated.length);
            sample.reset(resized, newLimit);
        } else {
            System.arraycopy(inflated, 0, sample.getData(), expectedPrefixLength, inflated.length);
            sample.setPosition(0);
            sample.setLimit(newLimit);
        }
    }

    static byte[] inflateZlib(
            byte[] chunkBuffer,
            byte[] compressed,
            int offset,
            int length,
            int maxOutputBytes
    ) throws DataFormatException, IOException {
        if (length <= 0) {
            return new byte[0];
        }
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed, offset, length);
            int initialCapacity = Math.min(
                    Math.max(length * 2, 64),
                    Math.min(maxOutputBytes, INITIAL_INFLATE_BUFFER_CAP_BYTES)
            );
            ByteArrayOutputStream out = new ByteArrayOutputStream(initialCapacity);
            int total = 0;
            while (!inflater.finished()) {
                int produced = inflater.inflate(chunkBuffer, 0, chunkBuffer.length);
                if (produced > 0) {
                    if (total + produced > maxOutputBytes) {
                        throw new IOException(
                                "Decompressed Matroska subtitle exceeds " + maxOutputBytes + " bytes"
                        );
                    }
                    out.write(chunkBuffer, 0, produced);
                    total += produced;
                } else if (inflater.needsDictionary()) {
                    throw new DataFormatException("Preset zlib dictionary not supported");
                } else if (inflater.needsInput()) {
                    break;
                } else if (!inflater.finished()) {
                    throw new DataFormatException("Zlib inflater made no progress");
                }
            }
            if (!inflater.finished()) {
                throw new DataFormatException("Truncated zlib stream");
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    static int subtitlePrefixLength(String codecId) {
        if (codecId == null) return 0;
        switch (codecId) {
            case CODEC_ID_ASS:
            case CODEC_ID_SSA:
                return SSA_PREFIX_LENGTH;
            case CODEC_ID_SUBRIP:
                return SUBRIP_PREFIX_LENGTH;
            case CODEC_ID_VTT:
                return VTT_PREFIX_LENGTH;
            default:
                return 0;
        }
    }

    private byte[] ensureInflateChunkBuffer() {
        if (inflateChunkBuffer == null) {
            inflateChunkBuffer = new byte[INFLATE_CHUNK_BYTES];
        }
        return inflateChunkBuffer;
    }

    boolean isZlibSubtitleTrack(int trackNumber) {
        return zlibSubtitlePrefixLengths.containsKey(trackNumber);
    }

    void registerZlibSubtitleTrackForTest(int trackNumber, int prefixLength) {
        zlibSubtitlePrefixLengths.put(trackNumber, prefixLength);
    }

    byte[] currentTrackCodecPrivateForTest() throws ParserException {
        return getCurrentTrack(ID_TRACK_ENTRY).codecPrivate;
    }

    byte[] currentTrackSampleStrippedBytesForTest() throws ParserException {
        return getCurrentTrack(ID_TRACK_ENTRY).sampleStrippedBytes;
    }

    private void clearSafeAttachment() {
        attachmentName = null;
        attachmentMime = null;
        deferredAttachmentData = null;
    }

    static boolean isFontMimeType(String mimeType) {
        if (mimeType == null) return false;
        return FONT_MIME_TYPES.contains(mimeType.trim().toLowerCase(Locale.ROOT));
    }

    private void logDecompressFailureOnce(Throwable error) {
        if (!loggedDecompressFailure) {
            loggedDecompressFailure = true;
            logWarning("Failed to decompress zlib Matroska subtitle block: " + error.getMessage());
        }
    }

    private static void logWarning(String message) {
        try {
            Log.w(TAG, message);
        } catch (RuntimeException ignored) {
            // Pure JVM unit tests do not mock android.util.Log.
        }
    }

    private static final class ByteArrayDataReader implements DataReader {
        private final byte[] bytes;
        private int position = 0;

        ByteArrayDataReader(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (position >= bytes.length) {
                return C.RESULT_END_OF_INPUT;
            }
            int count = Math.min(length, bytes.length - position);
            System.arraycopy(bytes, position, buffer, offset, count);
            position += count;
            return count;
        }
    }

    /**
     * AssMatroskaExtractor (compiled from Kotlin without {@code @Throws})
     * drops the {@code throws IOException} clause from MatroskaExtractor's
     * element callbacks. Rethrowing unwrapped preserves Media3's exact
     * {@link IOException} / {@code EOFException} / {@link ParserException}
     * loader handling.
     */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(Throwable throwable) throws E {
        throw (E) throwable;
    }
}

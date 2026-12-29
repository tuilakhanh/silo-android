package org.siloserver.silo.libass;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;

/**
 * Per-player font and native lifecycle coordinator that fences Media3
 * background extractor callbacks against player teardown and playlist
 * replacement.
 *
 * Keeps native font loading deduplicated across retries/reprepares, enforces
 * single-font and cumulative byte budgets, clears native fonts only when the
 * playlist is replaced after libass was initialized, and guarantees native
 * release runs at most once after retirement.
 */
final class AssFontSession {
    static final int MAX_SINGLE_FONT_BYTES = 16 * 1024 * 1024; // 16 MiB
    static final long MAX_TOTAL_FONT_BYTES = 64L * 1024L * 1024L; // 64 MiB
    static final int MAX_LOADED_FONT_COUNT = 256;
    static final int MAX_FONT_NAME_LENGTH = 512;

    /**
     * What a server font bundle may add, the most the server sends. It is
     * separate from the container's budget: a file with hundreds of fonts uses
     * that up, and the bundle holds the ones its script names.
     */
    static final long MAX_BUNDLE_FONT_BYTES = 32L * 1024L * 1024L; // 32 MiB

    /**
     * Dedicated budget for fonts embedded inline in an ASS script's
     * {@code [Fonts]} section, kept separate from container attachments so an
     * external ASS file with its own embedded fonts still loads alongside an
     * MKV that carries many container attachments.
     */
    static final long MAX_INLINE_FONT_BYTES = 64L * 1024L * 1024L; // 64 MiB

    interface NativeSink {
        void addFont(String name, byte[] data);

        /**
         * Adds a font straight to native libass without buffering in
         * {@code AssHandler.pendingFonts}, used when an ASS subtitle track is
         * definitely being loaded (inline {@code [Fonts]} or server font
         * bundles) so 100+ MiB of decoded fonts never accumulate on the ART heap.
         */
        default void addFontDirectly(String name, byte[] data) {
            addFont(name, data);
        }

        boolean isNativeAssInitialized();

        void clearNativeFonts();

        void release();
    }

    private final NativeSink sink;
    private final int maxSingleFontBytes;
    private final long maxTotalFontBytes;
    private final long maxInlineFontBytes;
    private final long maxOverallFontBytes;
    private final AtomicBoolean retired = new AtomicBoolean(false);
    private final Object lock = new Object();
    private final Set<FontFingerprint> loadedFonts = new HashSet<>();
    private long loadedFontBytes = 0L;
    private long loadedBundleBytes = 0L;
    private long loadedInlineBytes = 0L;
    private long mediaGeneration = 0L;
    private boolean hasFonts = false;

    AssFontSession(NativeSink sink) {
        this(sink, MAX_SINGLE_FONT_BYTES, MAX_TOTAL_FONT_BYTES, MAX_INLINE_FONT_BYTES, Long.MAX_VALUE);
    }

    AssFontSession(NativeSink sink, AssOverlayRenderConfig renderConfig) {
        this(
                sink,
                renderConfig.maxSingleFontBytes(),
                Math.min(MAX_TOTAL_FONT_BYTES, renderConfig.maxOverallFontBytes()),
                renderConfig.maxInlineFontBytes(),
                renderConfig.maxOverallFontBytes()
        );
    }

    AssFontSession(NativeSink sink, int maxSingleFontBytes, long maxTotalFontBytes) {
        this(sink, maxSingleFontBytes, maxTotalFontBytes, MAX_INLINE_FONT_BYTES, Long.MAX_VALUE);
    }

    AssFontSession(
            NativeSink sink,
            int maxSingleFontBytes,
            long maxTotalFontBytes,
            long maxInlineFontBytes,
            long maxOverallFontBytes
    ) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.maxSingleFontBytes = maxSingleFontBytes;
        this.maxTotalFontBytes = maxTotalFontBytes;
        this.maxInlineFontBytes = maxInlineFontBytes;
        this.maxOverallFontBytes = maxOverallFontBytes;
    }

    boolean isRetired() {
        return retired.get();
    }

    long currentMediaGeneration() {
        synchronized (lock) {
            return mediaGeneration;
        }
    }

    boolean isCurrentGeneration(long expectedGeneration) {
        synchronized (lock) {
            return !retired.get() && expectedGeneration == mediaGeneration;
        }
    }

    int maxSingleFontBytes() {
        return maxSingleFontBytes;
    }

    long remainingFontBudgetBytes() {
        synchronized (lock) {
            if (retired.get()) return 0L;
            long categoryRemaining = Math.max(0L, maxTotalFontBytes - loadedFontBytes);
            long overallRemaining = Math.max(0L, maxOverallFontBytes - totalLoadedBytes());
            return Math.min(categoryRemaining, overallRemaining);
        }
    }

    private long totalLoadedBytes() {
        return loadedFontBytes + loadedBundleBytes + loadedInlineBytes;
    }

    private boolean fitsOverallBudget(int fontLength) {
        return fontLength <= maxOverallFontBytes - totalLoadedBytes();
    }

    /**
     * Records and forwards a font attachment if this session is still active,
     * the caller's media generation matches, the font fits the single-font and
     * cumulative budgets, and the exact font payload has not already been
     * loaded in this generation.
     *
     * Retries or reprepares that see an already-loaded font return {@code false}
     * without re-uploading to libass or double-charging the cumulative budget.
     */
    boolean addFontIfCurrent(long expectedGeneration, String name, byte[] data) {
        if (!isLoadable(name, data)) return false;
        FontFingerprint fingerprint = FontFingerprint.of(name, data);
        synchronized (lock) {
            if (expectedGeneration != mediaGeneration
                    || loadedFontBytes + data.length > maxTotalFontBytes
                    || !fitsOverallBudget(data.length)
                    || !addIfNew(fingerprint, name, data)) {
                return false;
            }
            loadedFontBytes += data.length;
            return true;
        }
    }

    /**
     * {@link #addFontIfCurrent} for a font from the server's bundle, which has
     * a budget of its own.
     */
    boolean addBundleFontIfCurrent(long expectedGeneration, String name, byte[] data) {
        if (!isLoadable(name, data)) return false;
        FontFingerprint fingerprint = FontFingerprint.of(name, data);
        synchronized (lock) {
            if (expectedGeneration != mediaGeneration
                    || loadedBundleBytes + data.length > MAX_BUNDLE_FONT_BYTES
                    || !fitsOverallBudget(data.length)
                    || !addIfNew(fingerprint, name, data, /* directToNative= */ true)) {
                return false;
            }
            loadedBundleBytes += data.length;
            return true;
        }
    }

    /**
     * {@link #addFontIfCurrent} for a font extracted from an ASS script's
     * inline {@code [Fonts]} section, with its own cumulative budget bounded by
     * the device tier's overall font ceiling.
     */
    boolean addInlineFontIfCurrent(long expectedGeneration, String name, byte[] data) {
        if (!isLoadable(name, data)) return false;
        FontFingerprint fingerprint = FontFingerprint.of(name, data);
        synchronized (lock) {
            if (expectedGeneration != mediaGeneration
                    || loadedInlineBytes + data.length > maxInlineFontBytes
                    || !fitsOverallBudget(data.length)
                    || !addIfNew(fingerprint, name, data, /* directToNative= */ true)) {
                return false;
            }
            loadedInlineBytes += data.length;
            return true;
        }
    }

    /**
     * Records that libass may have extracted inline fonts natively (for
     * example from a Matroska track header) so {@link #onPlaylistReplaced()}
     * still clears native fonts on media change.
     */
    void noteExternalNativeFontsLoaded(long expectedGeneration) {
        synchronized (lock) {
            if (retired.get() || expectedGeneration != mediaGeneration) return;
            hasFonts = true;
        }
    }

    private boolean isLoadable(String name, byte[] data) {
        return name != null && !name.isEmpty() && name.length() <= MAX_FONT_NAME_LENGTH
                && data != null && data.length > 0 && data.length <= maxSingleFontBytes;
    }

    /** Call with {@link #lock} held. */
    private boolean addIfNew(FontFingerprint fingerprint, String name, byte[] data) {
        return addIfNew(fingerprint, name, data, /* directToNative= */ false);
    }

    /** Call with {@link #lock} held. */
    private boolean addIfNew(
            FontFingerprint fingerprint,
            String name,
            byte[] data,
            boolean directToNative
    ) {
        if (retired.get()
                || loadedFonts.size() >= MAX_LOADED_FONT_COUNT
                || loadedFonts.contains(fingerprint)) {
            return false;
        }
        if (directToNative) {
            sink.addFontDirectly(name, data);
        } else {
            sink.addFont(name, data);
        }
        loadedFonts.add(fingerprint);
        hasFonts = true;
        return true;
    }

    /**
     * Advances the media generation and clears font tracking when the playlist
     * is replaced or cleared. Native {@code clearFont()} runs only if fonts
     * were added and libass was already initialized, preserving lazy native
     * startup for non-ASS media.
     */
    void onPlaylistReplaced() {
        synchronized (lock) {
            if (retired.get()) return;
            mediaGeneration += 1L;
            boolean shouldClearNative = hasFonts && sink.isNativeAssInitialized();
            loadedFonts.clear();
            loadedFontBytes = 0L;
            loadedBundleBytes = 0L;
            loadedInlineBytes = 0L;
            hasFonts = false;
            if (shouldClearNative) {
                sink.clearNativeFonts();
            }
        }
    }

    /**
     * Marks this session retired and releases underlying native resources once.
     */
    void retire() {
        if (!retired.compareAndSet(false, true)) return;
        synchronized (lock) {
            mediaGeneration += 1L;
            loadedFonts.clear();
            loadedFontBytes = 0L;
            loadedBundleBytes = 0L;
            loadedInlineBytes = 0L;
            hasFonts = false;
            sink.release();
        }
    }

    private static final class FontFingerprint {
        private final String name;
        private final int length;
        private final long crc32;

        private FontFingerprint(String name, int length, long crc32) {
            this.name = name;
            this.length = length;
            this.crc32 = crc32;
        }

        static FontFingerprint of(String name, byte[] data) {
            CRC32 crc = new CRC32();
            crc.update(data, 0, data.length);
            return new FontFingerprint(name, data.length, crc.getValue());
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof FontFingerprint)) return false;
            FontFingerprint that = (FontFingerprint) other;
            return length == that.length
                    && crc32 == that.crc32
                    && name.equals(that.name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, length, crc32);
        }
    }
}

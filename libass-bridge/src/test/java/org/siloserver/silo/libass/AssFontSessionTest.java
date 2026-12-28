package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AssFontSessionTest {

    private static final class RecordingSink implements AssFontSession.NativeSink {
        boolean nativeAssInitialized = false;
        int clearNativeFontCalls = 0;
        int releaseCalls = 0;

        @Override
        public void addFont(String name, byte[] data) {
        }

        @Override
        public boolean isNativeAssInitialized() {
            return nativeAssInitialized;
        }

        @Override
        public void clearNativeFonts() {
            clearNativeFontCalls += 1;
        }

        @Override
        public void release() {
            releaseCalls += 1;
        }
    }

    @Test
    public void playlistReplaceAdvancesGenerationAndClearsNativeFontsLazily() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(sink);
        long gen0 = session.currentMediaGeneration();

        // Non-ASS MKV: fonts buffered while native Ass was never initialized.
        sink.nativeAssInitialized = false;
        assertTrue(session.addFontIfCurrent(gen0, "unused.ttf", new byte[] {1, 2, 3}));
        session.onPlaylistReplaced();
        assertEquals(0, sink.clearNativeFontCalls);

        // Stale gen0 callback is rejected after playlist replacement.
        assertFalse(session.addFontIfCurrent(gen0, "late.ttf", new byte[] {4, 5, 6}));

        // ASS MKV: native Ass initialized -> next playlist replacement clears native fonts.
        long gen1 = session.currentMediaGeneration();
        assertTrue(gen1 > gen0);
        sink.nativeAssInitialized = true;
        assertTrue(session.addFontIfCurrent(gen1, "anime.ttf", new byte[] {1, 2, 3}));
        session.onPlaylistReplaced();
        assertEquals(1, sink.clearNativeFontCalls);

        // Another playlist replacement with no fonts added does not call clearFont() again.
        session.onPlaylistReplaced();
        assertEquals(1, sink.clearNativeFontCalls);
    }

    @Test
    public void retireReleasesOnceAndBlocksSubsequentCallbacks() {
        RecordingSink sink = new RecordingSink();
        sink.nativeAssInitialized = true;
        AssFontSession session = new AssFontSession(sink);
        long gen = session.currentMediaGeneration();

        assertTrue(session.addFontIfCurrent(gen, "a.ttf", new byte[] {1, 2}));
        session.retire();
        session.retire();

        assertTrue(session.isRetired());
        assertEquals(1, sink.releaseCalls);
        assertEquals(0L, session.remainingFontBudgetBytes());
        assertFalse(session.addFontIfCurrent(gen, "b.ttf", new byte[] {3, 4}));
        assertFalse(session.addFontIfCurrent(session.currentMediaGeneration(), "c.ttf", new byte[] {5, 6}));

        session.onPlaylistReplaced();
        assertEquals(0, sink.clearNativeFontCalls);
    }

    @Test
    public void inlineFontsUseDedicatedBudgetDeduplicateAndTriggerClearOnPlaylistReplace() {
        RecordingSink sink = new RecordingSink();
        sink.nativeAssInitialized = true;
        AssFontSession session = new AssFontSession(sink, /* maxSingleFontBytes= */ 16, /* maxTotalFontBytes= */ 8);
        long gen = session.currentMediaGeneration();

        // Exhaust container budget completely.
        assertTrue(session.addFontIfCurrent(gen, "mkv.ttf", new byte[] {1, 2, 3, 4, 5, 6, 7, 8}));
        assertFalse(session.addFontIfCurrent(gen, "mkv2.ttf", new byte[] {9}));

        // Inline [Fonts] still fits under its separate budget and deduplicates retries.
        byte[] inlineData = new byte[] {10, 20, 30, 40};
        assertTrue(session.addInlineFontIfCurrent(gen, "inline.ttf", inlineData));
        assertFalse(session.addInlineFontIfCurrent(gen, "inline.ttf", inlineData));

        // Playlist replacement clears native fonts even if only inline fonts were loaded.
        session.onPlaylistReplaced();
        assertEquals(1, sink.clearNativeFontCalls);

        long gen2 = session.currentMediaGeneration();
        session.noteExternalNativeFontsLoaded(gen2);
        session.onPlaylistReplaced();
        assertEquals(2, sink.clearNativeFontCalls);
    }

    @Test
    public void overallTierBudgetCapsCombinedContainerBundleAndInlineFonts() {
        RecordingSink sink = new RecordingSink();
        AssFontSession session = new AssFontSession(
                sink,
                /* maxSingleFontBytes= */ 16,
                /* maxTotalFontBytes= */ 16,
                /* maxInlineFontBytes= */ 16,
                /* maxOverallFontBytes= */ 12
        );
        long gen = session.currentMediaGeneration();

        assertTrue(session.addFontIfCurrent(gen, "a.ttf", new byte[6]));
        assertEquals(6L, session.remainingFontBudgetBytes());
        assertTrue(session.addInlineFontIfCurrent(gen, "b.ttf", new byte[4]));
        assertEquals(2L, session.remainingFontBudgetBytes());
        // 3 bytes exceeds remaining overall budget (2 bytes) across all categories.
        assertFalse(session.addBundleFontIfCurrent(gen, "c.ttf", new byte[3]));
        assertFalse(session.addInlineFontIfCurrent(gen, "d.ttf", new byte[3]));
        assertTrue(session.addBundleFontIfCurrent(gen, "e.ttf", new byte[2]));
        assertEquals(0L, session.remainingFontBudgetBytes());
    }

    @Test
    public void inlineAndBundleFontsUseDirectNativeSinkWhileContainerFontsStayLazy() {
        int[] lazyCalls = new int[1];
        int[] directCalls = new int[1];
        AssFontSession.NativeSink sink = new AssFontSession.NativeSink() {
            @Override
            public void addFont(String name, byte[] data) {
                lazyCalls[0]++;
            }

            @Override
            public void addFontDirectly(String name, byte[] data) {
                directCalls[0]++;
            }

            @Override
            public boolean isNativeAssInitialized() {
                return directCalls[0] > 0;
            }

            @Override
            public void clearNativeFonts() {
            }

            @Override
            public void release() {
            }
        };
        AssFontSession session = new AssFontSession(sink);
        long gen = session.currentMediaGeneration();

        assertTrue(session.addFontIfCurrent(gen, "mkv.ttf", new byte[] {1, 2}));
        assertEquals(1, lazyCalls[0]);
        assertEquals(0, directCalls[0]);

        assertTrue(session.addInlineFontIfCurrent(gen, "inline.ttf", new byte[] {3, 4}));
        assertTrue(session.addBundleFontIfCurrent(gen, "bundle.ttf", new byte[] {5, 6}));
        assertEquals(1, lazyCalls[0]);
        assertEquals(2, directCalls[0]);
    }
}

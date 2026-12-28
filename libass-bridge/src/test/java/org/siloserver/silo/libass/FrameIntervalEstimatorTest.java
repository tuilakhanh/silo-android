package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class FrameIntervalEstimatorTest {

    @Test
    public void recovers23976FpsFromQuantizedMatroskaMillisecondTimestamps() {
        FrameIntervalEstimator estimator = new FrameIntervalEstimator();
        assertFalse(estimator.hasEstimate());

        // Typical MKV millisecond quantization of 23.976fps: 42ms, 42ms, 41ms repeating.
        long ptsUs = 0L;
        estimator.observe(ptsUs);
        long[] pattern = new long[] {42_000L, 42_000L, 41_000L};
        for (int i = 0; i < 24; i++) {
            ptsUs += pattern[i % pattern.length];
            estimator.observe(ptsUs);
        }

        assertTrue(estimator.hasEstimate());
        // Average of (42, 42, 41) ms = 41_667 us (within 100us of true 41_708us).
        assertEquals(41_667L, estimator.intervalUs(), 100.0);
        assertTrue(estimator.matchToleranceUs() >= 2_000L);
        assertTrue(estimator.matchToleranceUs() <= 12_000L);
    }

    @Test
    public void ignoresPauseGapAndSingleDroppedFrameOutlier() {
        FrameIntervalEstimator estimator = new FrameIntervalEstimator();
        long ptsUs = 0L;
        estimator.observe(ptsUs);
        // 10 steady 60fps frames (16_667us).
        for (int i = 0; i < 10; i++) {
            ptsUs += 16_667L;
            estimator.observe(ptsUs);
        }
        // Single dropped frame (33_334us) + 2s pause gap (2_000_000us).
        ptsUs += 33_334L;
        estimator.observe(ptsUs);
        ptsUs += 2_000_000L;
        estimator.observe(ptsUs);
        // More 60fps frames.
        for (int i = 0; i < 6; i++) {
            ptsUs += 16_667L;
            estimator.observe(ptsUs);
        }

        assertEquals(16_667L, estimator.intervalUs(), 50.0);
    }

    @Test
    public void backwardJumpResetsWindowCleanly() {
        FrameIntervalEstimator estimator = new FrameIntervalEstimator();
        long ptsUs = 1_000_000L;
        for (int i = 0; i < 6; i++) {
            estimator.observe(ptsUs);
            ptsUs += 33_333L;
        }
        assertTrue(estimator.hasEstimate());
        assertEquals(33_333L, estimator.intervalUs(), 50.0);

        // Seek backward to 200ms.
        estimator.observe(200_000L);
        assertFalse(estimator.hasEstimate());
    }
}

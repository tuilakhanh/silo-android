package org.siloserver.silo.libass;

import java.util.Arrays;

/**
 * Estimates the true video frame interval in microseconds from observed
 * presentation timestamps, filtering out seeks, pauses, and dropped-frame
 * outliers.
 *
 * <p>Matroska containers typically quantize 23.976fps timestamps to whole
 * milliseconds ({@code 42ms, 42ms, 41ms}). Averaging the inliers around the
 * rolling median recovers the true {@code 41_708us} cadence so lookahead
 * predictions stay aligned over multi-second windows.
 */
final class FrameIntervalEstimator {

    static final long DEFAULT_INTERVAL_US = 41_667L; // ~24 fps fallback
    static final long MIN_VALID_DELTA_US = 4_000L;   // 250 fps ceiling
    static final long MAX_VALID_DELTA_US = 200_000L; // 5 fps floor
    static final int WINDOW_SIZE = 24;
    static final int MIN_SAMPLES_FOR_ESTIMATE = 3;

    private static final double INLIER_BAND = 0.35;

    private final long[] deltas = new long[WINDOW_SIZE];
    private final long[] sortScratch = new long[WINDOW_SIZE];
    private int count = 0;
    private int writeIndex = 0;
    private long lastPtsUs = Long.MIN_VALUE;
    private long estimatedIntervalUs = DEFAULT_INTERVAL_US;

    /** Resets all accumulated samples (e.g. on seek, track change, or media transition). */
    synchronized void reset() {
        count = 0;
        writeIndex = 0;
        lastPtsUs = Long.MIN_VALUE;
        estimatedIntervalUs = DEFAULT_INTERVAL_US;
    }

    /**
     * Records a newly observed video frame PTS in microseconds and updates the
     * rolling interval estimate.
     */
    synchronized void observe(long ptsUs) {
        if (lastPtsUs == Long.MIN_VALUE) {
            lastPtsUs = ptsUs;
            return;
        }
        long delta = ptsUs - lastPtsUs;
        lastPtsUs = ptsUs;

        if (delta <= 0L) {
            // Backward jump (seek or loop): drop stale samples but keep lastPtsUs.
            count = 0;
            writeIndex = 0;
            estimatedIntervalUs = DEFAULT_INTERVAL_US;
            return;
        }
        if (delta < MIN_VALID_DELTA_US || delta > MAX_VALID_DELTA_US) {
            // Ignore pause/rebuffer gaps or duplicate sub-4ms timestamps without discarding history.
            return;
        }

        deltas[writeIndex] = delta;
        writeIndex = (writeIndex + 1) % WINDOW_SIZE;
        if (count < WINDOW_SIZE) {
            count++;
        }
        recomputeEstimate();
    }

    synchronized boolean hasEstimate() {
        return count >= MIN_SAMPLES_FOR_ESTIMATE;
    }

    synchronized long intervalUs() {
        return estimatedIntervalUs;
    }

    /**
     * Matching tolerance around a predicted PTS so quantized container
     * timestamps (e.g. 1ms Matroska rounding) still hit the prerender queue.
     */
    synchronized long matchToleranceUs() {
        long halfStep = estimatedIntervalUs / 3L;
        return Math.max(2_000L, Math.min(12_000L, halfStep));
    }

    private void recomputeEstimate() {
        if (count < MIN_SAMPLES_FOR_ESTIMATE) {
            estimatedIntervalUs = DEFAULT_INTERVAL_US;
            return;
        }
        System.arraycopy(deltas, 0, sortScratch, 0, count);
        Arrays.sort(sortScratch, 0, count);
        long median = sortScratch[count / 2];

        long low = (long) Math.floor(median * (1.0 - INLIER_BAND));
        long high = (long) Math.ceil(median * (1.0 + INLIER_BAND));
        long sum = 0L;
        int inliers = 0;
        for (int i = 0; i < count; i++) {
            long d = deltas[i];
            if (d >= low && d <= high) {
                sum += d;
                inliers++;
            }
        }
        estimatedIntervalUs = inliers > 0 ? Math.round((double) sum / inliers) : median;
    }
}

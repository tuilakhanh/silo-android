package org.siloserver.silo.libass;

import android.content.Context;
import android.graphics.PixelFormat;
import android.media.MediaFormat;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import io.github.peerless2012.ass.media.AssHandler;

/**
 * Translucent media-overlay {@link SurfaceView} that drives libass directly
 * from ExoPlayer's {@link VideoFrameMetadataListener} so every subtitle frame
 * is rasterized for the exact decoded video frame PTS and presented on the
 * exact same vsync via {@code EGLExt.eglPresentationTimeANDROID}.
 */
@UnstableApi
final class FrameSyncedAssOverlayView extends SurfaceView implements SurfaceHolder.Callback {

    private static final long TEARDOWN_TIMEOUT_MS = 1_500L;
    private static final long BUFFERED_POSITION_POLL_MS = 250L;

    private final AssHandler assHandler;
    private final AssOverlayRenderConfig renderConfig;
    private final LongSupplier subtitleOffsetUs;
    private final Runnable onFatalGlFailure;
    private final OverlayFrameStats stats = new OverlayFrameStats();
    private final AtomicLong lastVideoPtsUs = new AtomicLong(C.TIME_UNSET);
    private final AtomicLong bufferedPositionUs = new AtomicLong(0L);
    private final AtomicBoolean playing = new AtomicBoolean(false);
    private final AtomicBoolean reducedPowerMode = new AtomicBoolean(false);

    private ExoPlayer attachedPlayer;
    private AssGlDisplayThread displayThread;
    private int fixedSurfaceWidth = 0;
    private int fixedSurfaceHeight = 0;
    private float brightness = 1f;
    private float liftScale = 1f;
    private boolean overlayHidden = false;
    private boolean detached = false;
    private boolean pollingBufferedPosition = false;

    private final Runnable bufferedPositionPoller = new Runnable() {
        @Override
        public void run() {
            ExoPlayer player = attachedPlayer;
            if (detached || player == null || !playing.get()) {
                pollingBufferedPosition = false;
                return;
            }
            long bufferedMs = player.getBufferedPosition();
            if (bufferedMs >= 0L) {
                bufferedPositionUs.set(bufferedMs * 1000L);
            }
            postDelayed(this, BUFFERED_POSITION_POLL_MS);
        }
    };

    private final VideoFrameMetadataListener frameMetadataListener = new VideoFrameMetadataListener() {
        @Override
        public void onVideoFrameAboutToBeRendered(
                long presentationTimeUs,
                long releaseTimeNs,
                Format format,
                @Nullable MediaFormat mediaFormat
        ) {
            lastVideoPtsUs.set(presentationTimeUs);
            AssGlDisplayThread thread = displayThread;
            if (thread != null) {
                thread.requestFrame(presentationTimeUs, releaseTimeNs, false);
            }
        }
    };

    private final Player.Listener playerStateListener = new Player.Listener() {
        @Override
        public void onTracksChanged(Tracks tracks) {
            invalidateAndRedrawCurrentPosition();
        }

        @Override
        public void onPositionDiscontinuity(
                Player.PositionInfo oldPosition,
                Player.PositionInfo newPosition,
                int reason
        ) {
            lastVideoPtsUs.set(Math.max(0L, newPosition.positionMs) * 1000L);
            invalidateAndRedrawCurrentPosition();
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            playing.set(isPlaying);
            if (isPlaying) {
                startBufferedPositionPolling();
            } else {
                stopBufferedPositionPolling();
                redrawCurrentPosition(false);
            }
        }
    };

    FrameSyncedAssOverlayView(
            Context context,
            AssHandler assHandler,
            AssOverlayRenderConfig renderConfig,
            LongSupplier subtitleOffsetUs,
            Runnable onFatalGlFailure
    ) {
        super(context);
        this.assHandler = Objects.requireNonNull(assHandler, "assHandler");
        this.renderConfig = Objects.requireNonNull(renderConfig, "renderConfig");
        this.subtitleOffsetUs = Objects.requireNonNull(subtitleOffsetUs, "subtitleOffsetUs");
        this.onFatalGlFailure = onFatalGlFailure;

        setZOrderMediaOverlay(true);
        SurfaceHolder holder = getHolder();
        holder.setFormat(PixelFormat.TRANSLUCENT);
        holder.addCallback(this);
        setWillNotDraw(true);
    }

    void bindPlayer(@Nullable ExoPlayer player) {
        if (attachedPlayer == player) return;
        unbindPlayer();
        if (player == null || detached) return;
        attachedPlayer = player;
        playing.set(player.isPlaying());
        long bufferedMs = player.getBufferedPosition();
        bufferedPositionUs.set(bufferedMs >= 0L ? bufferedMs * 1000L : 0L);
        player.setVideoFrameMetadataListener(frameMetadataListener);
        player.addListener(playerStateListener);
        if (playing.get()) {
            startBufferedPositionPolling();
        }
        redrawCurrentPosition(true);
    }

    void unbindPlayer() {
        stopBufferedPositionPolling();
        playing.set(false);
        bufferedPositionUs.set(0L);
        ExoPlayer player = attachedPlayer;
        attachedPlayer = null;
        if (player != null) {
            player.clearVideoFrameMetadataListener(frameMetadataListener);
            player.removeListener(playerStateListener);
        }
    }

    String getStatsSummary() {
        return stats.formatSummary();
    }

    void setBrightness(float scale) {
        brightness = scale;
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.setBrightness(scale);
        }
    }

    /**
     * Scales the rendered ASS canvas around its top-center pivot inside the GL
     * vertex shader so TV controls-lift works cleanly on {@link SurfaceView}
     * without re-rasterizing libass or clipping bottom lines.
     */
    void setLiftScale(float scale) {
        float clamped = Float.isNaN(scale) ? 1f : Math.max(0f, Math.min(1f, scale));
        if (clamped == liftScale) return;
        liftScale = clamped;
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.setLiftScale(clamped);
        }
    }

    void setOverlayHidden(boolean hidden) {
        overlayHidden = hidden;
        setVisibility(hidden ? INVISIBLE : VISIBLE);
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.setHidden(hidden);
        }
    }

    /**
     * Pauses speculative lookahead prerendering while in Picture-in-Picture so
     * a small floating window does not burn background CPU/VRAM, then resumes
     * and redraws immediately upon returning to full screen.
     */
    void setReducedPowerMode(boolean reduced) {
        if (reducedPowerMode.getAndSet(reduced) == reduced) return;
        if (reduced) {
            AssGlDisplayThread thread = displayThread;
            if (thread != null) {
                thread.invalidateContent();
            }
        } else {
            invalidateAndRedrawCurrentPosition();
        }
    }

    void notifySubtitleOffsetChanged() {
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.invalidateContent();
        }
        post(this::invalidateAndRedrawCurrentPosition);
    }

    void notifyScriptLoaded() {
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.invalidateContent();
        }
        post(this::invalidateAndRedrawCurrentPosition);
    }

    void releaseOverlay() {
        detached = true;
        unbindPlayer();
        stopDisplayThread();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        AssOverlayRenderConfig.RenderSize capped = renderConfig.computeRenderSize(w, h);
        if (capped.width > 0 && capped.height > 0
                && (capped.width != fixedSurfaceWidth || capped.height != fixedSurfaceHeight)) {
            fixedSurfaceWidth = capped.width;
            fixedSurfaceHeight = capped.height;
            getHolder().setFixedSize(capped.width, capped.height);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (detached) return;
        Surface surface = holder.getSurface();
        if (surface == null || !surface.isValid()) return;
        AssOverlayRenderConfig.RenderSize initial = resolveInitialSurfaceSize();
        startDisplayThread(surface, initial.width, initial.height);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (detached || width <= 0 || height <= 0) return;
        AssGlDisplayThread thread = displayThread;
        if (thread == null) {
            Surface surface = holder.getSurface();
            if (surface != null && surface.isValid()) {
                startDisplayThread(surface, width, height);
            }
            return;
        }
        thread.onSurfaceResized(width, height);
        redrawCurrentPosition(true);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        stopDisplayThread();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopDisplayThread();
    }

    private AssOverlayRenderConfig.RenderSize resolveInitialSurfaceSize() {
        if (fixedSurfaceWidth > 0 && fixedSurfaceHeight > 0) {
            return new AssOverlayRenderConfig.RenderSize(fixedSurfaceWidth, fixedSurfaceHeight);
        }
        return renderConfig.computeRenderSize(getWidth(), getHeight());
    }

    private void startDisplayThread(Surface surface, int width, int height) {
        stopDisplayThread();
        stats.reset();
        Runnable fatalCallback = () -> post(() -> {
            if (!detached && onFatalGlFailure != null) {
                onFatalGlFailure.run();
            }
        });
        AssGlDisplayThread[] threadHolder = new AssGlDisplayThread[1];
        AssGlDisplayThread.FrameSource frameSource = new AssPrerenderThread(
                assHandler,
                renderConfig,
                subtitleOffsetUs,
                bufferedPositionUs::get,
                playing::get,
                reducedPowerMode::get,
                textureIds -> {
                    AssGlDisplayThread active = threadHolder[0];
                    if (active != null) {
                        active.enqueueTextureDelete(textureIds);
                    }
                },
                stats
        );
        AssGlDisplayThread thread = new AssGlDisplayThread(
                surface,
                width,
                height,
                brightness,
                liftScale,
                overlayHidden,
                frameSource,
                subtitleOffsetUs,
                fatalCallback
        );
        threadHolder[0] = thread;
        displayThread = thread;
        thread.startAndInit();
        redrawCurrentPosition(true);
    }

    private void startBufferedPositionPolling() {
        if (pollingBufferedPosition || detached) return;
        pollingBufferedPosition = true;
        post(bufferedPositionPoller);
    }

    private void stopBufferedPositionPolling() {
        pollingBufferedPosition = false;
        removeCallbacks(bufferedPositionPoller);
    }

    private void stopDisplayThread() {
        AssGlDisplayThread thread = displayThread;
        displayThread = null;
        if (thread != null) {
            thread.releaseBlocking(TEARDOWN_TIMEOUT_MS);
        }
    }

    private void invalidateAndRedrawCurrentPosition() {
        AssGlDisplayThread thread = displayThread;
        if (thread != null) {
            thread.invalidateContent();
        }
        redrawCurrentPosition(true);
    }

    private void redrawCurrentPosition(boolean forceFresh) {
        AssGlDisplayThread thread = displayThread;
        if (thread == null) return;
        long ptsUs = resolveCurrentPtsUs();
        if (ptsUs != C.TIME_UNSET) {
            thread.requestFrame(ptsUs, C.TIME_UNSET, forceFresh);
        }
    }

    private long resolveCurrentPtsUs() {
        ExoPlayer player = attachedPlayer;
        if (player != null) {
            long posMs = player.getCurrentPosition();
            if (posMs >= 0L) {
                return posMs * 1000L;
            }
        }
        return lastVideoPtsUs.get();
    }
}

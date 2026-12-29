# Frame-Accurate ASS Subtitle Rendering: Research, Evaluation, and Plan

Status: **Stages 0–3 implemented on Silo Android** (pure Java 21 inside `:libass-bridge` over pinned `ass-media:0.5.1` / `ass-kt:0.5.1`, preserving `AGPL-3.0-or-later` + `PLATFORM-EXCEPTION.md`). On-device phone and Android TV hardware qualification remains pending.

This document evaluates how [`Gladtbam/koi-tv`](https://github.com/Gladtbam/koi-tv)
achieves frame-accurate `libass` subtitle rendering on Android without breaking
hardware HDR or Dolby Vision video pipelines, records the full technical lineage
and licensing boundary for proper attribution, assesses feasibility, performance,
and core-complexity trade-offs in Silo Android, and outlines a phased
implementation plan.

It complements the [Media3-only player architecture](01-media3-only-player-architecture.md)
and [reference implementation review](03-reference-implementation-review.md).
Evidence boundaries from [the playback README](README.md#evidence-boundary) apply:
device smoothness, VSync lock, and HDR/DV outcomes remain unproven until
validated on target phone and Android TV hardware.

---

## 1. Current State and Root Cause in Silo Android

Silo Android runs a single Media3 ExoPlayer engine (`1.11.0`) with two subtitle
rendering pipelines sharing `PlayerView.subtitleView`:

1. **`libass` overlay** (`:libass-bridge` wrapping `io.github.peerless2012:ass-media:0.5.1`
   and `ass-kt:0.5.1`):
   - `LibassBridge` configures `AssRenderType.OVERLAY_OPEN_GL` on Android 10+
     (API 29+) and `AssRenderType.OVERLAY_CANVAS` below API 29, attaching
     `ass-media`'s `AssSubtitleView` (`TextureView` / Canvas `View`) as child 0
     of Media3's `SubtitleView`.
   - `SiloLibassRenderer` extends `NoSampleRenderer`, subtracts a hardcoded
     `1_000_000_000_000L` offset and `SubtitleOffsetHolder.getOffsetUs()`, and
     calls `AssHandler.setVideoTime(...)`.
   - Embedded MKV tracks use `SafeAssMatroskaExtractor` (hardened subclass of
     `AssMatroskaExtractor`); external/sidecar `.ass` tracks use Media3's
     `SubtitleExtractor` + `AssSubtitleParserFactory` + `SubtitleFontBundleLoader`.
2. **Media3 plain-text pipeline** (`DefaultSubtitleParserFactory` -> `Cue` ->
   `SubtitleView`), used for SRT/VTT/TTML/bitmap tracks, secondary subtitles
   (`SecondarySubtitleLoader`), and ASS fallback paths (`probeNativeRuntime`
   failure, `probeMatroskaIntegration` failure for embedded MKV ASS, handler
   retirement races, or server-converted `.vtt` / HLS subtitle renditions).

### Why Silo's current `libass` overlay cannot be frame-accurate

Inspecting `io.github.peerless2012:ass-media:0.5.1` alongside `LibassBridge`
pinpoints four compounding causes of frame drift:

1. **Clocking from ExoPlayer's render loop, not video frames**:
   `SiloLibassRenderer` (`NoSampleRenderer.render(positionUs, elapsedRealtimeUs)`)
   reads ExoPlayer's internal playback clock rather than the actual presentation
   timestamp (`presentationTimeUs`) and display release time (`releaseTimeNs`)
   of the video frame being presented by `MediaCodecVideoRenderer`.
2. **Hardcoded 3:1 update decimation inside `ass-media:0.5.1`**:
   `AssHandler.videoTime` drops two out of every three updates (`videoFramePeriod = 3`),
   so `videoTimeCallback` fires at an arbitrary ~30 ms phase completely unaligned
   with video frame boundaries.
3. **`TextureView` composition latency without presentation timestamps**:
   `AssSubtitleTextureView` renders onto a `TextureView` (routed through Android's
   View/HWUI pipeline) and calls `eglSwapBuffers` immediately on completion
   without `EGLExt.eglPresentationTimeANDROID`. SurfaceFlinger composites the
   video `SurfaceView` and the subtitle `TextureView` on independent VSyncs,
   producing 1-2+ frames (~16-50 ms) of visible drift on scene cuts and
   frame-snapped signs.
4. **Unbounded render resolution and cache defaults**:
   `LibassBridge` constructs `new AssHandlerConfig()` with defaults
   (`cacheSize = 128` MiB, `maxRenderPixels = 0`), meaning high-resolution
   surfaces rasterize at full dimensions with no device-tier cache cap and no
   overload protection on low-RAM TV boxes.

Secondary gaps noted during the audit (independent of the overlay rewrite):

- `VideoBackendCapabilities.media3()` hardcodes
  `subtitleRendering = SubtitleRendering.Media3Text`, so Playback Stats always
  reports `Media3Text` even when `libass` renders ASS.
- `PlaybackCapabilityDetector` sets `assStyling = libassRendering` on
  `DELIVERY_CLASS_HLS` but leaves `fontAttachments` at its default `false` even
  though `SubtitleFontBundleLoader` now supports font bundles for sidecar ASS.

---

## 2. Reference Architecture: `Gladtbam/koi-tv`

Reviewed snapshot: [`Gladtbam/koi-tv`](https://github.com/Gladtbam/koi-tv) on
2026-12-28 (key commits `70f6194f37`, `61264dbf3e`, `5123663a6e`, `8bb5157957`,
`e2be14f486`).

Koi TV achieves frame-accurate ASS rendering on Android TV — including low-end
devices — **without** using Media3 `GlEffect` / `VideoFrameProcessor` (which
would break hardware Dolby Vision, restrict HDR to API 33+ 16-bit GL pipelines,
and add a full-frame GPU pass at 4K60). Instead, it keeps `peerless2012/ass-media`
for parsing/extraction (`AssHandler`, `AssTrack`, `AssRender`, `AssMatroskaExtractor`)
and replaces only the presentation layer (`AssSubtitleView` + `NoSampleRenderer`)
with five coordinated components:

```text
MediaCodecVideoRenderer
  │ VideoFrameMetadataListener(presentationTimeUs, releaseTimeNs)
  ▼
AssOverlayView (transparent SurfaceView, setZOrderMediaOverlay(true))
  │ requestFrame(ptsUs, releaseTimeNs)
  ▼
AssOverlayRenderer (HandlerThread, EGLDisplay + EGLContext + EGLSurface)
  ├── take(ptsUs) ◄── SubtitleFrameQueue (ref-counted GL textures, 8-24 MiB cap)
  │                         ▲
  │                         │ Shared EGLContext + glFinish()
  │                   AssPrerenderer (background thread)
  │                     ├── FrameIntervalEstimator (median+mean PTS delta)
  │                     ├── AssRender.renderFrame(timeMs, TEXTURE | BITMAP_ALPHA)
  │                     └── SubtitleLevelController (p90 utilization + misses -> scale / half-rate)
  ├── skip draw & swap when frame === onScreen && brightness unchanged
  └── EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, releaseTimeNs)
      EGL14.eglSwapBuffers(eglDisplay, eglSurface)
```

### Key mechanisms in `koi-tv`

1. **Hardware-composited transparent `SurfaceView` (`AssOverlayView`)**:
   - Extends `SurfaceView` with `setZOrderMediaOverlay(true)` and
     `holder.setFormat(PixelFormat.TRANSLUCENT)`. This places the subtitle layer
     strictly above the video `SurfaceView` and strictly below the Activity
     window's UI controls, composited directly by SurfaceFlinger/HWC while the
     video surface stays untouched.
   - Caps backing buffer pixels via `holder.setFixedSize(...)` by device tier
     (720p auto on low-tier devices, 1080p auto on mid/high, optional 4K on
     mid/high) and lets HWC upscale cleanly to the display.
2. **Exact per-frame VSync lock (`AssOverlayRenderer`)**:
   - Subscribes to `ExoPlayer.setVideoFrameMetadataListener` to receive each
     video frame's exact `presentationTimeUs` and `releaseTimeNs` immediately
     before `MediaCodecVideoRenderer` releases the frame to its surface.
   - Calls `EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, releaseTimeNs)`
     before `EGL14.eglSwapBuffers(...)`. Because both the video surface buffer
     and subtitle surface buffer carry the exact same `releaseTimeNs`,
     SurfaceFlinger latches both on the same display refresh cycle.
   - Skips drawing and buffer swaps completely when `assFrame.changed == 0` and
     visual properties (brightness, layout) are unchanged.
   - Re-renders immediately on pause, seek, track switch, subtitle delay change,
     or surface resize (explicitly recreating the `EGLSurface` when queried
     surface dimensions lag behind the layout resize).
3. **Lookahead prerendering on a shared EGL context (`AssPrerenderer`)**:
   - Runs `libass` off the presentation thread so an expensive typesetting frame
     cannot stall `eglSwapBuffers` past `releaseTimeNs`.
   - `FrameIntervalEstimator` tracks a sliding window of video frame PTS deltas,
     filtering outliers via median and averaging remaining deltas (accurately
     recovering 41.708 ms for 23.976 fps despite MKV's 1 ms 42/42/41 rounding).
   - Predicts upcoming frame PTSs up to `lookaheadUs` (300-500 ms by tier),
     bounded by `player.bufferedPosition` (so MKV clusters are already demuxed)
     and queue byte budget (8-24 MiB by tier; unchanged frames share one
     reference-counted `SubtitleFrame` and count once).
   - Uses a shared `EGLContext` so `libass` / `AssPrerenderer` uploads alpha
     textures (`AssTexType.TEXTURE` when `GL_EXT_unpack_subimage` is present,
     otherwise `AssTexType.BITMAP_ALPHA` uploaded via `glTexImage2D`) and calls
     `glFinish()` before enqueuing; falls back cleanly to display-thread upload
     if shared context creation fails.
   - Pauses prediction for 5 s if 3 mispredictions occur in 2 s (e.g., VFR
     transitions or seeks), serving the urgent frame immediately first.
4. **Adaptive quality degradation (`SubtitleLevelController`)**:
   - Tracks 90th-percentile render cost divided by frame budget plus missed-frame
     count in a 1 s window.
   - When overloaded (`p90 > 0.8` or `>= 3` misses/s with `p90 > 0.5`), steps
     down `libass` rasterization scale (2/3 steps down to tier floor, upscaled
     in GL at draw time) and finally half-rate animation (reusing every other
     frame), with exponential backoff before stepping back up. Heavy ASS never
     causes video frame drops.
5. **Auxiliary native extensions (optional in Silo)**:
   - `koi-tv` also loads `ass_set_margins`, `ass_set_use_margins`,
     `ass_set_font_scale`, and `ass_set_selective_style_override_enabled` via
     `dlopen("libass.so", RTLD_NOLOAD)` for black-bar dialogue placement and
     ASS dialogue scaling, and caches per-track `AssTrack` handles in
     `KoiAssSubtitleParserFactory` to render dual ASS tracks with `libass`.

---

## 3. Technical Lineage, Credits, and Licensing Boundary

Understanding the full provenance clarifies both **who to credit** and **what
Silo may legally reuse**.

### Technical lineage

| Layer | Upstream Project | License | Role in the Architecture |
| --- | --- | --- | --- |
| ASS rasterizer | [`libass/libass`](https://github.com/libass/libass) | ISC | Core C script parser, shaper, and bitmap rasterizer (`ass_render_frame`, `detect_change`). |
| Media3 + Kotlin/JNI bindings | [`peerless2012/libass-android`](https://github.com/peerless2012/libass-android) (`ass-kt`, `ass-media`) | MIT | Native Android packaging (`libass-cmake`), `AssRender.renderFrame`, `AssTexType`, `AssHandler`, `AssMatroskaExtractor`, `AssFullSubtitleParser`/`AssNoOpSubtitleParser`. |
| Player frame-release hook & GL helpers | AndroidX Media3 (`androidx.media3`) | Apache-2.0 | `ExoPlayer.setVideoFrameMetadataListener(presentationTimeUs, releaseTimeNs, ...)`, `GlUtil`, `GlProgram`. |
| Multi-surface VSync sync | Android EGL / SurfaceFlinger (`EGL_ANDROID_presentation_time`, API 18+) | Apache-2.0 (AOSP) | `EGLExt.eglPresentationTimeANDROID` — the same presentation timestamp mechanism `MediaCodec.releaseOutputBuffer(index, renderTimestampNs)` uses to schedule video frames. |
| Reference design for combining the above on Android | [`Gladtbam/koi-tv`](https://github.com/Gladtbam/koi-tv) (commits `70f6194f37`, `61264dbf3e`) | `GPL-3.0-or-later` | Demonstrated combining `SurfaceView` media-overlay + `VideoFrameMetadataListener` + `eglPresentationTimeANDROID` + shared-EGL lookahead prerendering + adaptive degradation over `peerless2012/libass-android` to get frame-accurate ASS without touching HDR/DV video pipelines. |

### Critical licensing constraint for Silo Android

> **Do NOT copy source files verbatim from `Gladtbam/koi-tv`.**

- Silo Android is licensed under `AGPL-3.0-or-later` **with a Section 7
  Platform Library Exception** ([PLATFORM-EXCEPTION.md](../../PLATFORM-EXCEPTION.md))
  so both apps can link proprietary platform libraries (Google Play Services,
  Cast framework, Firebase Messaging).
- `Gladtbam/koi-tv` is licensed under `GPL-3.0-or-later` **without** Silo's
  Platform Library Exception. Although AGPLv3 §13 permits combining GPLv3 code
  into an AGPLv3 work, third-party GPLv3 code does not carry the Section 7
  exception needed to link proprietary Play Services / Cast SDKs unless its
  copyright holder explicitly grants that exception.
- **Required approach**: Write a **clean-room implementation** in Silo using
  only public Android (`SurfaceView`, `EGL14`, `EGLExt`, `GLES20`), AndroidX
  Media3 (`VideoFrameMetadataListener`, `GlUtil`, `GlProgram`), and our
  existing MIT-licensed `ass-kt`/`ass-media` dependency. Credit
  `Gladtbam/koi-tv` (with pinned commits) in docs and PR descriptions for
  pioneering and validating the architectural pattern, and keep
  `THIRD_PARTY_NOTICES.md` accurate for `ass-media`/`libass`.

---

## 4. Feasibility Assessment for Silo Android

### Overall verdict: **Feasible and well-aligned with Silo's Media3-only architecture**

Because Silo Android plays the vast majority of content via **Direct Play
(`ORIGINAL_HTTP`)** where `timelineOffsetSeconds == 0.0`, `presentationTimeUs`
from `VideoFrameMetadataListener` is the exact source container PTS. Both
embedded MKV ASS and external `.ass` sidecars (when authored for that encode)
will render **frame-accurately (0-frame drift)** while preserving Silo's entire
direct-play, HDR10/HLG, Dolby Vision (including client DV7 transforms),
`EarlyStartMatroska`, and parallel-range pipelines untouched.

### Compatibility with Silo's existing modules

1. **`ass-media:0.5.1` API sufficiency**:
   - Silo's pinned `ass-kt:0.5.1` already exposes `AssRender.renderFrame(time: Long, type: AssTexType)`,
     `AssTexType.TEXTURE` / `BITMAP_ALPHA`, `AssFrame` (`changed`, `images`),
     and `AssHandlerConfig(glyphSize, cacheSize, maxRenderPixels)`.
   - Upgrading to `ass-media:0.6.x` (once stable) is optional and adds VSFilter
     YCbCr color mangling (`videoColorSpace`), `dropAllAnimations`, and upstream
     MKV attachment-ordering fixes, but is **not a blocker** for Phase 1.
2. **`:libass-bridge` boundary**:
   - `:libass-bridge` is currently Java-only (`enableKotlin = false`) because
     `ass-media` was built with Kotlin 2.2 when Silo was on Kotlin 2.1. Silo is
     now on Kotlin `2.5.0` (`gradle/libs.versions.toml`), so `:libass-bridge`
     can either remain pure Java or enable Kotlin internally while keeping its
     public API restricted to standard Android/Media3 types so `android-shared`
     never couples to `ass-media` bytecode.
   - Note: `Media3`'s `GlUtil` / `GlProgram` live in `media3-common`, which
     `:libass-bridge` already depends on.
3. **Timing for Direct Play vs HLS re-anchored sidecars**:
   - **Direct Play (`ORIGINAL_HTTP`)**: `timelineOffsetSeconds == 0.0`.
     `assTimeMs = floorDiv(ptsUs - subtitleOffsetHolder.getUserOffsetUs(), 1000L)`.
     Both embedded MKV ASS and sidecar `.ass` are frame-accurate.
   - **HLS remux / transcode (`timelineOffsetSeconds != 0.0`)**:
     `assTimeMs = floorDiv(ptsUs - subtitleOffsetHolder.getOffsetUs(), 1000L)`
     (recall `getOffsetUs() = userOffsetUs - timelineOffsetUs`, so subtracting it
     adds `timelineOffsetUs`). Overlay VSync sync is still 0-frame relative to
     the video surface, while absolute alignment of external `.ass` remains
     bounded by the precision of the server's `timeline_offset_seconds` against
     the first segment video frame's source PTS.
   - **Removing the hardcoded `1_000_000_000_000L` offset**:
     `VideoFrameMetadataListener` receives period/media `presentationTimeUs`
     directly (unlike `NoSampleRenderer.render`), eliminating Silo's hardcoded
     `MEDIA3_RENDERER_POSITION_OFFSET_US` assumption.

### Platform-specific constraints: Android TV vs Phone

| Surface / Feature | Android TV (`androidTvApp`) | Phone (`androidApp`) | Implementation Requirement |
| --- | --- | --- | --- |
| Video surface | `tv_player_view.xml` already uses `surface_view`. | `PlayerView(ctx)` uses `SurfaceView` by default. | Subtitle `SurfaceView` uses `setZOrderMediaOverlay(true)` + `PixelFormat.TRANSLUCENT`. |
| Controls overlay (Compose HUD) | Drawn in the Activity window above media overlays. | Drawn in the Activity window above media overlays. | Safe as long as `setZOrderOnTop(true)` is **never** used (`setZOrderMediaOverlay(true)` stays beneath Compose UI). |
| Controls lift (`liftTextCues`) | Currently scales `AssSubtitleView` via `View.setScaleX/Y` + negative bottom margin (`LibassBridge.java:529-559`). | Bottom padding lifts Media3 text cues; right margin for docked sheets. | `SurfaceView` does not transform cleanly with `View.setScaleX/Y` on all OEMs; apply vertical scale/offset inside the GL vertex shader instead. |
| Brightness dimming (`setBrightness`) | `TextureView.setLayerPaint` / `LAYER_TYPE_HARDWARE` (`LibassBridge.java:416-457`). | Same. | Multiply RGB uniform by `brightness` in the GL fragment shader (zero extra layer buffer, works identically on all APIs). |
| Picture-in-Picture (PiP), Next Up mini-viewport, Foldable tabletop, Zoom/Fill | Next Up shrinks `PlayerView` via `videoPlayerViewport`; `VideoFillMode` sets `resizeMode` (Fit/Zoom/Fill). | PiP, Next Up shrink, camera-cutout letterbox expansion, tabletop hinge layout, rotation. | **Highest phone risk**: `SurfaceView` punching/lag during animated viewport resizes or PiP transitions. Must keep `SurfaceView` layout tightly synchronized with `SubtitleVideoRectSync`, hide/detach or fall back cleanly during PiP if needed, and verify on real phone hardware (including foldables). |
| `surfaceRecoveryGeneration` | Recreates `PlayerView` inside `key(surfaceRecoveryGeneration)`. | Same. | `surfaceDestroyed` must call `releaseBlocking()` so EGL detaches before Android reclaims the `Surface`; re-attaching a new `PlayerView` cleanly binds the live `ManagedHandler`. |
| Obscure GPU / driver quirks | Some low-end TV boxes lack `GL_EXT_unpack_subimage` or drop EGL contexts under memory pressure. | Wide GPU matrix (Adreno, Mali, PowerVR, Xclipse). | Keep automatic fallback: (1) `BITMAP_ALPHA` upload when `GL_EXT_unpack_subimage` is missing; (2) display-thread upload if shared `EGLContext` fails; (3) bounded GL context restart; (4) fallback to legacy `AssSubtitleView` (`OVERLAY_CANVAS`) if `SurfaceView`/EGL cannot initialize. |

---

## 5. Performance Evaluation

| Dimension | Current Silo (`ass-media 0.5.1` `AssSubtitleTextureView`) | Proposed (`SurfaceView` + `VideoFrameMetadataListener` + `AssPrerenderer`) | Net Impact |
| --- | --- | --- | --- |
| **Frame sync accuracy** | ~30-60 ms jitter (`videoFramePeriod = 3` + `NoSampleRenderer` + `TextureView` HWUI lag). | **0-frame drift** on Direct Play (exact `presentationTimeUs` + `eglPresentationTimeANDROID(releaseTimeNs)`). | **Major improvement** |
| **Video smoothness on complex ASS / weak TV boxes** | Uncapped resolution (`maxRenderPixels = 0`), 128 MiB libass cache default, no overload throttling. | Video stays on hardware `SurfaceView` (zero `GlEffect`); prerender thread decouples libass spikes; adaptive resolution + half-rate throttle protects weak boxes; tier-capped cache (32/64/128 MiB). | **Major improvement** |
| **GPU / compositor load (static dialogue)** | `TextureView` routes through HWUI compositor every window frame; brightness uses `setLayerPaint` / hardware layer. | Direct HWC overlay; **0 GL draws and 0 `eglSwapBuffers`** when `assFrame.changed == 0`; brightness is a single fragment-shader multiply. | **Improved (lower GPU cost)** |
| **CPU load (heavy frame-by-frame ASS animations)** | Decimated 3:1 (`videoFramePeriod = 3`) — cheaper only because it drops 2/3 of animation frames! | Renders every frame (24-60 fps) when device keeps up, automatically drops resolution/rate when p90 > 80% of frame budget. | **Higher CPU on dense animations (by design, bounded by adaptive throttle)** |
| **RAM / VRAM footprint** | 128 MiB libass cache + `TextureView` swapchain at full view size. | Tiered libass cache (32-128 MiB) + `SurfaceView` swapchain capped to 720p/1080p + lookahead texture queue (8-24 MiB max; ~0 extra for static cues due to ref-counted frame sharing). | **Net neutral to lower on low-RAM boxes** (when tiered cache + 720p/1080p cap are applied); +8-24 MiB peak VRAM only during dense per-frame animations. |
| **Threads** | 1 `AssRenderThread` inside `AssSubtitleTextureView`. | 2 threads (`Display` + `Prerender`) while ASS surface is active (0 threads when detached or when no ASS track is selected if lazily started). | **+1 thread during active ASS** |
| **Pause / seek / delay responsiveness** | `NoSampleRenderer` does not reliably tick while paused; track switch relied on workaround (`LibassBridge.java:364-367`). | Explicit `requestRedraw()` on pause, seek, track switch, and delay change; urgent task preempts lookahead queue. | **Major improvement** |
| **Mobile battery** | Moderate (`TextureView` + decimated libass). | Better on static dialogue (HWC + skip unchanged); slightly higher on continuous animated typesetting. Pairing with an opt-in **"Simplified / Media3Text" mode** gives battery-conscious phone users an explicit low-power choice. | **Neutral (or better with opt-in toggle)** |

---

## 6. Core Complexity Evaluation

**Honest assessment: This adds real, non-trivial rendering complexity, and we
should only ship it if that complexity stays strictly quarantined inside
`:libass-bridge`.**

### Complexity added (confined to `:libass-bridge`)

- **~900-1,300 LOC of custom graphics & concurrency code**:
  - `EGL14` / `EGLContext` / `EGLSurface` lifecycle, resize buffer-matching,
    context-loss recovery, and blocking `surfaceDestroyed` teardown.
  - Shared-context OpenGL ES 2.0 texture lifecycle (reference-counted
    `SubtitleFrame`, `glFinish()` fence before cross-context handoff, safe
    fallback when shared context creation fails).
  - Frame-interval estimation, lookahead queue management, misprediction
    back-off, and adaptive degradation state machine.
- **New platform edge cases to test and maintain**:
  - Phone PiP, Next Up viewport shrink, foldable tabletop mode, rotation, and
    `SurfaceView` Z-ordering relative to dialogs/sheets/toasts.
  - Device-specific EGL / `EGL_ANDROID_presentation_time` / HWC quirks on older
    Android 8-11 TV sticks.
  - Two-thread shutdown ordering (`player.clearVideoFrameMetadataListener` +
    `surfaceDestroyed` + `LibassBridge.releasePlayer`) so native `AssRender` is
    never dereferenced after release.

### Complexity removed or avoided in core playback (`android-shared/`, `shared/`)

- **Zero changes to core playback orchestration**: `PlaybackSessionManager`,
  `PlaybackProtocolV3`, `SiloMediaCodecVideoRenderer`, `EarlyStartMatroska`,
  `DolbyVisionColorInfoExtractorsFactory`, `SubtitleMountResolver`, and
  `SubtitleFontBundleLoader` do **not** change.
- **Removes existing fragile workarounds**:
  - Eliminates `SiloLibassRenderer` (`NoSampleRenderer`, hardcoded
    `MEDIA3_RENDERER_POSITION_OFFSET_US`, and the `UninitializedPropertyAccessException`
    startup race catcher in `LibassBridge.java:847-864`).
  - Eliminates `TextureView.setLayerPaint` / `LAYER_TYPE_HARDWARE` dimming hacks
    (`LibassBridge.java:442-457`).
  - Eliminates `View.setScaleX/Y` + negative bottom-margin hacks for TV controls
    lift (`LibassBridge.java:529-559`) once mapped into the GL transform.
- **High unit-testability of non-GL logic**: `FrameIntervalEstimator`,
  `SubtitleFrameQueue`, `AdaptiveSubtitleLevelController`, and resolution
  sizing are pure Kotlin/Java state machines with zero Android/GL dependencies,
  meaning they can be thoroughly verified with fast JVM unit tests in
  `:libass-bridge`.

### Containment rule

Keep the entire EGL/prerender/SurfaceView implementation **private to
`:libass-bridge`** behind `LibassBridge`'s existing public contract (plus a
small view/player attachment hook for `VideoFrameMetadataListener` and
controls-lift fraction). If any device or regression requires rollback, flipping
one flag in `LibassBridge` restores `AssSubtitleView` immediately without
touching `android-shared`, `androidApp`, or `androidTvApp`.

---

## 7. Phased Implementation Plan

### Phase 0 — Low-Risk Hygiene and Baseline Fixes (Independent PR)

Can ship immediately regardless of the overlay rewrite:

1. **Fix Playback Stats subtitle renderer label**:
   Report active renderer truthfully (`libass` when
   `libassBridge.isRenderingSelectedTrack()` is true, otherwise `Media3Text`)
   instead of hardcoded `SubtitleRendering.Media3Text`
   (`VideoBackendCapabilities.kt`, `PlayerViewModel.kt`, `TvPlayerViewModel.kt`).
2. **Tier-aware `AssHandlerConfig` in `LibassBridge`**:
   Stop using unbounded defaults (`128` MiB cache, `maxRenderPixels = 0`) on
   low-RAM devices; scale `cacheSize` (32 / 64 / 128 MiB) and `maxRenderPixels`
   (720p on low-RAM, 1080p default) using Silo's existing
   `PlaybackBufferDeviceProfile` / `ActivityManager` signals.
3. **Verify & advertise HLS `fontAttachments`**:
   Confirm server behavior when `DELIVERY_CLASS_HLS` advertises
   `fontAttachments = libassRendering` alongside `assStyling = libassRendering`
   (`PlaybackCapabilityDetector.kt:648-658`), matching `SubtitleFontBundleLoader`.
4. **Optional product setting — ASS rendering mode (`libass` vs `Media3Text`)**:
   Requires a product/settings contract decision (check cross-client parity with
   Apple/Web/Roku). Wire to `LibassBridge` bypass + `SubtitleFidelityPreference`
   (`PRESERVE` vs `COMPATIBLE`) for battery-conscious phone users or users who
   want custom caption appearance on ASS tracks.

### Phase 1 — Clean-Room Frame-Accurate `SurfaceView` Overlay (Core Sync, No Prerenderer Yet)

Goal: prove 0-frame VSync lock and HDR/DV/UI coexistence with minimal surface
area before adding shared-context prerendering.

1. **Enable clean internal structure in `:libass-bridge`**:
   - Decide whether to keep pure Java or enable Kotlin inside `:libass-bridge`
     (public API remains Java/Media3 types only, preserving module isolation).
   - Keep legacy `AssSubtitleView` behind a constructor/feature switch for safe
     A/B testing and automatic EGL-failure fallback.
2. **Implement `FrameSyncedAssOverlayView` + `AssGlDisplayThread` (clean-room)**:
   - Transparent `SurfaceView` (`setZOrderMediaOverlay(true)`,
     `PixelFormat.TRANSLUCENT`, `holder.setFixedSize` capped to render budget).
   - Bind `ExoPlayer.setVideoFrameMetadataListener` to forward
     `(presentationTimeUs, releaseTimeNs)` to the display thread.
   - Replace `SiloLibassRenderer` (`NoSampleRenderer`) when frame-synced overlay
     is active (keep `NoSampleRenderer` only for legacy fallback).
   - Render `AssRender.renderFrame(assTimeMs, texType)` in GL ES 2.0 with:
     - `assTimeMs = floorDiv(ptsUs - subtitleOffsetUs.getAsLong(), 1000L)`.
     - Skip draw + `eglSwapBuffers` when `assFrame.changed == 0` and visual
       state (brightness, lift transform) is unchanged.
     - Force re-render (`invalidate` / frame-size reset) when returning from an
       empty/disabled track so libass does not report `changed == 0` against a
       stale frame.
     - `EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, releaseTimeNs)`
       followed by `EGL14.eglSwapBuffers(eglDisplay, eglSurface)`.
     - Brightness dimming and TV controls-lift scaling performed directly in the
       GL shader/transform (no `View.setScaleX/Y` or `setLayerPaint`).
     - Immediate `requestRedraw()` on `onTracksChanged`, subtitle delay change,
       brightness change, controls lift change, and surface resize (with EGL
       surface dimension check & recreate).
     - Blocking `releaseBlocking()` in `surfaceDestroyed` with bounded timeout
       and synchronized teardown against `LibassBridge.releasePlayer`.
     - Bounded GL error recovery (`MAX_GL_RESTARTS`) falling back gracefully to
       no-crash / legacy overlay on unrecoverable GPU errors.
3. **Wire host attachment cleanly in `SubtitleManager` / `PlayerView`**:
   - Attach `FrameSyncedAssOverlayView` to the video-rect container (verify
     whether adding a `SurfaceView` inside `PlayerView.subtitleView` vs directly
     in `exo_content_frame` avoids clipping/z-order conflicts with Media3's own
     `CanvasSubtitleOutput` and TV title-safe insets).
   - Keep `SubtitleManager.coveringTrack` able to hide the overlay cleanly
     (`setVisibility(View.INVISIBLE)` + clear to empty transparent buffer).
4. **Device validation gate for Phase 1**:
   - **Android TV (NVIDIA Shield + low-RAM Android TV box)**: 24 fps anime MKV
     with frame-snapped signs + external `.ass` sidecar (Direct Play), 4K HDR10,
     Dolby Vision Profile 7/8, pause + delay adjust, controls open/close lift,
     Next Up mini-viewport, Fit/Zoom/Fill modes.
   - **Phone**: rotation, PiP enter/exit, Next Up shrink, camera-cutout
     letterbox expansion, foldable tabletop mode (if available), sheets/dialogs
     drawn above subtitles.

### Phase 2 — Lookahead Prerenderer & Adaptive Degradation

Goal: sustain 0-frame lock on heavy animated typesetting (`\move`, `\t`,
karaoke, complex vector clips) even on mid/low-end hardware without ever
stalling video.

1. **Pure-logic components with unit tests in `:libass-bridge`**:
   - `FrameIntervalEstimator`: median-filtered moving average of PTS deltas
     (handles 23.976 fps 42/42/41 ms MKV rounding, detects seeks/FPS changes).
   - `SubtitleFrameQueue`: PTS-ordered queue of reference-counted frames with
     byte accounting that counts deduplicated unchanged frames once.
   - `AdaptiveSubtitleLevelController`: p90 utilization + missed-frame window ->
     stepped resolution scale down -> half-rate animation -> backoff recovery.
2. **`AssPrerenderThread` with shared `EGLContext`**:
   - Create shared GL ES 2.0 context (`GlUtil.createEglContext(sharedContext, ...)`)
     with placeholder pbuffer surface; fall back to display-thread texture
     upload (`BITMAP_ALPHA`) if shared context fails.
   - Probe `GL_EXT_unpack_subimage` to select `AssTexType.TEXTURE` vs
     `AssTexType.BITMAP_ALPHA`.
   - Call `GLES20.glFinish()` after texture upload before publishing a frame to
     the display thread's queue.
   - Cap lookahead at `min(lookaheadUs, bufferedPositionUs + delay)` (300-500 ms,
     8-24 MiB by device tier); prioritize urgent missed frames ahead of
     speculative lookahead; pause prediction briefly on repeated VFR
     mispredictions.
   - Ensure `AssRender` is touched **only** on the prerender thread (or under
     strict single-owner handoff) and textures are deleted on a thread holding a
     context in the same share group.
3. **Debug telemetry (`OverlayFrameStats`)**:
   - Track rolling counters (`presented`, `unchanged`, `late`, `missed`,
     `stale`, `prerendered`, `urgent`, `mispredicted`, `level`, `slackMs`) in
     debug builds / playback diagnostics to prove 0-late / 0-missed frames on
     target hardware.

### Phase 3 — Optional Follow-Ups

- **Upgrade `ass-media` to stable `0.6.x`** once released: adopt VSFilter YCbCr
  color mangling (`videoColorSpace`) and `dropAllAnimations` (optional low-power
  ASS mode that keeps styling/positioning/fonts while disabling per-frame
  animations).
- **Dual ASS rendering via `libass`**: cache per-track `AssTrack` instances
  (with synchronized `assHandler.createTrack(format)`) so secondary ASS tracks
  can render via `libass` instead of stripping to Media3 plain text in
  `SecondarySubtitleLoader`.
- **Server-side HLS PTS precision** (coordinated with `silo-server`): if
  frame-accurate external `.ass` is ever required on HLS remux/transcode,
  preserve source video PTS or report exact first-frame video PTS in
  `timeline_offset_seconds` (microsecond precision).

---

## 8. Implementation Status & Remaining Hardware Qualification

Implemented across staged commits:

- **Stage 0 (Inline `[Fonts]`, tiered config, HLS capability, live Stats HUD):**
  - `AssInlineFontExtractor` streams UUencoded `[Fonts]` blocks out of sidecar
    `.ass` scripts directly into native libass via `AssFontSession` (deduplicated,
    capped at 256 fonts, cleared on every media item transition after releasing
    all tracked `AssRender`/`AssTrack` handles) and writes stripped scripts to a
    bounded `OutputStream` sink. Tiered single-font caps (`LOW_RAM` 16 MiB,
    `MID` 24 MiB, `HIGH` standard ART heap 32 MiB, `HIGH` large heap 48 MiB) keep
    2× `Arrays.copyOf` peak allocations within ART heap headroom, while overall
    native font budgets scale `64 / 160 / 256 MiB` and streaming ASS sidecars
    support up to `512 MiB` wire / `256 MiB` stripped when native libass is
    available (falling back to conservative `MAX_SUBTITLE_BYTES` when native
    libass is unavailable and Media3's `SubtitleExtractor` runs).
  - `StreamingAssExtractor` feeds stripped ASS scripts to native
    `ass_process_data` in 128 KiB line-aligned chunks, while
    `SubtitleFontBundleLoader` awaits server font bundles before returning the
    first chunk so external fonts are registered before byte 0 is parsed.
  - `AssSidecarDiskCache` persists heavy (`>= 4 MiB` wire) stripped ASS scripts
    and decoded fonts across playback sessions keyed by stable
    `origin+basePath|serverTrackId` + HTTP `ETag`/`Last-Modified`/`Content-Length`
    (manifest `v2` with exact file-size integrity checks, 10% free-space cap,
    512 MiB free-space floor, 7-day TTL, honoring `Cache-Control: no-store`, and
    aborting persistence if any inline font is dropped or over cap). Uncached
    scripts > 1 MiB spill to ref-counted temporary files cleaned up on
    `SidecarSubtitleMediaSource.releaseSourceInternal()` under a 256 MiB total
    spill cap.
  - `AssOverlayRenderConfig` scales libass cache (`32 / 64 / 128 MiB`) and
    render pixel cap (`720p` on low-RAM devices, `1080p` standard) from device
    RAM/heap signals.
  - `PlaybackCapabilityDetector` advertises `fontAttachments = libassRendering`
    on `DELIVERY_CLASS_HLS`.
  - Both phone and TV stats HUDs report the live active subtitle renderer
    (`libass (frame-synced)`, `libass (tunneled-clock)`, `libass (legacy)`, or
    `Media3Text`).
- **Stage 1 (Frame-synced `SurfaceView` GL overlay & TV tunneling):**
  - Clean-room `SubtitleFrame`, `AssGlDisplayThread`, and
    `FrameSyncedAssOverlayView` (`setZOrderMediaOverlay(true)`,
    `PixelFormat.TRANSLUCENT`, resolution-capped `SurfaceHolder.setFixedSize`,
    `ExoPlayer.setVideoFrameMetadataListener`, `EGLExt.eglPresentationTimeANDROID`,
    shader-based brightness dimming & top-center TV controls-lift scaling,
    window-surface-first synchronous `surfaceDestroyed` teardown with urgent-wait
    cancellation, and automatic fallback to `OVERLAY_CANVAS` `AssSubtitleView` +
    `SiloLibassRenderer` on fatal EGL failure with reconciled HUD visibility).
  - When Android TV tunneled playback is active (`ExoPlayer.isTunnelingEnabled()`),
    Media3 does not invoke `VideoFrameMetadataListener`; `SiloLibassRenderer`
    automatically drives `FrameSyncedAssOverlayView.onTunneledClockTick()` and
    hands back to `VideoFrameMetadataListener` if tunneling turns off (e.g. at
    non-1× playback speeds).
- **Stage 2 (Lookahead prerenderer, adaptive quality, and JVM unit tests):**
  - Clean-room `FrameIntervalEstimator`, `SubtitleFrameQueue` (exact `assTimeMs`
    matching on full-rate frames with identity-deduplicated byte accounting),
    `AdaptiveSubtitleLevelController` (`1.0 → 0.75 → 0.50 → 0.50` half-rate
    with `playbackSpeed`-scaled budgets and exponential recovery backoff),
    `OverlayFrameStats`, and `AssPrerenderThread` (shared EGL ES 2.0 context +
    `glFinish()` with graceful `ALPHA_8` bitmap fallback, monotonic
    `contentGeneration` fencing, urgent miss preemption, buffered-position
    clamping, and VFR misprediction pause).
- **Stage 3 (Phone/TV polish & diagnostics):**
  - Phone Picture-in-Picture reduced-power mode pauses speculative lookahead in
    the small PiP window and resumes cleanly on full-screen return; zombie
    overlays are released on surface recovery; `SubDiag` logs compact overlay
    frame stats when enabled (`adb shell setprop log.tag.SUBDIAG DEBUG`).

### Remaining On-Device Verification Checklist

- [x] **Large external `.ass` with inline `[Fonts]` (Phone — Pixel 8):**
      Verified 174 MiB wire (`31` embedded fonts / `28 MiB` + `135 MiB`
      stripped script) loads cleanly with zero OOM, accurate embedded typefaces,
      and clean seeks/timing resets.
- [ ] **Frame accuracy (Direct Play MKV & external `.ass`):** Verify 0-frame
      transitions on 23.976fps and 60fps typesetting/karaoke on phone and TV.
- [ ] **Android TV tunneled playback & HUD:** Confirm continuous ASS subtitles
      with tunneling enabled (e.g. Shield / Google TV), speed-change transitions,
      and HUD hide/restore + controls lift.
- [ ] **HDR dimming & TV controls lift:** Confirm smooth dimming via
      `uBrightness` and unclipped top-center scaling via `uLiftScale`.
- [ ] **Phone PiP & surface recovery:** Enter/exit PiP and trigger surface
      recovery without z-order glitches or leaked listeners.
- [ ] **Low-RAM Android TV stress test:** Confirm smooth adaptive step-down
      under heavy `\be`/`\blur`/vector signs without dropped video frames.

### Open Follow-Up Decisions

1. **ASS rendering preference**: Should Silo also expose a user setting to
   switch ASS between `libass` and `Media3Text` (for battery saving / custom
   font overrides), and if so, coordinate with Apple/Web/Roku parity?
2. **`ass-media` `0.6.x` upgrade**: Evaluate VSFilter YCbCr color mangling and
   `dropAllAnimations` once a stable release ships.

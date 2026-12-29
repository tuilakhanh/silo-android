# Frame-Accurate ASS Subtitle Rendering

Status: **implemented on Silo Android** (`:libass-bridge` in Java 21 over pinned `ass-media:0.5.1` / `ass-kt:0.5.1`, preserving `AGPL-3.0-or-later` + [PLATFORM-EXCEPTION.md](../../PLATFORM-EXCEPTION.md)). Large-sidecar streaming, inline `[Fonts]`, and disk caching are verified on Pixel 8; Android TV tunneling, low-RAM TV stress, and phone PiP/rotation qualification remain on the checklist below.

This document records the Android ASS subtitle rendering and sidecar-streaming contract, where each part lives, the invariants that prevent crashes or visual regressions, and the upstream reference lineage. It complements the [Media3-only player architecture](01-media3-only-player-architecture.md) and [reference implementation review](03-reference-implementation-review.md). The [evidence boundary](README.md#evidence-boundary) applies: device VSync lock, tunneling smoothness, and HDR/DV outcomes remain unproven until verified on target hardware.

## Why the overlay replaces `ass-media`'s view

Silo Android runs a single Media3 ExoPlayer engine (`1.11.0`) and keeps `peerless2012/ass-media:0.5.1` for `AssHandler`, `AssTrack`, `AssRender`, and `AssMatroskaExtractor` while replacing its presentation layer (`AssSubtitleView` + `NoSampleRenderer`) for ASS/SSA tracks. Plain-text and bitmap formats (`.srt`, `.vtt`, `.ttml`, PGS `.sup`) remain on Media3's `Media3Text` pipeline untouched.

The stock `ass-media:0.5.1` overlay drifted by 1–2+ frames (~16–50 ms) on scene cuts and frame-snapped signs because `NoSampleRenderer` ticks from ExoPlayer's render loop rather than video frame release timestamps, `AssHandler.videoTime` drops two of every three updates (`videoFramePeriod = 3`), and `AssSubtitleTextureView` renders through HWUI without `EGLExt.eglPresentationTimeANDROID`.

Replacing only the overlay with a translucent media-overlay `SurfaceView` driven by `VideoFrameMetadataListener` keeps the video path untouched (preserving hardware HDR10/HLG, Dolby Vision, client DV7 transforms, and `EarlyStartMatroska` with zero `GlEffect` pass).

## Where each part lives

| Part | File |
| --- | --- |
| Bridge, parser tracking, tunneling clock, fallback | `libass-bridge/.../libass/LibassBridge.java` |
| Translucent media-overlay `SurfaceView` & listeners | `libass-bridge/.../libass/FrameSyncedAssOverlayView.java` |
| Dedicated EGL ES 2.0 display thread & shaders | `libass-bridge/.../libass/AssGlDisplayThread.java` |
| Shared-EGL lookahead prerenderer | `libass-bridge/.../libass/AssPrerenderThread.java` |
| Ref-counted texture / `ALPHA_8` bitmap frame | `libass-bridge/.../libass/SubtitleFrame.java` |
| Exact-`assTimeMs` lookahead queue | `libass-bridge/.../libass/SubtitleFrameQueue.java` |
| Median-filtered PTS interval estimator | `libass-bridge/.../libass/FrameIntervalEstimator.java` |
| Adaptive resolution / half-rate controller | `libass-bridge/.../libass/AdaptiveSubtitleLevelController.java` |
| Device-tier cache, pixel, and font budgets | `libass-bridge/.../libass/AssOverlayRenderConfig.java` |
| Per-player font deduplication and lifecycle | `libass-bridge/.../libass/AssFontSession.java` |
| Streaming UUdecode inline `[Fonts]` stripper | `libass-bridge/.../libass/AssInlineFontExtractor.java` |
| Overlay diagnostics counters (`SubDiag`) | `libass-bridge/.../libass/OverlayFrameStats.java` |
| Line-aligned 128 KiB streaming ASS extractor | `android-shared/.../player/subtitle/StreamingAssExtractor.kt` |
| Bounded LRU + TTL ASS sidecar disk cache (`v3`) | `android-shared/.../player/subtitle/AssSidecarDiskCache.kt` |
| Replayable sidecar source & ref-counted spills | `android-shared/.../player/ReplayableSubtitleDataSource.kt` |
| Font-bundle-before-first-chunk gate | `android-shared/.../player/subtitle/SubtitleFontBundleLoader.kt` |
| Sidecar source teardown wiring | `android-shared/.../player/subtitle/SidecarSubtitleMediaSource.kt` |
| Player factory, cache identity, loading notice | `android-shared/.../player/SiloPlayerFactory.kt` |
| TV/Phone HUD visibility & awaiting-size sync | `android-shared/.../player/SubtitleManager.kt`, `androidTvApp/.../TvPlayerScreen.kt` |
| JVM unit tests | `libass-bridge/src/test/.../*.java`, `android-shared/src/androidUnitTest/.../*Subtitle*.kt`, `StreamingAssExtractorTest.kt` |

## Presentation pipeline and clock paths

```text
MediaCodecVideoRenderer
  │ VideoFrameMetadataListener(presentationTimeUs, releaseTimeNs)   [non-tunneled]
  │ (or SiloLibassRenderer clock tick when player.isTunnelingEnabled) [TV tunneled]
  ▼
FrameSyncedAssOverlayView (SurfaceView, setZOrderMediaOverlay(true), TRANSLUCENT)
  │ requestFrame(ptsUs, releaseTimeNs)
  ▼
AssGlDisplayThread (EGL ES 2.0, shader brightness + top-center lift scale)
  ├── takeMatching(ptsUs, toleranceUs, assTimeMs) ◄── SubtitleFrameQueue
  │                                                         ▲
  │                                                         │ Shared EGL + glFinish()
  │                                                   AssPrerenderThread
  │                                                     ├── FrameIntervalEstimator
  │                                                     ├── AssRender.renderFrame()
  │                                                     └── AdaptiveSubtitleLevelController
  ├── skip draw & swap when frame unchanged and brightness/lift unchanged
  └── EGLExt.eglPresentationTimeANDROID(releaseTimeNs) + eglSwapBuffers()
```

- **Direct Play (`ORIGINAL_HTTP`):** `timelineOffsetSeconds == 0.0`; `assTimeMs = floorDiv(ptsUs - userOffsetUs, 1000L)`. Both embedded MKV ASS and sidecar `.ass` align to the video frame's exact `presentationTimeUs` and `releaseTimeNs`.
- **HLS remux / transcode (`timelineOffsetSeconds != 0.0`):** `assTimeMs = floorDiv(ptsUs - subtitleOffsetHolder.getOffsetUs(), 1000L)`. Overlay VSync stays locked to the video surface; external `.ass` alignment remains bounded by the server's `timeline_offset_seconds` precision.
- **Android TV tunneled playback:** Media3 does not invoke `VideoFrameMetadataListener` for tunneled output. `LibassBridge` tracks `ExoPlayer.isTunnelingEnabled()` across track, media, and playback-speed changes; while active, `SiloLibassRenderer` tracks `onRendererOffsetChanged()` and drives `FrameSyncedAssOverlayView.onTunneledClockTick()` in explicit `LIVE_CLOCK_DRIVEN` mode (disabling speculative lookahead and late-wakeup overwrites) and hands back automatically if tunneling turns off (e.g. non-1× playback speed).
- **Live renderer label:** Stats HUD reports `libass (frame-synced)`, `libass (tunneled-clock)`, `libass (legacy)`, or `Media3Text`.
- **Fallback chain:** `AssTexType.TEXTURE` when `GL_EXT_unpack_subimage` + shared EGL are available → `BITMAP_ALPHA` upload on the display thread → bounded GL context restart (up to 3 attempts with a fresh `AssPrerenderThread` and EGL-generation-isolated deferred texture delete queue) → legacy `AssSubtitleView` configured with `AssRenderType.OVERLAY_CANVAS` so a broken GL driver drops cleanly to CPU Canvas.
- **Adaptive quality:** `FrameIntervalEstimator` snaps standard cadences (23.976/24/25/29.97/30/50/59.94/60 fps) to a phase-aligned container millisecond grid so 1 ms-quantized MKV frames hit exact `assTimeMs` lookahead entries. `AdaptiveSubtitleLevelController` scales libass render budget by `intervalUs / playbackSpeed` (excluding pure prediction misses from render-overload penalties) and steps `1.0 → 0.75 → 0.50 → 0.50` half-rate under sustained load, with exponential recovery backoff and VFR misprediction pause. Phone Picture-in-Picture pauses lookahead and throttles frame dispatches (~10 fps).

## Device tiers, sidecar streaming, and disk cache

Heavy external `.ass` files with embedded `[Fonts]` or dense vector typesetting (60–180+ MiB) cannot be buffered into a single Java `byte[]` on a 256 MiB ART heap. Sidecar `.ass` loading therefore streams in bounded buffers:

1. `ReplayableSubtitleDataSource` streams the HTTP response through `AssInlineFontExtractor.StreamingExtractor` (64 KiB output staging buffer), UUdecoding `[Fonts]` straight into native libass and writing the stripped script to disk when > 1 MiB.
2. `StreamingAssExtractor` reads 128 KiB line-aligned chunks and feeds them directly to native `ass_process_data()`.
3. `SiloPlayerFactory.loadingSubtitleFonts` tracks both `SubtitleFontBundleLoader` and active ASS sidecar download/streaming so the existing debounced `SubtitleFontsNotice` pill (`500 ms` delay) appears automatically on slow loads and stays invisible on fast loads or cache hits.

| Tier | Selection | libass cache | Render cap | Lookahead / Queue | Single font (2× peak) | Total / Inline fonts | Disk cache cap |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `LOW_RAM` | `isLowRamDevice` or `<= 2.5 GiB` RAM or `<= 192 MiB` heap | 32 MiB | 720p | 350 ms / 8 MiB | 16 MiB (32 MiB) | 64 / 64 MiB | 128 MiB |
| `MID` | `< 4.8 GiB` RAM (or unknown) | 64 MiB | 1080p | 450 ms / 16 MiB | 24 MiB (48 MiB) | 160 / 144 MiB | 256 MiB |
| `HIGH` (std heap) | `>= 4.8 GiB` RAM, `<= 384 MiB` heap | 128 MiB | 1080p | 500 ms / 24 MiB | 32 MiB (64 MiB) | 256 / 256 MiB | 384 MiB |
| `HIGH` (large heap) | `>= 4.8 GiB` RAM, `> 384 MiB` heap | 128 MiB | 1080p | 500 ms / 24 MiB | 48 MiB (96 MiB) | 256 / 256 MiB | 384 MiB |

Wire and script ceilings: `512 MiB` wire / `256 MiB` stripped when native libass streaming is active, `256` fonts max per session (`512`-char name cap). Persistent disk cache (`AssSidecarDiskCache`) applies only to `.ass` sidecars `>= 4 MiB` on the wire, capped at `min(tierCap, usableSpace / 10)` with a `512 MiB` free-space floor and `7`-day TTL.

## Rules worth stating twice

- **Release every `AssRender` and `AssTrack` before `ass_clear_fonts()`.** `AssHandler.onMediaItemTransition()` in `ass-media:0.5.1` nulls `render`/`track` and clears `availableTracks` without calling `release()`. `LibassBridge` serializes track creation, font registration, tracked handle snapshots (including unselected `availableTracks`), handle release, `ass_clear_fonts()`, and `AssPrerenderThread` render calls under one per-handler `nativeHandlesLock`, releasing all handles only on `PLAYLIST_CHANGED`/`null` transitions while freeing only detached handles on multi-item transitions.
- **Detach the window `EGLSurface` before waiting on the prerender worker.** On `surfaceDestroyed()`, `AssGlDisplayThread.releaseBlocking()` immediately cancels queued and in-flight urgent latches, destroys `eglSurface`, and signals `surfaceDetachedLatch` before waiting on `AssPrerenderThread.onGlTearingDown()`, preventing SurfaceFlinger stalls or ANRs on heavy frames.
- **Keep `SubtitleFrameQueue` exact on `assTimeMs` and atomically generation-fenced.** Full-rate lookups require matching `assTimeMs` so a predicted frame at `999 ms` never matches a `1000 ms` cue boundary; half-rate paired entries use wildcard matching. `SubtitleFrameQueue` owns the monotonic `generation` atomically inside `invalidate()` / `offerIfGeneration()` so in-flight worker renders or front-queued urgent requests cannot re-insert stale frames.
- **Await `SubtitleFontBundleLoader` before the first `read()` chunk.** `ScriptDataSource.open()` downloads the script and font bundle in parallel, then `read()` awaits the bundle before byte 0 reaches `StreamingAssExtractor` so libass never locks fallback typefaces.
- **Persistent disk cache is fail-closed.** Cache keys combine `origin+basePath|serverTrackId` (or `download:<id>`) plus non-volatile semantic query params with `ETag`, `Last-Modified`, and `Content-Length`, rejecting `Cache-Control: no-store`, `Vary: *`, and missing validators. Manifest `v3` verifies exact script byte length, font count (`<= 256`), font name length (`<= 512`), `END` footer, and strict `readFully` checks before a hit; active readers pin their cache entry directory until closed. Uncached spill files and overflowing staging writes reserve bytes live under a `256 MiB` total spill cap and `64 MiB` emergency free-space floor, and `SidecarSubtitleMediaSource` re-arms `ReplayableSubtitleDataSourceFactory` on `prepareSourceInternal()` and disposes owned resources on `releaseSourceInternal()`.
- **Never raise the Media3 fallback wire limit.** When `libassBridge.isRenderingSupported` is `false` or inline font stripping is unavailable and Media3's `SubtitleExtractor` runs (which allocates a single `byte[]`), sidecars stay capped at `MAX_SUBTITLE_BYTES`.
- **Reconcile TV HUD and awaiting-size visibility on `SurfaceView`.** `SurfaceView` ignores parent `alpha` and tears down on `View.INVISIBLE`. Hide it by clearing GL (`setHudHidden`, `setAwaitingVideoSizeHidden`), and restore only non-libass children on HUD toggles so covering-track and awaiting-size visibility are never clobbered on legacy or fallback paths.

## Reference lineage and licensing boundary

| Layer | Upstream Project | License | Role |
| --- | --- | --- | --- |
| ASS rasterizer | [`libass/libass`](https://github.com/libass/libass) | ISC | Script parser, shaper, bitmap rasterizer. |
| Android JNI & Media3 integration | [`peerless2012/libass-android`](https://github.com/peerless2012/libass-android) (`ass-kt`, `ass-media`) | MIT | Native packaging, `AssHandler`, `AssRender`, `AssTrack`, `AssMatroskaExtractor`. |
| Frame release hook & Media3 | AndroidX Media3 (`1.11.0`) | Apache-2.0 | `VideoFrameMetadataListener`, `ExoPlayer`, `SubtitleParser`. |
| Multi-surface VSync sync | Android EGL / SurfaceFlinger | Apache-2.0 | `EGLExt.eglPresentationTimeANDROID` (`EGL_ANDROID_presentation_time`). |
| Architectural pattern reference | [`Gladtbam/koi-tv`](https://github.com/Gladtbam/koi-tv) (`70f6194f37`, `61264dbf3e`) | `GPL-3.0-or-later` | Validated combining `SurfaceView` media-overlay + `VideoFrameMetadataListener` + `eglPresentationTimeANDROID` + shared-EGL lookahead + adaptive scaling over `ass-media`. |

No source code was copied from `Gladtbam/koi-tv` (`GPL-3.0-or-later` lacks Silo's Section 7 Platform Library Exception in [PLATFORM-EXCEPTION.md](../../PLATFORM-EXCEPTION.md)); the implementation in `:libass-bridge` is clean-room Java built directly on public Android/Media3 APIs and our existing MIT-licensed `ass-media` dependency.

## Verification checklist and follow-ups

- [x] **Large external `.ass` with inline `[Fonts]` (Phone — Pixel 8):** Verified `174 MiB` wire (`31` embedded fonts / `28 MiB` + `135 MiB` stripped script) loads with zero OOM, accurate typefaces, clean seeks, and clean timing reset.
- [ ] **Frame accuracy (Direct Play MKV & external `.ass`):** Verify 0-frame cue transitions on 23.976 fps and 60 fps typesetting/karaoke on phone and TV.
- [ ] **Android TV tunneled playback & HUD:** Confirm continuous ASS subtitles under tunneling (Shield / Google TV), speed-change transitions, controls lift, and HUD hide/restore.
- [ ] **Phone PiP & surface recovery:** Verify PiP reduced-power throttling, rotation, and surface recovery without z-order glitches.
- [ ] **Low-RAM Android TV stress test:** Confirm smooth adaptive step-down under heavy vector/blur signs without video drops or spill-file growth.

Open follow-ups (out of scope for this PR):
- Cross-client product decision on an opt-in "Simplified / Media3Text" ASS toggle (Apple/Web/Roku parity).
- Evaluate `ass-media` `0.6.x` once stable (VSFilter YCbCr color mangling, `dropAllAnimations`).
- Dual ASS rendering via `libass` in `SecondarySubtitleLoader` and microsecond-precision HLS `timeline_offset_seconds` on `silo-server`.

package org.siloserver.silo.common.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.player.subtitle.AssSidecarDiskCache
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.PlayerSubtitleInfo

@RunWith(RobolectricTestRunner::class)
class ReplayableSubtitleDataSourceTest {
    @Test
    fun `cached sidecar honors a ranged extractor reopen`() {
        val upstream = RecordingDataSourceFactory("0123456789".encodeToByteArray())
        val factory = ReplayableSubtitleDataSourceFactory(upstream)
        val uri = Uri.parse("https://example.test/subtitles/2.vtt")
        factory.createDataSource().run {
            open(DataSpec(uri))
            readAll()
            close()
        }

        val ranged = factory.createDataSource()
        val rangeSpec = DataSpec.Builder()
            .setUri(uri)
            .setPosition(4)
            .setLength(3)
            .build()
        assertEquals(3L, ranged.open(rangeSpec))
        assertContentEquals("456".encodeToByteArray(), ranged.readAll())
        ranged.close()

        assertEquals(1, upstream.openCount)
    }

    @Test
    fun `large stripped ASS script spills to disk and serves ranged reopens without re-fetching`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-spill-test").toFile()
        try {
            val payload = ByteArray(1_500_000) { idx -> ('A'.code + (idx % 26)).toByte() }
            val upstream = RecordingDataSourceFactory(payload, headers = emptyMap())
            val diskCache = AssSidecarDiskCache(cacheRoot = cacheRoot)
            val loadingEvents = mutableListOf<Boolean>()
            val factory = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
                diskCache = diskCache,
                onLoadingChanged = { loadingEvents += it },
            )
            val uri = Uri.parse("https://example.test/subtitles/heavy.ass")

            factory.createDataSource().run {
                assertEquals(payload.size.toLong(), open(DataSpec(uri)))
                assertContentEquals(payload, readAll())
                close()
            }
            assertEquals(listOf(true, false), loadingEvents)

            val ranged = factory.createDataSource()
            val rangeSpec = DataSpec.Builder()
                .setUri(uri)
                .setPosition(1_200_000L)
                .setLength(1024L)
                .build()
            assertEquals(1024L, ranged.open(rangeSpec))
            assertContentEquals(payload.copyOfRange(1_200_000, 1_201_024), ranged.readAll())
            ranged.close()

            assertEquals(1, upstream.openCount)
            assertEquals(1, diskCache.activeSpillCount())
            factory.release()
            assertEquals(0, diskCache.activeSpillCount())
            assertEquals(0, File(cacheRoot, "tmp-spill").listFiles()?.size ?: 0)
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `spill release defers file deletion while an active reader is open and cleans up on close`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-spill-refcount-test").toFile()
        try {
            val payload = ByteArray(1_500_000) { idx -> ('a'.code + (idx % 26)).toByte() }
            val upstream = RecordingDataSourceFactory(payload, headers = emptyMap())
            val diskCache = AssSidecarDiskCache(cacheRoot = cacheRoot)
            val factory = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
                diskCache = diskCache,
            )
            val uri = Uri.parse("https://example.test/subtitles/active-reader.ass")
            val reader = factory.createDataSource()
            assertEquals(payload.size.toLong(), reader.open(DataSpec(uri)))
            assertEquals(1, diskCache.activeSpillCount())

            // Releasing the factory while a reader is open must keep the file readable until close().
            factory.release()
            assertEquals(1, diskCache.activeSpillCount())
            assertContentEquals(payload, reader.readAll())
            reader.close()

            assertEquals(0, diskCache.activeSpillCount())
            assertEquals(0, File(cacheRoot, "tmp-spill").listFiles()?.size ?: 0)
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `ranged reopen after purged stripped spill file refetches from byte zero instead of reading raw offsets`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-ranged-refetch-test").toFile()
        try {
            val prefix = "[Fonts]\nfontname: Fake.ttf\nAAAA\n"
            val stripped = ByteArray(1_200_000) { idx -> ('A'.code + (idx % 26)).toByte() }
            val wire = prefix.encodeToByteArray() + stripped
            val upstream = RecordingDataSourceFactory(wire, headers = emptyMap())
            val diskCache = AssSidecarDiskCache(cacheRoot = cacheRoot)
            val factory = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, _ ->
                    // Drop the fixed prefix to simulate stripping [Fonts].
                    var skipped = 0
                    val prefixLen = prefix.length
                    object : LibassBridge.InlineFontStreamStripper {
                        private var written = 0L
                        override fun feed(chunk: ByteArray, offset: Int, length: Int) {
                            val toSkip = minOf(length, prefixLen - skipped)
                            skipped += toSkip
                            val rem = length - toSkip
                            if (rem > 0) {
                                sink.write(chunk, offset + toSkip, rem)
                                written += rem
                            }
                        }
                        override fun finish(): ByteArray = ByteArray(0)
                        override fun finishToSink(): LibassBridge.StripResult {
                            sink.flush()
                            return LibassBridge.StripResult(written, 0, 0L, true)
                        }
                    }
                },
                diskCache = diskCache,
            )
            val uri = Uri.parse("https://example.test/subtitles/purged-spill.ass")
            factory.createDataSource().run {
                assertEquals(stripped.size.toLong(), open(DataSpec(uri)))
                assertContentEquals(stripped, readAll())
                close()
            }
            // Simulate OS/cache purging the spill file between opens.
            File(cacheRoot, "tmp-spill").listFiles()?.forEach { assertTrue(it.delete()) }

            val rangeSpec = DataSpec.Builder()
                .setUri(uri)
                .setPosition(500_000L)
                .setLength(256L)
                .build()
            factory.createDataSource().run {
                assertEquals(256L, open(rangeSpec))
                assertContentEquals(stripped.copyOfRange(500_000, 500_256), readAll())
                close()
            }
            assertEquals(2, upstream.openCount)
            factory.release()
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `disk cache persists heavy ASS, skips low storage, and expires entries past TTL`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-cache-test").toFile()
        try {
            var nowMs = 1_000_000_000L
            var freeSpaceBytes = 10L * 1024L * 1024L * 1024L // 10 GiB
            val cache = AssSidecarDiskCache(
                cacheRoot = cacheRoot,
                maxCacheBytes = 64L * 1024L * 1024L,
                minCacheableWireBytes = 1024L,
                maxEntryAgeMs = 10_000L,
                minFreeStorageBytes = 512L * 1024L * 1024L,
                usableSpaceProvider = { freeSpaceBytes },
                clockMs = { nowMs },
            )
            val uri = Uri.parse("https://example.test/subtitles/ep10.ass")
            val headers = mapOf("ETag" to listOf("\"v1\""))

            val writer = assertNotNull(cache.beginWrite(uri, headers, 4096L))
            writer.openScriptOutputStream().use { it.write("[Events]\nDialogue: ok\n".encodeToByteArray()) }
            writer.onFontDecoded("TestFont.ttf", byteArrayOf(1, 2, 3, 4))
            val result = writer.finish(
                strippedScriptBytes = 22L,
                totalWireBytes = 4096L,
                smallInMemoryMaxBytes = 1024L,
            )
            assertTrue(result is AssSidecarDiskCache.CommitResult.CachedOnDisk)

            // Cache hit loads fonts and returns script file without reading into heap.
            val loadedFonts = mutableListOf<String>()
            val loadResult = cache.tryLoad(uri, headers, 4096L) { name, _ ->
                loadedFonts += name
                true
            }
            assertTrue(loadResult is AssSidecarDiskCache.LoadResult.Hit)
            assertEquals(listOf("TestFont.ttf"), loadedFonts)
            assertEquals("[Events]\nDialogue: ok\n", loadResult.scriptFile.readText(Charsets.UTF_8))
            loadResult.onReleaseReader()
            result.onReleaseReader()

            // Past TTL -> expired and purged.
            nowMs += 20_000L
            assertEquals(
                AssSidecarDiskCache.LoadResult.Miss,
                cache.tryLoad(uri, headers, 4096L) { _, _ -> true },
            )

            // Low free storage (< 512 MiB) and full storage (0 B) disable persistent caching cleanly.
            freeSpaceBytes = 200L * 1024L * 1024L
            assertEquals(0L, cache.effectiveMaxCacheBytes())
            assertNull(cache.beginWrite(uri, headers, 4096L))

            freeSpaceBytes = 0L
            assertEquals(0L, cache.effectiveMaxCacheBytes())
            assertNull(cache.beginWrite(uri, headers, 4096L))

            // Cache keys isolate host and semantic query while ignoring volatile auth params.
            val keyA = AssSidecarDiskCache.cacheKey(
                Uri.parse("https://nas-a.local/sub/1.ass?track=vi&token=aaa"),
                headers,
                4096L,
            )
            val keyATokenRotated = AssSidecarDiskCache.cacheKey(
                Uri.parse("https://nas-a.local/sub/1.ass?track=vi&token=bbb"),
                headers,
                4096L,
            )
            val keyB = AssSidecarDiskCache.cacheKey(
                Uri.parse("https://nas-b.local/sub/1.ass?track=vi&token=aaa"),
                headers,
                4096L,
            )
            val keyDifferentTrack = AssSidecarDiskCache.cacheKey(
                Uri.parse("https://nas-a.local/sub/1.ass?track=en&token=aaa"),
                headers,
                4096L,
            )
            assertEquals(keyA, keyATokenRotated)
            assertTrue(keyA != keyB)
            assertTrue(keyA != keyDifferentTrack)
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `null stripper never commits raw unstripped ASS into disk cache`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-null-stripper-test").toFile()
        try {
            val payload = ByteArray(10_000) { 'X'.code.toByte() }
            val headers = mapOf("ETag" to listOf("\"raw-v1\""))
            val upstream = RecordingDataSourceFactory(payload, headers = headers)
            val cache = AssSidecarDiskCache(
                cacheRoot = cacheRoot,
                minCacheableWireBytes = 1024L,
                usableSpaceProvider = { 10L * 1024L * 1024L * 1024L },
            )
            val factory = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { _, _ -> null },
                diskCache = cache,
                cachedFontReceiverFactory = { LibassBridge.FontReceiver { _, _ -> true } },
            )
            val uri = Uri.parse("https://example.test/subtitles/unstripped.ass")
            factory.createDataSource().run {
                open(DataSpec(uri))
                assertContentEquals(payload, readAll())
                close()
            }
            assertEquals(
                AssSidecarDiskCache.LoadResult.Miss,
                cache.tryLoad(uri, headers, payload.size.toLong()) { _, _ -> true },
            )
            factory.release()
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `corrupt disk cache entry with missing font does not mutate fontReceiver`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-corrupt-test").toFile()
        try {
            val cache = AssSidecarDiskCache(
                cacheRoot = cacheRoot,
                minCacheableWireBytes = 1024L,
                usableSpaceProvider = { 10L * 1024L * 1024L * 1024L },
            )
            val uri = Uri.parse("https://example.test/subtitles/corrupt.ass")
            val headers = mapOf("ETag" to listOf("\"c1\""))
            val writer = assertNotNull(cache.beginWrite(uri, headers, 4096L))
            writer.openScriptOutputStream().use { it.write("[Events]\n".encodeToByteArray()) }
            writer.onFontDecoded("FontA.ttf", byteArrayOf(1, 2, 3))
            writer.onFontDecoded("FontB.ttf", byteArrayOf(4, 5, 6))
            val committed = writer.finish(9L, 4096L, 1024L)
            assertTrue(committed is AssSidecarDiskCache.CommitResult.CachedOnDisk)
            committed.onReleaseReader()

            // Delete the second font file to simulate corruption.
            assertTrue(File(committed.file.parentFile, "font_1.bin").delete())

            val fedFonts = mutableListOf<String>()
            val hit = cache.tryLoad(uri, headers, 4096L) { name, _ ->
                fedFonts += name
                true
            }
            assertEquals(AssSidecarDiskCache.LoadResult.Miss, hit)
            assertTrue(fedFonts.isEmpty(), "Corrupt entry must not partially mutate fontReceiver")
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `cross-session disk cache hits across rotating stream session URLs via stableCacheIdentity`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-cross-session-test").toFile()
        try {
            val payload = ByteArray(10_000) { idx -> ('a'.code + (idx % 26)).toByte() }
            val headers = mapOf("ETag" to listOf("\"ep10-v1\""))
            val stableId = "https://silo.local|file:7897:subtitle:0"
            val cache = AssSidecarDiskCache(
                cacheRoot = cacheRoot,
                minCacheableWireBytes = 1024L,
                usableSpaceProvider = { 10L * 1024L * 1024L * 1024L },
            )

            // Session 1: downloads, strips, and persists fonts + script to disk cache.
            val upstream1 = RecordingDataSourceFactory(payload, headers = headers)
            val factory1 = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream1,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, observer ->
                    passThroughStripper(sink, observer, decodedFont = "Embedded.ttf" to byteArrayOf(7, 8, 9))
                },
                diskCache = cache,
                cachedFontReceiverFactory = { LibassBridge.FontReceiver { _, _ -> true } },
                stableCacheIdentity = stableId,
            )
            val session1Uri = Uri.parse("https://silo.local/api/v2/stream/session-111/subtitles/0.ass?st=sigA")
            factory1.createDataSource().run {
                open(DataSpec(session1Uri))
                assertContentEquals(payload, readAll())
                close()
            }
            assertEquals(payload.size.toLong(), upstream1.bytesRead)

            // Session 2: brand new factory & session URL with rotated token -> disk cache HIT, 0 body bytes read.
            val upstream2 = RecordingDataSourceFactory(payload, headers = headers)
            val replayedFonts = mutableListOf<String>()
            val factory2 = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream2,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, observer -> passThroughStripper(sink, observer) },
                diskCache = cache,
                cachedFontReceiverFactory = {
                    LibassBridge.FontReceiver { name, _ ->
                        replayedFonts += name
                        true
                    }
                },
                stableCacheIdentity = stableId,
            )
            val session2Uri = Uri.parse("https://silo.local/api/v2/stream/session-222/subtitles/0.ass?st=sigB")
            factory2.createDataSource().run {
                open(DataSpec(session2Uri))
                assertContentEquals(payload, readAll())
                close()
            }
            assertEquals(0L, upstream2.bytesRead, "Cache hit must skip reading upstream response body")
            assertEquals(listOf("Embedded.ttf"), replayedFonts)
            factory1.release()
            factory2.release()

            // Fallback URI key also strips Silo's signed `st=` token when stableIdentity is absent.
            val uriKeyA = AssSidecarDiskCache.cacheKey(
                Uri.parse("https://silo.local/api/v2/stream/fixed/subtitles/0.ass?st=aaa"),
                headers,
                payload.size.toLong(),
            )
            val uriKeyB = AssSidecarDiskCache.cacheKey(
                Uri.parse("https://silo.local/api/v2/stream/fixed/subtitles/0.ass?st=bbb"),
                headers,
                payload.size.toLong(),
            )
            assertNotNull(uriKeyA)
            assertEquals(uriKeyA, uriKeyB)
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `subtitleCacheIdentities derives stable server-scoped identities for sidecar tracks`() {
        val rows = listOf(
            PlayerSubtitleInfo(
                index = 0,
                url = "/api/v2/stream/sess-1/subtitles/0.ass?st=tok",
                serverTrackId = "file:7897:subtitle:0",
            ),
            PlayerSubtitleInfo(
                index = 1,
                url = "/api/v2/stream/sess-1/subtitles/1.ass",
                downloadId = 42,
            ),
            PlayerSubtitleInfo(
                index = 2,
                url = "/api/v2/stream/sess-1/subtitles/2.ass",
            ),
        )
        val identities = subtitleCacheIdentities(rows, "https://Silo.Local:8443/app")
        assertEquals(
            mapOf(
                "https://Silo.Local:8443/app/api/v2/stream/sess-1/subtitles/0.ass?st=tok" to
                    "https://silo.local:8443/app|file:7897:subtitle:0",
                "https://Silo.Local:8443/app/api/v2/stream/sess-1/subtitles/1.ass" to
                    "https://silo.local:8443/app|download:42",
            ),
            identities,
        )
    }

    @Test
    fun `disk cache rejects truncated files, incomplete font captures, no-store, and stale receivers`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-integrity-test").toFile()
        try {
            val cache = AssSidecarDiskCache(
                cacheRoot = cacheRoot,
                minCacheableWireBytes = 1024L,
                usableSpaceProvider = { 10L * 1024L * 1024L * 1024L },
            )
            val uri = Uri.parse("https://example.test/subtitles/integrity.ass")
            val headers = mapOf("ETag" to listOf("\"int-v1\""))

            // 1. Cache-Control: no-store disables caching.
            val noStoreHeaders = headers + ("Cache-Control" to listOf("private, no-store"))
            assertNull(AssSidecarDiskCache.cacheKey(uri, noStoreHeaders, 4096L))

            // 2. Incomplete font capture never persists into disk cache.
            val incompleteWriter = assertNotNull(cache.beginWrite(uri, headers, 4096L))
            incompleteWriter.openScriptOutputStream().use { it.write("[Events]\n".encodeToByteArray()) }
            incompleteWriter.onFontDecoded("OnlyFont.ttf", byteArrayOf(1, 2, 3))
            val incompleteCommit = incompleteWriter.finish(
                strippedScriptBytes = 9L,
                totalWireBytes = 4096L,
                smallInMemoryMaxBytes = 1024L,
                allFontsComplete = false,
            )
            assertTrue(incompleteCommit is AssSidecarDiskCache.CommitResult.SmallInMemory)
            assertEquals(
                AssSidecarDiskCache.LoadResult.Miss,
                cache.tryLoad(uri, headers, 4096L) { _, _ -> true },
            )

            // 3. Valid commit succeeds, then stale fontReceiver returning false returns Aborted early.
            val writer = assertNotNull(cache.beginWrite(uri, headers, 4096L))
            writer.openScriptOutputStream().use { it.write("[Events]\nDialogue: ok\n".encodeToByteArray()) }
            writer.onFontDecoded("Font0.ttf", byteArrayOf(1, 2, 3, 4))
            writer.onFontDecoded("Font1.ttf", byteArrayOf(5, 6, 7, 8))
            val committed = writer.finish(22L, 4096L, 1024L, allFontsComplete = true)
            assertTrue(committed is AssSidecarDiskCache.CommitResult.CachedOnDisk)
            committed.onReleaseReader()

            var calls = 0
            val abortedResult = cache.tryLoad(uri, headers, 4096L) { _, _ ->
                calls++
                false
            }
            assertEquals(AssSidecarDiskCache.LoadResult.Aborted, abortedResult)
            assertEquals(1, calls, "Must stop reading fonts as soon as fontReceiver returns false")

            // 4. Truncated script file fails manifest v3 size verification and purges entry.
            committed.file.writeBytes("[Eve".encodeToByteArray())
            val fedOnTruncated = mutableListOf<String>()
            assertEquals(
                AssSidecarDiskCache.LoadResult.Miss,
                cache.tryLoad(uri, headers, 4096L) { name, _ ->
                    fedOnTruncated += name
                    true
                },
            )
            assertTrue(fedOnTruncated.isEmpty())
            assertTrue(!committed.file.exists(), "Truncated cache entry should be purged")
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `factory prepare after release re-arms replay cache and retired generation fails before opening upstream`() {
        val payload = "[Events]\nDialogue: ok\n".encodeToByteArray()
        val upstream = RecordingDataSourceFactory(payload)
        val factory = ReplayableSubtitleDataSourceFactory(upstream)
        val uri = Uri.parse("https://example.test/subtitles/reprepare.ass")

        factory.createDataSource().run {
            assertEquals(payload.size.toLong(), open(DataSpec(uri)))
            assertContentEquals(payload, readAll())
            close()
        }
        assertEquals(1, upstream.openCount)

        // Release tears down current generation; new opens on retired generation fail fast without HTTP.
        factory.release()
        val retiredReader = factory.createDataSource()
        var threwOnRetired = false
        try {
            retiredReader.open(DataSpec(uri))
        } catch (_: java.io.IOException) {
            threwOnRetired = true
        }
        assertTrue(threwOnRetired)
        assertEquals(1, upstream.openCount, "Retired generation must fail before opening upstream")

        // Calling prepare() allocates a fresh active generation so Media3 re-prepare succeeds.
        factory.prepare()
        factory.createDataSource().run {
            assertEquals(payload.size.toLong(), open(DataSpec(uri)))
            assertContentEquals(payload, readAll())
            close()
        }
        assertEquals(2, upstream.openCount)
        factory.release()
    }

    @Test
    fun `upstream close failure still releases newly created spill file without leaking`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-close-fail-test").toFile()
        try {
            val payload = ByteArray(1_500_000) { idx -> ('B'.code + (idx % 26)).toByte() }
            val upstream = RecordingDataSourceFactory(
                payload = payload,
                headers = emptyMap(),
                throwOnClose = true,
            )
            val diskCache = AssSidecarDiskCache(cacheRoot = cacheRoot)
            val factory = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
                diskCache = diskCache,
            )
            val uri = Uri.parse("https://example.test/subtitles/close-fail.ass")
            var threw = false
            try {
                factory.createDataSource().open(DataSpec(uri))
            } catch (_: java.io.IOException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(0, diskCache.activeSpillCount(), "Spill file must be disposed when upstream.close() throws")
            assertEquals(0L, diskCache.activeSpillReservedBytes())
            assertEquals(0, File(cacheRoot, "tmp-spill").listFiles()?.size ?: 0)
            factory.release()
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `live spill byte cap and free-space floor reject overflowing writes immediately`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-spill-cap-test").toFile()
        try {
            var freeSpaceBytes = 200L * 1024L * 1024L
            val diskCache = AssSidecarDiskCache(
                cacheRoot = cacheRoot,
                maxTotalSpillBytes = 2L * 1024L * 1024L,
                minSpillFreeStorageBytes = 64L * 1024L * 1024L,
                usableSpaceProvider = { freeSpaceBytes },
            )
            val payload = ByteArray(2_500_000) { idx -> ('C'.code + (idx % 26)).toByte() }
            val factory = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = RecordingDataSourceFactory(payload, headers = emptyMap()),
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
                diskCache = diskCache,
            )
            var capRejected = false
            try {
                factory.createDataSource().open(DataSpec(Uri.parse("https://example.test/subtitles/overcap.ass")))
            } catch (_: java.io.IOException) {
                capRejected = true
            }
            assertTrue(capRejected, "Spill growth past maxTotalSpillBytes must fail live")
            assertEquals(0, diskCache.activeSpillCount())
            assertEquals(0L, diskCache.activeSpillReservedBytes())

            // Emergency free-space floor also rejects spill when flash is nearly full.
            freeSpaceBytes = 32L * 1024L * 1024L
            val smallSpillPayload = ByteArray(1_200_000) { 'D'.code.toByte() }
            val factoryLowDisk = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = RecordingDataSourceFactory(smallSpillPayload, headers = emptyMap()),
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
                diskCache = diskCache,
            )
            var floorRejected = false
            try {
                factoryLowDisk.createDataSource().open(DataSpec(Uri.parse("https://example.test/subtitles/lowdisk.ass")))
            } catch (_: java.io.IOException) {
                floorRejected = true
            }
            assertTrue(floorRejected, "Spill below minSpillFreeStorageBytes must fail closed")
            assertEquals(0, diskCache.activeSpillCount())
            factory.release()
            factoryLowDisk.release()
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `disk cache enforces font count, font name length, manifest footer, reader pinning, and abort without refetch`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-hardening-test").toFile()
        try {
            val cache = AssSidecarDiskCache(
                cacheRoot = cacheRoot,
                maxCacheBytes = 4096L,
                minCacheableWireBytes = 1024L,
                usableSpaceProvider = { 10L * 1024L * 1024L * 1024L },
            )
            val uri = Uri.parse("https://example.test/subtitles/hardened.ass")
            val headers = mapOf("ETag" to listOf("\"h1\""))

            // 1. Oversized font name aborts persistent cache commit.
            val badNameWriter = assertNotNull(cache.beginWrite(uri, headers, 4096L))
            badNameWriter.openScriptOutputStream().use { it.write("[Events]\n".encodeToByteArray()) }
            val tooLongName = "a".repeat(AssSidecarDiskCache.MAX_CACHED_FONT_NAME_LENGTH + 1)
            assertTrue(!badNameWriter.onFontDecoded(tooLongName, byteArrayOf(1, 2, 3)))
            val badNameCommit = badNameWriter.finish(9L, 4096L, 1024L)
            assertTrue(badNameCommit is AssSidecarDiskCache.CommitResult.SmallInMemory)

            // 2. Exceeding MAX_CACHED_FONT_COUNT aborts persistent cache commit.
            val manyFontsWriter = assertNotNull(cache.beginWrite(uri, headers, 4096L))
            manyFontsWriter.openScriptOutputStream().use { it.write("[Events]\n".encodeToByteArray()) }
            for (i in 0 until AssSidecarDiskCache.MAX_CACHED_FONT_COUNT) {
                assertTrue(manyFontsWriter.onFontDecoded("f$i.ttf", byteArrayOf(1)))
            }
            assertTrue(!manyFontsWriter.onFontDecoded("overflow.ttf", byteArrayOf(1)))
            val manyFontsCommit = manyFontsWriter.finish(9L, 4096L, 1024L)
            assertTrue(manyFontsCommit is AssSidecarDiskCache.CommitResult.SmallInMemory)

            // 3. Valid entry pinned by reader survives eviction, and stale receiver Aborted throws instead of refetching.
            val writer = assertNotNull(cache.beginWrite(uri, headers, 4096L))
            writer.openScriptOutputStream().use { it.write("[Events]\nDialogue: ok\n".encodeToByteArray()) }
            assertTrue(writer.onFontDecoded("Valid.ttf", byteArrayOf(9, 8, 7, 6)))
            val committed = writer.finish(22L, 4096L, 1024L) as AssSidecarDiskCache.CommitResult.CachedOnDisk
            val entryDir = committed.file.parentFile!!

            val hit = cache.tryLoad(uri, headers, 4096L) { _, _ -> true } as AssSidecarDiskCache.LoadResult.Hit
            committed.onReleaseReader()
            assertTrue(cache.pinnedEntryCount() >= 1)
            assertTrue(entryDir.exists())
            hit.onReleaseReader()
            assertEquals(0, cache.pinnedEntryCount())

            // Stale font receiver aborts without downloading upstream body.
            val upstream = RecordingDataSourceFactory(ByteArray(4096) { 'Z'.code.toByte() }, headers = headers)
            val factory = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
                diskCache = cache,
                cachedFontReceiverFactory = { LibassBridge.FontReceiver { _, _ -> false } },
            )
            var abortedThrew = false
            try {
                factory.createDataSource().open(DataSpec(uri))
            } catch (_: java.io.IOException) {
                abortedThrew = true
            }
            assertTrue(abortedThrew, "Stale generation abort must fail instead of falling through to upstream")
            assertEquals(0L, upstream.bytesRead, "Aborted cache load must not download upstream body")
            factory.release()

            // 4. Truncated manifest (missing END footer) is rejected and purged.
            val manifestFile = File(entryDir, "manifest.txt")
            val truncatedLines = manifestFile.readLines(Charsets.UTF_8).dropLast(1)
            manifestFile.writeText(truncatedLines.joinToString("\n") + "\n", Charsets.UTF_8)
            assertEquals(
                AssSidecarDiskCache.LoadResult.Miss,
                cache.tryLoad(uri, headers, 4096L) { _, _ -> true },
            )
            assertTrue(!entryDir.exists(), "Truncated manifest entry should be purged")

            // 5. Vary: * disables caching; semantic query params isolate even with stableIdentity.
            assertNull(AssSidecarDiskCache.cacheKey(uri, headers + ("Vary" to listOf("*")), 4096L))
            val keyV1 = AssSidecarDiskCache.cacheKey(
                Uri.parse("https://silo.local/sub.ass?variant=signs&st=tok1"),
                headers,
                4096L,
                stableIdentity = "https://silo.local|track:1",
            )
            val keyV2 = AssSidecarDiskCache.cacheKey(
                Uri.parse("https://silo.local/sub.ass?variant=full&st=tok2"),
                headers,
                4096L,
                stableIdentity = "https://silo.local|track:1",
            )
            assertNotNull(keyV1)
            assertNotNull(keyV2)
            assertTrue(keyV1 != keyV2, "Semantic query params must differentiate keys even with stableIdentity")
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    @Test
    fun `null stripper fallback enforces conservative unstrippedFallbackMaxBytes cap`() {
        val payload = ByteArray(2048) { 'U'.code.toByte() }
        val upstream = RecordingDataSourceFactory(payload, headers = emptyMap())
        val factory = ReplayableSubtitleDataSourceFactory(
            upstreamFactory = upstream,
            maxBytes = 512L * 1024L * 1024L,
            unstrippedFallbackMaxBytes = 1024L,
            inlineFontStripperFactory = { _, _ -> null },
        )
        var rejected = false
        try {
            factory.createDataSource().open(DataSpec(Uri.parse("https://example.test/subtitles/huge-unstripped.ass")))
        } catch (_: java.io.IOException) {
            rejected = true
        }
        assertTrue(rejected, "Unstripped fallback must enforce unstrippedFallbackMaxBytes instead of 512 MiB")
        factory.release()
    }

    @Test
    fun `loading indicator gates on track selection and clears cleanly on deselect or close`() {
        val payload = "[Events]\nDialogue: ok\n".encodeToByteArray()
        val upstream = RecordingDataSourceFactory(payload, headers = emptyMap())
        val events = mutableListOf<Boolean>()
        val factory = ReplayableSubtitleDataSourceFactory(
            upstreamFactory = upstream,
            maxBytes = 10L * 1024L * 1024L,
            inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
            onLoadingChanged = { events += it },
            initiallySelected = false,
        )
        val uri = Uri.parse("https://example.test/subtitles/loading-gate.ass")

        // Unselected preloaded sidecar must never surface loading indicator.
        val probe = factory.createDataSource()
        probe.open(DataSpec(uri))
        assertTrue(events.isEmpty(), "Unselected sidecar must not show loading indicator")

        // Selecting while open shows loading; deselecting clears it immediately even before close().
        factory.setSelected(true)
        assertEquals(listOf(true), events)
        factory.setSelected(false)
        assertEquals(listOf(true, false), events)
        probe.close()
        assertEquals(listOf(true, false), events)

        // Normal selected open -> close emits balanced true/false and never sticks.
        factory.setSelected(true)
        val selectedReader = factory.createDataSource()
        selectedReader.open(DataSpec(uri))
        assertEquals(listOf(true, false, true), events)
        selectedReader.close()
        assertEquals(listOf(true, false, true, false), events)
        factory.release()
    }

    @Test
    fun `transcodes UTF-16LE and UTF-16BE ASS sidecars to UTF-8 before stripping and parsing`() {
        val plainAss = buildString {
            append("[Script Info]\r\nPlayResX: 1920\r\n")
            append("[Events]\r\n")
            append("Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,上不😀Test\r\n")
        }
        val cases = listOf(
            "utf16le" to (byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + plainAss.toByteArray(Charsets.UTF_16LE)),
            "utf16be" to (byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + plainAss.toByteArray(Charsets.UTF_16BE)),
        )
        for ((name, encoded) in cases) {
            // Use odd 7-byte read chunks to stress BOM probing, odd-byte carry, and surrogate pairs.
            val upstream = RecordingDataSourceFactory(encoded, headers = emptyMap(), maxReadChunkSize = 7)
            val factory = ReplayableSubtitleDataSourceFactory(
                upstreamFactory = upstream,
                maxBytes = 10L * 1024L * 1024L,
                inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
            )
            val ds = factory.createDataSource()
            ds.open(DataSpec(Uri.parse("https://example.test/subtitles/$name.ass")))
            val resultUtf8 = ds.readAll().toString(Charsets.UTF_8)
            ds.close()
            factory.release()
            assertEquals(plainAss, resultUtf8, "Failed UTF-8 transcoding for $name")
        }
    }

    @Test
    fun `release occurring during upstream open aborts load before reading body`() {
        val payload = ByteArray(16_384) { 'R'.code.toByte() }
        lateinit var factory: ReplayableSubtitleDataSourceFactory
        val upstream = RecordingDataSourceFactory(
            payload = payload,
            headers = emptyMap(),
            onOpen = { factory.release() },
        )
        factory = ReplayableSubtitleDataSourceFactory(
            upstreamFactory = upstream,
            maxBytes = 10L * 1024L * 1024L,
            inlineFontStripperFactory = { sink, _ -> passThroughStripper(sink) },
        )
        var aborted = false
        try {
            factory.createDataSource().open(DataSpec(Uri.parse("https://example.test/subtitles/released-mid-open.ass")))
        } catch (_: java.io.IOException) {
            aborted = true
        }
        assertTrue(aborted, "Release during upstream.open() must abort immediately")
        assertEquals(0L, upstream.bytesRead, "Aborted load must not read upstream response body")
    }

    @Test
    fun `fallbackFromStaging adopts staged script without double-counting free space and rejects oversized cached fonts`() {
        val cacheRoot = Files.createTempDirectory("silo-ass-staging-adopt-test").toFile()
        try {
            // Start with plenty of free space so beginWrite succeeds, then simulate free space
            // sitting just 1 MiB above the 64 MiB spill floor when a 2 MiB script finishes staging
            // and falls back to TempOnDisk (allFontsComplete = false).
            var freeSpaceBytes = 10L * 1024L * 1024L * 1024L
            val cache = AssSidecarDiskCache(
                cacheRoot = cacheRoot,
                maxCacheBytes = 64L * 1024L * 1024L,
                minCacheableWireBytes = 1024L,
                minFreeStorageBytes = 512L * 1024L * 1024L,
                minSpillFreeStorageBytes = 64L * 1024L * 1024L,
                maxSingleFontBytes = 16L,
                usableSpaceProvider = { freeSpaceBytes },
            )
            val uri = Uri.parse("https://example.test/subtitles/adopt.ass")
            val headers = mapOf("ETag" to listOf("\"adopt-v1\""))
            val scriptBytes = ByteArray(2 * 1024 * 1024) { 'A'.code.toByte() }

            val writer = assertNotNull(cache.beginWrite(uri, headers, 4L * 1024L * 1024L))
            writer.openScriptOutputStream().use { it.write(scriptBytes) }
            // Free space is now 65 MiB (already reflecting the 2 MiB staged file on disk).
            freeSpaceBytes = 65L * 1024L * 1024L
            val fallback = writer.finish(
                strippedScriptBytes = scriptBytes.size.toLong(),
                totalWireBytes = 4L * 1024L * 1024L,
                smallInMemoryMaxBytes = 1024L * 1024L,
                allFontsComplete = false,
            )
            assertTrue(fallback is AssSidecarDiskCache.CommitResult.TempOnDisk)
            assertEquals(scriptBytes.size.toLong(), fallback.length)
            fallback.reservation.release()

            // Oversized cached font (> maxSingleFontBytes = 16) is rejected on tryLoad.
            freeSpaceBytes = 10L * 1024L * 1024L * 1024L
            val fontUri = Uri.parse("https://example.test/subtitles/bigfont.ass")
            val w2 = assertNotNull(cache.beginWrite(fontUri, headers, 4096L))
            w2.openScriptOutputStream().use { it.write("[Events]\n".encodeToByteArray()) }
            assertTrue(w2.onFontDecoded("Huge.ttf", ByteArray(32) { 1 }))
            val committed = w2.finish(9L, 4096L, 1024L) as AssSidecarDiskCache.CommitResult.CachedOnDisk
            committed.onReleaseReader()
            assertEquals(
                AssSidecarDiskCache.LoadResult.Miss,
                cache.tryLoad(fontUri, headers, 4096L) { _, _ -> true },
            )
            assertTrue(!committed.file.exists(), "Oversized font entry should be purged on load")
        } finally {
            cacheRoot.deleteRecursively()
        }
    }

    private fun passThroughStripper(
        sink: OutputStream,
        observer: LibassBridge.FontReceiver? = null,
        decodedFont: Pair<String, ByteArray>? = null,
    ): LibassBridge.InlineFontStreamStripper =
        object : LibassBridge.InlineFontStreamStripper {
            private var written = 0L

            override fun feed(chunk: ByteArray, offset: Int, length: Int) {
                sink.write(chunk, offset, length)
                written += length
            }

            override fun finish(): ByteArray {
                sink.flush()
                return ByteArray(0)
            }

            override fun finishToSink(): LibassBridge.StripResult {
                sink.flush()
                var fontCount = 0
                var fontBytes = 0L
                if (decodedFont != null) {
                    observer?.addFont(decodedFont.first, decodedFont.second)
                    fontCount = 1
                    fontBytes = decodedFont.second.size.toLong()
                }
                return LibassBridge.StripResult(written, fontCount, fontBytes, false)
            }
        }
}

private class RecordingDataSourceFactory(
    val payload: ByteArray,
    val headers: Map<String, List<String>> = mapOf("ETag" to listOf("\"subtitle\"")),
    val throwOnClose: Boolean = false,
    val maxReadChunkSize: Int = Int.MAX_VALUE,
    val onOpen: (() -> Unit)? = null,
) : DataSource.Factory {
    var openCount = 0
    var bytesRead = 0L

    override fun createDataSource(): DataSource = object : DataSource {
        private var uri: Uri? = null
        private var position = 0
        private var limit = 0

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            openCount++
            onOpen?.invoke()
            uri = dataSpec.uri
            position = dataSpec.position.toInt()
            limit = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                payload.size
            } else {
                minOf(payload.size, position + dataSpec.length.toInt())
            }
            return (limit - position).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= limit) return C.RESULT_END_OF_INPUT
            val count = minOf(length, maxReadChunkSize, limit - position)
            payload.copyInto(buffer, offset, position, position + count)
            position += count
            bytesRead += count
            return count
        }

        override fun getUri(): Uri? = uri

        override fun getResponseHeaders(): Map<String, List<String>> = headers

        override fun close() {
            uri = null
            if (throwOnClose) {
                throw java.io.IOException("Simulated upstream close failure")
            }
        }
    }
}

private fun DataSource.readAll(): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (true) {
        val read = read(buffer, 0, buffer.size)
        if (read == C.RESULT_END_OF_INPUT) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

package org.siloserver.silo.common.player

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import org.siloserver.silo.common.io.checkedLimitedByteCount
import org.siloserver.silo.common.player.subtitle.AssSidecarDiskCache
import org.siloserver.silo.libass.LibassBridge

/**
 * Buffers one parsed-text subtitle response and replays later opens locally.
 *
 * Media3's [androidx.media3.extractor.text.SubtitleExtractor] reads the whole
 * sidecar to publish cues. A start-position seek can then reopen the same URI
 * from byte zero so the extractor can rebuild its seeked output. When that
 * second network read shares a [androidx.media3.exoplayer.source.MergingMediaSource]
 * with HLS, Media3 may close its load gate after the first video segment. The
 * subtitle response then remains backpressured and the primary source cannot
 * continue loading. Reading the bounded text artifact during [DataSource.open]
 * makes the first request atomic from Media3's perspective and lets every
 * subsequent extractor open read the same immutable bytes without HTTP.
 *
 * Large ASS/SSA scripts (> 1 MiB stripped) and disk-cached ASS sidecars replay
 * directly from flash storage via [RandomAccessFile] so they never allocate
 * multi-megabyte contiguous arrays on the Java ART heap. UTF-16LE/BE ASS
 * sidecars are incrementally transcoded to UTF-8 before inline `[Fonts]`
 * stripping so both the font extractor and native libass parse them cleanly.
 *
 * A factory instance belongs to one subtitle child source, so its cache cannot
 * leak between tracks, sessions, or media mounts. Calling [prepare] after
 * [release] allocates a fresh cache generation so Media3 can safely re-prepare
 * a previously released source.
 */
@OptIn(UnstableApi::class)
internal class ReplayableSubtitleDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
    private val maxBytes: Long = MAX_SUBTITLE_BYTES,
    private val unstrippedFallbackMaxBytes: Long = MAX_SUBTITLE_BYTES,
    private val maxStrippedScriptBytes: Long = MAX_ASS_STRIPPED_SCRIPT_BYTES,
    private val sidecarLoadScopeFactory: (() -> LibassBridge.SidecarLoadScope)? = null,
    private val inlineFontStripperFactory: ((OutputStream, LibassBridge.FontReceiver?) -> LibassBridge.InlineFontStreamStripper?)? = null,
    private val diskCache: AssSidecarDiskCache? = null,
    private val cachedFontReceiverFactory: (() -> LibassBridge.FontReceiver)? = null,
    private val stableCacheIdentity: String? = null,
    private val onLoadingChanged: ((Boolean) -> Unit)? = null,
    initiallySelected: Boolean = true,
) : DataSource.Factory {
    private val cacheLock = Any()
    private var activeCache = ReplayableSubtitleCache()

    private val loadingLock = Any()
    private var selected: Boolean = initiallySelected
    private var activeLoadingCount: Int = 0
    private var reportedLoading: Boolean = false

    override fun createDataSource(): DataSource {
        val boundCache = synchronized(cacheLock) { activeCache }
        return ReplayableSubtitleDataSource(
            upstream = upstreamFactory.createDataSource(),
            cache = boundCache,
            maxBytes = maxBytes,
            unstrippedFallbackMaxBytes = unstrippedFallbackMaxBytes,
            maxStrippedScriptBytes = maxStrippedScriptBytes,
            sidecarLoadScopeFactory = sidecarLoadScopeFactory,
            inlineFontStripperFactory = inlineFontStripperFactory,
            diskCache = diskCache,
            cachedFontReceiverFactory = cachedFontReceiverFactory,
            stableCacheIdentity = stableCacheIdentity,
            onLoadStarted = ::onLoadStarted,
            onLoadEnded = ::onLoadEnded,
        )
    }

    /**
     * Updates whether this sidecar track is currently selected by the player.
     * Unselected sidecars never surface [onLoadingChanged], and deselecting a
     * track clears any active loading indicator immediately.
     */
    fun setSelected(isSelected: Boolean) {
        val transition = synchronized(loadingLock) {
            selected = isSelected
            recomputeLoadingTransitionLocked()
        }
        if (transition != null) {
            onLoadingChanged?.invoke(transition)
        }
    }

    private fun onLoadStarted() {
        val transition = synchronized(loadingLock) {
            activeLoadingCount++
            recomputeLoadingTransitionLocked()
        }
        if (transition != null) {
            onLoadingChanged?.invoke(transition)
        }
    }

    private fun onLoadEnded() {
        val transition = synchronized(loadingLock) {
            activeLoadingCount = (activeLoadingCount - 1).coerceAtLeast(0)
            recomputeLoadingTransitionLocked()
        }
        if (transition != null) {
            onLoadingChanged?.invoke(transition)
        }
    }

    private fun recomputeLoadingTransitionLocked(): Boolean? {
        val desired = selected && activeLoadingCount > 0
        if (desired == reportedLoading) return null
        reportedLoading = desired
        return desired
    }

    /**
     * Re-arms the factory with a fresh replay-cache generation when Media3
     * prepares (or re-prepares after [release]) the owning media source.
     */
    fun prepare() {
        synchronized(cacheLock) {
            if (activeCache.isReleased()) {
                activeCache = ReplayableSubtitleCache()
            }
        }
    }

    /**
     * Releases any cached spill file or disk-cache pin owned by the current
     * generation once Media3 tears down the [androidx.media3.exoplayer.source.MediaSource].
     * Deletion is deferred while any active [DataSource] reader still holds
     * the file open and runs as soon as the last reader closes.
     */
    fun release() {
        setSelected(false)
        val currentCache = synchronized(cacheLock) { activeCache }
        val removed = synchronized(currentCache) {
            currentCache.released = true
            val previous = currentCache.entry
            currentCache.entry = null
            previous
        }
        removed?.payload?.releaseOwnedResources()
    }
}

private sealed interface ReplayPayload {
    val length: Long

    fun acquireReader(): Boolean = true

    fun releaseReader() = Unit

    fun releaseOwnedResources() = Unit

    class InMemory(val bytes: ByteArray) : ReplayPayload {
        override val length: Long get() = bytes.size.toLong()
    }

    class OnDisk(
        val file: File,
        override val length: Long,
        private val onRelease: (() -> Unit)? = null,
    ) : ReplayPayload {
        private val stateLock = Any()
        private var activeReaders = 0
        private var disposed = false
        private var releasedCallbackInvoked = false

        override fun acquireReader(): Boolean = synchronized(stateLock) {
            if (disposed) return false
            activeReaders++
            true
        }

        override fun releaseReader() {
            val callback = synchronized(stateLock) {
                if (activeReaders > 0) activeReaders--
                takeReleaseCallbackIfReadyLocked()
            }
            callback?.invoke()
        }

        override fun releaseOwnedResources() {
            val callback = synchronized(stateLock) {
                disposed = true
                takeReleaseCallbackIfReadyLocked()
            }
            callback?.invoke()
        }

        private fun takeReleaseCallbackIfReadyLocked(): (() -> Unit)? {
            if (!disposed || activeReaders > 0 || releasedCallbackInvoked) return null
            releasedCallbackInvoked = true
            return onRelease
        }
    }
}

private data class ReplayableSubtitleEntry(
    val requestedUri: Uri,
    val resolvedUri: Uri,
    val responseHeaders: Map<String, List<String>>,
    val payload: ReplayPayload,
)

private class ReplayableSubtitleCache {
    var entry: ReplayableSubtitleEntry? = null
    @Volatile
    var released: Boolean = false

    fun isReleased(): Boolean = released
}

@OptIn(UnstableApi::class)
private class ReplayableSubtitleDataSource(
    private val upstream: DataSource,
    private val cache: ReplayableSubtitleCache,
    private val maxBytes: Long,
    private val unstrippedFallbackMaxBytes: Long,
    private val maxStrippedScriptBytes: Long,
    private val sidecarLoadScopeFactory: (() -> LibassBridge.SidecarLoadScope)?,
    private val inlineFontStripperFactory: ((OutputStream, LibassBridge.FontReceiver?) -> LibassBridge.InlineFontStreamStripper?)?,
    private val diskCache: AssSidecarDiskCache?,
    private val cachedFontReceiverFactory: (() -> LibassBridge.FontReceiver)?,
    private val stableCacheIdentity: String?,
    private val onLoadStarted: () -> Unit,
    private val onLoadEnded: () -> Unit,
) : DataSource {
    private var replay: ReplayableSubtitleEntry? = null
    private var replayDiskFile: RandomAccessFile? = null
    private var replayPosition = 0L
    private var replayLimit = 0L
    private var upstreamOpen = false
    private var loadingReported = false

    private val isAssStrippingEnabled: Boolean
        get() = sidecarLoadScopeFactory != null || inlineFontStripperFactory != null

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        close()

        if (cache.isReleased()) {
            throw IOException("Subtitle data source factory was released")
        }

        val trackLoading = isAssStrippingEnabled
        if (trackLoading) {
            beginLoadingIndicator()
        }
        try {
            val existing = synchronized(cache) {
                if (cache.released) null else cache.entry
            }?.takeIf { it.requestedUri == dataSpec.uri }
            if (existing != null) {
                try {
                    return openReplay(existing, dataSpec)
                } catch (missing: FileNotFoundException) {
                    if (cache.isReleased()) throw missing
                    // Disk cache file was purged between opens; drop stale entry and re-fetch.
                    synchronized(cache) {
                        if (cache.entry === existing) {
                            cache.entry = null
                        }
                    }
                    existing.payload.releaseOwnedResources()
                }
            }

            if (!dataSpec.isWholeResourceFromStart()) {
                // When inline font stripping is active, byte offsets in dataSpec refer
                // to the stripped script, NOT the raw upstream resource. Re-fetch from
                // byte 0 and strip before serving the requested range.
                if (!isAssStrippingEnabled) {
                    val length = upstream.open(dataSpec)
                    upstreamOpen = true
                    return length
                }
            }

            val fetchSpec = if (dataSpec.isWholeResourceFromStart()) {
                dataSpec
            } else {
                dataSpec.buildUpon()
                    .setPosition(0L)
                    .setLength(C.LENGTH_UNSET.toLong())
                    .build()
            }

            var attempt = 0
            while (true) {
                if (cache.isReleased()) {
                    throw IOException("Subtitle data source factory was released")
                }
                val published = fetchAndPublish(dataSpec, fetchSpec)
                try {
                    return openReplay(published, dataSpec)
                } catch (missing: FileNotFoundException) {
                    if (cache.isReleased()) throw missing
                    // Disk cache entry was evicted concurrently between tryLoad/commit
                    // and RandomAccessFile open; drop it and re-fetch once.
                    synchronized(cache) {
                        if (cache.entry === published) {
                            cache.entry = null
                        }
                    }
                    published.payload.releaseOwnedResources()
                    if (attempt++ >= 1) throw missing
                }
            }
        } catch (error: Throwable) {
            endLoadingIndicator()
            throw error
        }
    }

    private fun fetchAndPublish(
        originalSpec: DataSpec,
        fetchSpec: DataSpec,
    ): ReplayableSubtitleEntry {
        if (cache.isReleased()) {
            throw IOException("Subtitle data source factory was released")
        }
        // Capture handler + media generation BEFORE opening upstream so a slow
        // HTTP response from a retired item can never inject fonts into a new item.
        val loadScope = sidecarLoadScopeFactory?.invoke()
        if (loadScope != null && !loadScope.isActive()) {
            throw IOException("ASS sidecar load aborted: media generation already retired")
        }
        var ownedPayload: ReplayPayload? = null
        try {
            val startNs = System.nanoTime()
            val declaredLength = upstream.open(fetchSpec)
            upstreamOpen = true
            val resolvedUri = upstream.uri ?: fetchSpec.uri
            val responseHeaders = upstream.responseHeaders
            try {
                checkStillActive(loadScope)
                if (declaredLength >= 0L) {
                    checkedLimitedByteCount(
                        currentBytes = 0L,
                        additionalBytes = declaredLength,
                        maxBytes = maxBytes,
                        limitName = "subtitle",
                    )
                }
                val fontReceiver = when {
                    loadScope != null -> loadScope.inlineFontReceiver()
                    cachedFontReceiverFactory != null -> cachedFontReceiverFactory.invoke()
                    else -> null
                }
                val cacheResult = if (diskCache != null && fontReceiver != null) {
                    diskCache.tryLoad(
                        uri = resolvedUri,
                        responseHeaders = responseHeaders,
                        declaredLength = declaredLength,
                        stableIdentity = stableCacheIdentity,
                        fontReceiver = fontReceiver,
                    )
                } else {
                    AssSidecarDiskCache.LoadResult.Miss
                }
                ownedPayload = when (cacheResult) {
                    is AssSidecarDiskCache.LoadResult.Hit -> {
                        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                        Log.i(
                            SUBTITLE_LOAD_TAG,
                            "ASS disk cache HIT: skipped ${declaredLength / (1024 * 1024)} MiB body download, " +
                                "loaded ${cacheResult.fontCount} fonts (${cacheResult.fontBytes / (1024 * 1024)} MiB) + " +
                                "${formatScriptSize(cacheResult.scriptBytes)} script in ${elapsedMs}ms",
                        )
                        ReplayPayload.OnDisk(
                            file = cacheResult.scriptFile,
                            length = cacheResult.scriptBytes,
                            onRelease = cacheResult.onReleaseReader,
                        )
                    }
                    is AssSidecarDiskCache.LoadResult.Aborted -> {
                        throw IOException("ASS sidecar load aborted due to media generation change")
                    }
                    is AssSidecarDiskCache.LoadResult.Miss -> {
                        loadFromUpstream(resolvedUri, responseHeaders, declaredLength, startNs, loadScope)
                    }
                }
            } finally {
                upstreamOpen = false
                upstream.close()
            }
            val payload = ownedPayload
            val entry = ReplayableSubtitleEntry(
                requestedUri = originalSpec.uri,
                resolvedUri = resolvedUri,
                responseHeaders = responseHeaders,
                payload = payload,
            )
            var discardedPayload: ReplayPayload? = null
            var sourceAlreadyReleased = false
            val published = synchronized(cache) {
                if (cache.released || (loadScope != null && !loadScope.isActive())) {
                    sourceAlreadyReleased = true
                    entry
                } else {
                    val current = cache.entry
                    if (current != null && current.requestedUri == originalSpec.uri) {
                        discardedPayload = entry.payload
                        current
                    } else {
                        discardedPayload = current?.payload
                        cache.entry = entry
                        entry
                    }
                }
            }
            // Ownership transferred to either `cache.entry` or `discardedPayload`.
            ownedPayload = null
            discardedPayload?.releaseOwnedResources()
            if (sourceAlreadyReleased) {
                entry.payload.releaseOwnedResources()
                throw IOException("Subtitle data source factory was released during load")
            }
            return published
        } catch (error: Throwable) {
            ownedPayload?.releaseOwnedResources()
            throw error
        }
    }

    @Throws(IOException::class)
    private fun checkStillActive(loadScope: LibassBridge.SidecarLoadScope?) {
        if (cache.isReleased()) {
            throw IOException("Subtitle data source factory was released during load")
        }
        if (loadScope != null && !loadScope.isActive()) {
            throw IOException("ASS sidecar load aborted due to media generation change")
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val entry = replay ?: return upstream.read(buffer, offset, length)
        if (replayPosition >= replayLimit) return C.RESULT_END_OF_INPUT
        val count = minOf(length.toLong(), replayLimit - replayPosition).toInt()
        if (count <= 0) return 0
        return when (val payload = entry.payload) {
            is ReplayPayload.InMemory -> {
                val pos = replayPosition.toInt()
                payload.bytes.copyInto(
                    destination = buffer,
                    destinationOffset = offset,
                    startIndex = pos,
                    endIndex = pos + count,
                )
                replayPosition += count
                count
            }
            is ReplayPayload.OnDisk -> {
                val raf = replayDiskFile ?: return C.RESULT_END_OF_INPUT
                val bytesRead = raf.read(buffer, offset, count)
                if (bytesRead == -1) {
                    throw IOException(
                        "Unexpected EOF reading cached subtitle at $replayPosition / $replayLimit bytes",
                    )
                }
                replayPosition += bytesRead
                bytesRead
            }
        }
    }

    override fun getUri(): Uri? = replay?.resolvedUri ?: upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        replay?.responseHeaders ?: upstream.responseHeaders

    override fun close() {
        try {
            if (upstreamOpen) {
                upstreamOpen = false
                upstream.close()
            }
        } finally {
            val raf = replayDiskFile
            replayDiskFile = null
            if (raf != null) {
                try {
                    raf.close()
                } catch (_: IOException) {
                }
            }
            val activeEntry = replay
            replay = null
            replayPosition = 0L
            replayLimit = 0L
            activeEntry?.payload?.releaseReader()
            endLoadingIndicator()
        }
    }

    private fun beginLoadingIndicator() {
        if (loadingReported) return
        loadingReported = true
        onLoadStarted()
    }

    private fun endLoadingIndicator() {
        if (!loadingReported) return
        loadingReported = false
        onLoadEnded()
    }

    private fun openReplay(entry: ReplayableSubtitleEntry, dataSpec: DataSpec): Long {
        if (!entry.payload.acquireReader()) {
            throw FileNotFoundException("Subtitle replay payload was already disposed")
        }
        try {
            val totalLength = entry.payload.length
            val position = dataSpec.position
            if (position < 0L || position > totalLength) {
                throw IOException(
                    "Subtitle replay position $position is outside $totalLength bytes",
                )
            }
            val requestedLength = dataSpec.length
            val available = totalLength - position
            val exposedLength = if (requestedLength == C.LENGTH_UNSET.toLong()) {
                available
            } else {
                minOf(available, requestedLength)
            }
            if (entry.payload is ReplayPayload.OnDisk) {
                val raf = RandomAccessFile(entry.payload.file, "r")
                try {
                    if (position > 0L) {
                        raf.seek(position)
                    }
                    replayDiskFile = raf
                } catch (error: Throwable) {
                    try {
                        raf.close()
                    } catch (_: IOException) {
                    }
                    throw error
                }
            }
            replay = entry
            replayPosition = position
            replayLimit = position + exposedLength
            return exposedLength
        } catch (error: Throwable) {
            entry.payload.releaseReader()
            throw error
        }
    }

    private fun loadFromUpstream(
        resolvedUri: Uri,
        responseHeaders: Map<String, List<String>>,
        declaredLength: Long,
        startNs: Long,
        loadScope: LibassBridge.SidecarLoadScope?,
    ): ReplayPayload {
        if (!isAssStrippingEnabled) {
            return ReplayPayload.InMemory(readPlainUpstreamBytes())
        }

        var writer = diskCache?.beginWrite(
            uri = resolvedUri,
            responseHeaders = responseHeaders,
            declaredLength = declaredLength,
            stableIdentity = stableCacheIdentity,
        )
        val initialCacheSkipReason = if (writer == null && diskCache != null) {
            diskCache.diagnoseSkipReason(resolvedUri, responseHeaders, declaredLength, stableCacheIdentity)
        } else {
            null
        }
        var spillingSink: SpillingScriptOutputStream? = null
        var scriptOut: OutputStream? = null
        return try {
            val observer = writer?.let { w ->
                LibassBridge.FontReceiver { name, data ->
                    w.onFontDecoded(name, data)
                }
            }
            scriptOut = if (writer != null) {
                writer.openScriptOutputStream()
            } else {
                newSpillingSink().also { spillingSink = it }
            }

            val stripper = when {
                loadScope != null -> loadScope.newInlineFontStripper(
                    maxStrippedScriptBytes,
                    scriptOut,
                    observer,
                )
                inlineFontStripperFactory != null -> inlineFontStripperFactory.invoke(scriptOut, observer)
                else -> null
            }
            val effectiveMaxBytes = if (stripper != null) {
                maxBytes
            } else {
                minOf(maxBytes, unstrippedFallbackMaxBytes)
            }
            if (stripper == null) {
                if (writer != null) {
                    // Never stage or commit an unstripped ASS file (still containing [Fonts])
                    // into the persistent stripped-script disk cache.
                    closeQuietly(scriptOut)
                    writer.abort()
                    writer = null
                    scriptOut = newSpillingSink().also { spillingSink = it }
                }
                if (declaredLength >= 0L) {
                    checkedLimitedByteCount(
                        currentBytes = 0L,
                        additionalBytes = declaredLength,
                        maxBytes = effectiveMaxBytes,
                        limitName = "subtitle",
                    )
                }
            }

            val activeOut = scriptOut
            val buffer = ByteArray(ASS_SUBTITLE_READ_BUFFER_SIZE)
            var totalWire = 0L
            var totalFallbackOutput = 0L
            val transcoder = Utf16ToUtf8Transcoder { utf8Bytes, utf8Off, utf8Len ->
                if (stripper != null) {
                    stripper.feed(utf8Bytes, utf8Off, utf8Len)
                } else {
                    totalFallbackOutput = checkedLimitedByteCount(
                        currentBytes = totalFallbackOutput,
                        additionalBytes = utf8Len.toLong(),
                        maxBytes = effectiveMaxBytes,
                        limitName = "subtitle",
                    )
                    activeOut.write(utf8Bytes, utf8Off, utf8Len)
                }
            }
            while (true) {
                checkStillActive(loadScope)
                val read = upstream.read(buffer, 0, buffer.size)
                if (read == C.RESULT_END_OF_INPUT) break
                if (read > 0) {
                    totalWire = checkedLimitedByteCount(
                        currentBytes = totalWire,
                        additionalBytes = read.toLong(),
                        maxBytes = effectiveMaxBytes,
                        limitName = "subtitle",
                    )
                    transcoder.feed(buffer, 0, read)
                }
            }
            checkStillActive(loadScope)
            transcoder.finish()

            val stripResult = if (stripper != null) {
                stripper.finishToSink()
            } else {
                activeOut.flush()
                null
            }
            val strippedBytes = stripResult?.strippedBytes ?: totalFallbackOutput
            activeOut.close()
            scriptOut = null

            val activeWriter = writer
            var cacheOutcome = initialCacheSkipReason?.let { "spill:$it" } ?: "memory"
            val payload = if (activeWriter != null && stripResult != null) {
                when (
                    val committed = activeWriter.finish(
                        strippedScriptBytes = strippedBytes,
                        totalWireBytes = totalWire,
                        smallInMemoryMaxBytes = SPILL_TO_DISK_THRESHOLD_BYTES,
                        allFontsComplete = stripResult.allFontsCaptured,
                    )
                ) {
                    is AssSidecarDiskCache.CommitResult.CachedOnDisk -> {
                        cacheOutcome = "disk-cached"
                        ReplayPayload.OnDisk(
                            file = committed.file,
                            length = committed.length,
                            onRelease = committed.onReleaseReader,
                        )
                    }
                    is AssSidecarDiskCache.CommitResult.TempOnDisk -> {
                        cacheOutcome = "disk-spill:cap_or_staging"
                        ReplayPayload.OnDisk(committed.reservation.file, committed.length) {
                            committed.reservation.release()
                        }
                    }
                    is AssSidecarDiskCache.CommitResult.SmallInMemory -> {
                        cacheOutcome = "memory:unpersisted"
                        ReplayPayload.InMemory(committed.bytes)
                    }
                }
            } else {
                activeWriter?.abort()
                spillingSink!!.toReplayPayload().also { result ->
                    if (result is ReplayPayload.OnDisk && initialCacheSkipReason == null) {
                        cacheOutcome = "disk-spill"
                    }
                }
            }

            if (totalWire >= LOG_ASS_WIRE_THRESHOLD_BYTES || strippedBytes >= SPILL_TO_DISK_THRESHOLD_BYTES) {
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val fontsSummary = stripResult?.let {
                    "${it.decodedFontCount} fonts (${it.decodedFontBytes / (1024 * 1024)} MiB) + "
                }.orEmpty()
                Log.i(
                    SUBTITLE_LOAD_TAG,
                    "ASS stream loaded: ${totalWire / (1024 * 1024)} MiB wire -> " +
                        "$fontsSummary${formatScriptSize(strippedBytes)} script " +
                        "($cacheOutcome, stableId=${stableCacheIdentity != null}) in ${elapsedMs}ms",
                )
            }
            payload
        } catch (error: Throwable) {
            closeQuietly(scriptOut)
            writer?.abort()
            spillingSink?.abort()
            Log.w(
                SUBTITLE_LOAD_TAG,
                "ASS sidecar load failed (declaredLength=$declaredLength, maxBytes=$maxBytes)",
                error,
            )
            throw error
        }
    }

    private fun newSpillingSink(): SpillingScriptOutputStream =
        SpillingScriptOutputStream(
            thresholdBytes = SPILL_TO_DISK_THRESHOLD_BYTES,
            createSpillReservation = { initialBytes ->
                diskCache?.createSpillFile(initialReservedBytes = initialBytes)
                    ?: FallbackTempSpillReservation(File.createTempFile("silo-ass-spill-", ".ass"))
            },
        )

    private fun readPlainUpstreamBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_SUBTITLE_READ_BUFFER_SIZE)
        var total = 0L
        while (true) {
            if (cache.isReleased()) {
                throw IOException("Subtitle data source factory was released during load")
            }
            val read = upstream.read(buffer, 0, buffer.size)
            if (read == C.RESULT_END_OF_INPUT) break
            if (read > 0) {
                total = checkedLimitedByteCount(
                    currentBytes = total,
                    additionalBytes = read.toLong(),
                    maxBytes = maxBytes,
                    limitName = "subtitle",
                )
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun closeQuietly(stream: OutputStream?) {
        if (stream == null) return
        try {
            stream.close()
        } catch (_: IOException) {
        }
    }
}

/**
 * Detects a UTF-16LE (`FF FE`) or UTF-16BE (`FE FF`) BOM on the first two bytes
 * of an ASS stream and incrementally transcodes it to UTF-8 so both byte-oriented
 * `[Fonts]` stripping and native libass (`ass_process_data`, which stops at NUL
 * bytes) process the script cleanly. Non-UTF-16 streams pass through untouched
 * with zero copies.
 */
private class Utf16ToUtf8Transcoder(
    private val emit: (ByteArray, Int, Int) -> Unit,
) {
    private var mode = MODE_PROBING
    private val probe = ByteArray(2)
    private var probeLen = 0
    private var hasPendingByte = false
    private var pendingByte = 0
    private var pendingHighSurrogate = -1
    private var outBuf = ByteArray(0)

    @Throws(IOException::class)
    fun feed(data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        var pos = offset
        var remaining = length
        if (mode == MODE_PROBING) {
            val take = minOf(2 - probeLen, remaining)
            data.copyInto(probe, destinationOffset = probeLen, startIndex = pos, endIndex = pos + take)
            probeLen += take
            pos += take
            remaining -= take
            if (probeLen < 2) return
            val b0 = probe[0].toInt() and 0xFF
            val b1 = probe[1].toInt() and 0xFF
            mode = when {
                b0 == 0xFF && b1 == 0xFE -> MODE_UTF16_LE
                b0 == 0xFE && b1 == 0xFF -> MODE_UTF16_BE
                else -> MODE_PASSTHROUGH
            }
            if (mode == MODE_PASSTHROUGH) {
                emit(probe, 0, 2)
                if (remaining > 0) emit(data, pos, remaining)
                return
            }
            if (remaining <= 0) return
        }
        if (mode == MODE_PASSTHROUGH) {
            emit(data, pos, remaining)
            return
        }
        transcodeChunk(data, pos, remaining)
    }

    @Throws(IOException::class)
    fun finish() {
        when (mode) {
            MODE_PROBING -> {
                if (probeLen > 0) emit(probe, 0, probeLen)
            }
            MODE_UTF16_LE, MODE_UTF16_BE -> {
                val needed = (if (pendingHighSurrogate >= 0) 3 else 0) + (if (hasPendingByte) 3 else 0)
                if (needed > 0) {
                    if (outBuf.size < needed) outBuf = ByteArray(needed)
                    var outLen = 0
                    if (pendingHighSurrogate >= 0) {
                        outLen = writeUtf8(0xFFFD, outBuf, outLen)
                        pendingHighSurrogate = -1
                    }
                    if (hasPendingByte) {
                        outLen = writeUtf8(0xFFFD, outBuf, outLen)
                        hasPendingByte = false
                    }
                    emit(outBuf, 0, outLen)
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun transcodeChunk(data: ByteArray, offset: Int, length: Int) {
        val totalBytes = length + if (hasPendingByte) 1 else 0
        val maxUtf8Bytes = ((totalBytes / 2) + 2) * 4
        if (outBuf.size < maxUtf8Bytes) {
            outBuf = ByteArray(maxUtf8Bytes)
        }
        val le = mode == MODE_UTF16_LE
        var pos = offset
        val end = offset + length
        var outLen = 0

        if (hasPendingByte && pos < end) {
            val b0 = pendingByte
            val b1 = data[pos++].toInt() and 0xFF
            hasPendingByte = false
            val unit = if (le) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)
            outLen = appendUtf16Unit(unit, outBuf, outLen)
        }
        while (pos + 1 < end) {
            val b0 = data[pos++].toInt() and 0xFF
            val b1 = data[pos++].toInt() and 0xFF
            val unit = if (le) (b0 or (b1 shl 8)) else ((b0 shl 8) or b1)
            outLen = appendUtf16Unit(unit, outBuf, outLen)
        }
        if (pos < end) {
            pendingByte = data[pos].toInt() and 0xFF
            hasPendingByte = true
        }
        if (outLen > 0) {
            emit(outBuf, 0, outLen)
        }
    }

    private fun appendUtf16Unit(unit: Int, dst: ByteArray, outLenInitial: Int): Int {
        var outLen = outLenInitial
        if (pendingHighSurrogate >= 0) {
            if (unit in 0xDC00..0xDFFF) {
                val cp = 0x10000 + (((pendingHighSurrogate - 0xD800) shl 10) or (unit - 0xDC00))
                pendingHighSurrogate = -1
                return writeUtf8(cp, dst, outLen)
            } else {
                outLen = writeUtf8(0xFFFD, dst, outLen)
                pendingHighSurrogate = -1
            }
        }
        if (unit in 0xD800..0xDBFF) {
            pendingHighSurrogate = unit
            return outLen
        }
        val cp = if (unit in 0xDC00..0xDFFF) 0xFFFD else unit
        return writeUtf8(cp, dst, outLen)
    }

    private fun writeUtf8(cp: Int, dst: ByteArray, offset: Int): Int {
        var i = offset
        when {
            cp <= 0x7F -> {
                dst[i++] = cp.toByte()
            }
            cp <= 0x7FF -> {
                dst[i++] = (0xC0 or (cp ushr 6)).toByte()
                dst[i++] = (0x80 or (cp and 0x3F)).toByte()
            }
            cp <= 0xFFFF -> {
                dst[i++] = (0xE0 or (cp ushr 12)).toByte()
                dst[i++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                dst[i++] = (0x80 or (cp and 0x3F)).toByte()
            }
            else -> {
                dst[i++] = (0xF0 or (cp ushr 18)).toByte()
                dst[i++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                dst[i++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                dst[i++] = (0x80 or (cp and 0x3F)).toByte()
            }
        }
        return i
    }

    private companion object {
        const val MODE_PROBING = 0
        const val MODE_PASSTHROUGH = 1
        const val MODE_UTF16_LE = 2
        const val MODE_UTF16_BE = 3
    }
}

private class FallbackTempSpillReservation(
    override val file: File,
) : AssSidecarDiskCache.SpillReservation {
    override fun reserveBytes(additionalBytes: Long) = Unit

    override fun release() {
        try {
            file.delete()
        } catch (_: Throwable) {
        }
    }
}

/**
 * Keeps small stripped ASS scripts in memory (`<= thresholdBytes`) to avoid
 * disk I/O for ordinary subtitles, and transparently spills to a temporary file
 * on disk the moment a large script crosses the threshold while reserving bytes
 * live against [AssSidecarDiskCache.SpillReservation].
 */
private class SpillingScriptOutputStream(
    private val thresholdBytes: Long,
    private val createSpillReservation: (Long) -> AssSidecarDiskCache.SpillReservation,
) : OutputStream() {
    private var memory: ByteArrayOutputStream? = ByteArrayOutputStream(32 * 1024)
    private var spillReservation: AssSidecarDiskCache.SpillReservation? = null
    private var fileOut: OutputStream? = null
    private var totalWritten = 0L

    override fun write(b: Int) {
        ensureCapacity(1)
        val out = fileOut
        if (out != null) {
            out.write(b)
        } else {
            memory!!.write(b)
        }
        totalWritten++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        ensureCapacity(len)
        val out = fileOut
        if (out != null) {
            out.write(b, off, len)
        } else {
            memory!!.write(b, off, len)
        }
        totalWritten += len
    }

    override fun flush() {
        fileOut?.flush()
    }

    override fun close() {
        val out = fileOut ?: return
        fileOut = null
        out.close()
    }

    fun toReplayPayload(): ReplayPayload {
        val reservation = spillReservation
        if (reservation != null) {
            return ReplayPayload.OnDisk(reservation.file, totalWritten) {
                reservation.release()
            }
        }
        val bytes = memory?.toByteArray() ?: ByteArray(0)
        memory = null
        return ReplayPayload.InMemory(bytes)
    }

    fun abort() {
        try {
            close()
        } catch (_: IOException) {
        }
        memory = null
        spillReservation?.release()
        spillReservation = null
    }

    private fun ensureCapacity(additional: Int) {
        val existingReservation = spillReservation
        if (existingReservation != null) {
            existingReservation.reserveBytes(additional.toLong())
            return
        }
        if (totalWritten + additional <= thresholdBytes) return
        val initialBytes = totalWritten + additional.toLong()
        val reservation = createSpillReservation(initialBytes)
        var out: OutputStream? = null
        try {
            out = BufferedOutputStream(FileOutputStream(reservation.file), SPILL_STREAM_BUFFER_BYTES)
            val existing = memory
            if (existing != null && existing.size() > 0) {
                existing.writeTo(out)
            }
            memory = null
            spillReservation = reservation
            fileOut = out
        } catch (error: Throwable) {
            if (out != null) {
                try {
                    out.close()
                } catch (_: IOException) {
                }
            }
            reservation.release()
            throw error
        }
    }
}

private fun formatScriptSize(bytes: Long): String =
    if (bytes >= 1024L * 1024L) {
        "${bytes / (1024L * 1024L)} MiB"
    } else {
        "${bytes / 1024L} KiB"
    }

@OptIn(UnstableApi::class)
private fun DataSpec.isWholeResourceFromStart(): Boolean =
    position == 0L && length == C.LENGTH_UNSET.toLong()

private const val SUBTITLE_LOAD_TAG = "SiloAssSidecar"
private const val DEFAULT_SUBTITLE_READ_BUFFER_SIZE = 16 * 1024
private const val ASS_SUBTITLE_READ_BUFFER_SIZE = 128 * 1024
private const val SPILL_STREAM_BUFFER_BYTES = 64 * 1024
private const val SPILL_TO_DISK_THRESHOLD_BYTES = 1024L * 1024L // 1 MiB
private const val LOG_ASS_WIRE_THRESHOLD_BYTES = 4L * 1024L * 1024L // 4 MiB

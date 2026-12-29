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
 * multi-megabyte contiguous arrays on the Java ART heap.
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
    private val inlineFontStripperFactory: ((OutputStream, LibassBridge.FontReceiver?) -> LibassBridge.InlineFontStreamStripper?)? = null,
    private val diskCache: AssSidecarDiskCache? = null,
    private val cachedFontReceiverFactory: (() -> LibassBridge.FontReceiver)? = null,
    private val stableCacheIdentity: String? = null,
    private val onLoadingChanged: ((Boolean) -> Unit)? = null,
) : DataSource.Factory {
    private val cacheLock = Any()
    private var activeCache = ReplayableSubtitleCache()

    override fun createDataSource(): DataSource {
        val boundCache = synchronized(cacheLock) { activeCache }
        return ReplayableSubtitleDataSource(
            upstream = upstreamFactory.createDataSource(),
            cache = boundCache,
            maxBytes = maxBytes,
            unstrippedFallbackMaxBytes = unstrippedFallbackMaxBytes,
            inlineFontStripperFactory = inlineFontStripperFactory,
            diskCache = diskCache,
            cachedFontReceiverFactory = cachedFontReceiverFactory,
            stableCacheIdentity = stableCacheIdentity,
            onLoadingChanged = onLoadingChanged,
        )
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
    private val inlineFontStripperFactory: ((OutputStream, LibassBridge.FontReceiver?) -> LibassBridge.InlineFontStreamStripper?)?,
    private val diskCache: AssSidecarDiskCache?,
    private val cachedFontReceiverFactory: (() -> LibassBridge.FontReceiver)?,
    private val stableCacheIdentity: String?,
    private val onLoadingChanged: ((Boolean) -> Unit)?,
) : DataSource {
    private var replay: ReplayableSubtitleEntry? = null
    private var replayDiskFile: RandomAccessFile? = null
    private var replayPosition = 0L
    private var replayLimit = 0L
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        close()

        if (cache.isReleased()) {
            throw IOException("Subtitle data source factory was released")
        }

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
            if (inlineFontStripperFactory == null) {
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
    }

    private fun fetchAndPublish(
        originalSpec: DataSpec,
        fetchSpec: DataSpec,
    ): ReplayableSubtitleEntry {
        if (cache.isReleased()) {
            throw IOException("Subtitle data source factory was released")
        }
        val notifyLoading = onLoadingChanged != null && inlineFontStripperFactory != null
        if (notifyLoading) onLoadingChanged?.invoke(true)
        var ownedPayload: ReplayPayload? = null
        try {
            val startNs = System.nanoTime()
            val declaredLength = upstream.open(fetchSpec)
            upstreamOpen = true
            val resolvedUri = upstream.uri ?: fetchSpec.uri
            val responseHeaders = upstream.responseHeaders
            try {
                if (declaredLength >= 0L) {
                    checkedLimitedByteCount(
                        currentBytes = 0L,
                        additionalBytes = declaredLength,
                        maxBytes = maxBytes,
                        limitName = "subtitle",
                    )
                }
                val cacheResult = if (diskCache != null && cachedFontReceiverFactory != null) {
                    diskCache.tryLoad(
                        uri = resolvedUri,
                        responseHeaders = responseHeaders,
                        declaredLength = declaredLength,
                        stableIdentity = stableCacheIdentity,
                        fontReceiver = cachedFontReceiverFactory.invoke(),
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
                        loadFromUpstream(resolvedUri, responseHeaders, declaredLength, startNs)
                    }
                }
            } finally {
                upstreamOpen = false
                upstream.close()
            }
            val payload = ownedPayload!!
            val entry = ReplayableSubtitleEntry(
                requestedUri = originalSpec.uri,
                resolvedUri = resolvedUri,
                responseHeaders = responseHeaders,
                payload = payload,
            )
            var discardedPayload: ReplayPayload? = null
            var sourceAlreadyReleased = false
            val published = synchronized(cache) {
                if (cache.released) {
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
        } finally {
            if (notifyLoading) onLoadingChanged?.invoke(false)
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
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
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
    ): ReplayPayload {
        if (inlineFontStripperFactory == null) {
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

            val stripper = inlineFontStripperFactory.invoke(scriptOut, observer)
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
            while (true) {
                val read = upstream.read(buffer, 0, buffer.size)
                if (read == C.RESULT_END_OF_INPUT) break
                if (read > 0) {
                    totalWire = checkedLimitedByteCount(
                        currentBytes = totalWire,
                        additionalBytes = read.toLong(),
                        maxBytes = effectiveMaxBytes,
                        limitName = "subtitle",
                    )
                    if (stripper != null) {
                        stripper.feed(buffer, 0, read)
                    } else {
                        activeOut.write(buffer, 0, read)
                    }
                }
            }

            val stripResult = if (stripper != null) {
                stripper.finishToSink()
            } else {
                activeOut.flush()
                null
            }
            val strippedBytes = stripResult?.strippedBytes ?: totalWire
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

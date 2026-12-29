package org.siloserver.silo.common.player.subtitle

import android.net.Uri
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import org.siloserver.silo.libass.LibassBridge

/**
 * Storage-aware, bounded LRU + TTL local disk cache exclusively for heavy
 * external ASS/SSA sidecar subtitles.
 *
 * External ASS files with embedded `[Fonts]` or dense vector typesetting
 * routinely reach 60–200 MiB on the wire. Caching the decoded binary font
 * payloads and stripped script locally (keyed by URI identity plus HTTP
 * `ETag` / `Last-Modified` / `Content-Length`) lets subsequent opens, resumes,
 * and seeks load in ~100–300 ms from flash storage without re-downloading the
 * body or re-UUdecoding hundreds of megabytes, while keeping the stripped
 * script on disk so it never occupies ART heap.
 *
 * Storage safety on low-capacity devices (e.g. 8 GiB TV sticks):
 * - Only caches heavy ASS files (`>= 4 MiB` on the wire) — never `.srt`, `.vtt`,
 *   `.ttml`, or small `.ass` scripts.
 * - Effective cap is `min(maxCacheBytes, usableSpace / 10)` and drops to `0`
 *   when free storage falls below [MIN_FREE_STORAGE_BYTES] (512 MiB) or cannot
 *   be queried.
 * - Staging writes and temporary spill files reserve bytes atomically against
 *   both [maxTotalSpillBytes] and the free-space floor so concurrent writers
 *   cannot exhaust flash storage.
 * - Active cache readers pin their entry directory until closed so concurrent
 *   eviction or replacement cannot unlink files mid-read.
 * - Entries unused for [maxEntryAgeMs] (7 days) and orphaned `*.tmp-*` / spill
 *   files are purged automatically; active spill files are tracked process-wide
 *   so sweeps never delete a file in use.
 */
internal class AssSidecarDiskCache(
    private val cacheRoot: File,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    private val minCacheableWireBytes: Long = DEFAULT_MIN_CACHEABLE_WIRE_BYTES,
    private val maxEntryAgeMs: Long = DEFAULT_MAX_ENTRY_AGE_MS,
    private val minFreeStorageBytes: Long = DEFAULT_MIN_FREE_STORAGE_BYTES,
    private val maxTotalSpillBytes: Long = DEFAULT_MAX_TOTAL_SPILL_BYTES,
    private val minSpillFreeStorageBytes: Long = minOf(minFreeStorageBytes, DEFAULT_MIN_SPILL_FREE_STORAGE_BYTES),
    private val maxSingleFontBytes: Long = DEFAULT_MAX_CACHED_FONT_BYTES,
    private val usableSpaceProvider: (File) -> Long? = { dir ->
        val probe = generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() }
        probe?.usableSpace
    },
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    sealed interface CommitResult {
        data class CachedOnDisk(
            val file: File,
            val length: Long,
            val onReleaseReader: () -> Unit = {},
        ) : CommitResult
        data class TempOnDisk(val reservation: SpillReservation, val length: Long) : CommitResult
        data class SmallInMemory(val bytes: ByteArray) : CommitResult
    }

    sealed interface LoadResult {
        data class Hit(
            val scriptFile: File,
            val scriptBytes: Long,
            val fontCount: Int,
            val fontBytes: Long,
            val onReleaseReader: () -> Unit = {},
        ) : LoadResult
        data object Miss : LoadResult
        data object Aborted : LoadResult
    }

    interface SpillReservation {
        val file: File
        @Throws(IOException::class)
        fun reserveBytes(additionalBytes: Long)
        fun release()
    }

    interface Writer {
        fun openScriptOutputStream(): OutputStream
        fun onFontDecoded(name: String, data: ByteArray): Boolean
        fun finish(
            strippedScriptBytes: Long,
            totalWireBytes: Long,
            smallInMemoryMaxBytes: Long,
            allFontsComplete: Boolean = true,
        ): CommitResult
        fun abort()
    }

    private var maintenanceRan = false

    /**
     * Looks up a cached entry matching [uri] and HTTP [responseHeaders].
     * Pins the entry directory and validates the manifest and every referenced
     * file under [CACHE_LOCK] before mutating [fontReceiver], then streams each
     * cached binary font into [fontReceiver] one at a time and returns a
     * pinned [LoadResult.Hit] (never loading the script into JVM heap).
     */
    fun tryLoad(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
        declaredLength: Long,
        stableIdentity: String? = null,
        fontReceiver: LibassBridge.FontReceiver,
    ): LoadResult {
        runStartupMaintenanceIfNeeded()
        val key = cacheKey(uri, responseHeaders, declaredLength, stableIdentity) ?: return LoadResult.Miss
        val entryDir = File(cacheRoot, key)
        val canonicalDir = canonicalOrSelf(entryDir)
        val manifest = File(entryDir, MANIFEST_FILE)
        val scriptFile = File(entryDir, SCRIPT_FILE)

        val validated: Pair<List<Triple<File, Long, String>>, Long>
        synchronized(CACHE_LOCK) {
            if (!manifest.isFile || !scriptFile.isFile) return LoadResult.Miss
            val existingMtime = entryDir.lastModified()
            val now = clockMs()
            if (maxEntryAgeMs > 0L && now - existingMtime > maxEntryAgeMs) {
                deleteEntryIfUnpinnedLocked(entryDir, canonicalDir)
                return LoadResult.Miss
            }
            if (manifest.length() > MAX_MANIFEST_BYTES) {
                deleteEntryIfUnpinnedLocked(entryDir, canonicalDir)
                return LoadResult.Miss
            }
            val lines = try {
                manifest.readLines(Charsets.UTF_8)
            } catch (error: IOException) {
                Log.w(TAG, "Failed reading ASS cache manifest $key", error)
                deleteEntryIfUnpinnedLocked(entryDir, canonicalDir)
                return LoadResult.Miss
            }
            val parsed = parseAndValidateManifestLocked(entryDir, scriptFile, lines)
            if (parsed == null) {
                deleteEntryIfUnpinnedLocked(entryDir, canonicalDir)
                return LoadResult.Miss
            }
            entryDir.setLastModified(now)
            pinEntryLocked(canonicalDir)
            validated = parsed
        }

        val (fontEntries, scriptLength) = validated
        val pinReleased = AtomicBoolean(false)
        val releasePin: () -> Unit = {
            if (pinReleased.compareAndSet(false, true)) {
                unpinEntry(entryDir, canonicalDir)
            }
        }
        return try {
            var fontCount = 0
            var fontBytes = 0L
            for ((fontFile, expectedFontBytes, fontName) in fontEntries) {
                val bytes = readExactBytes(fontFile, expectedFontBytes)
                if (!fontReceiver.addFont(fontName, bytes)) {
                    // Caller media generation moved on; abort immediately so the
                    // caller does not fall through to a redundant upstream download.
                    releasePin()
                    return LoadResult.Aborted
                }
                fontCount++
                fontBytes += bytes.size.toLong()
            }
            if (!scriptFile.isFile || scriptFile.length() != scriptLength) {
                throw IOException("Cached ASS script size mismatch for $key")
            }
            LoadResult.Hit(
                scriptFile = scriptFile,
                scriptBytes = scriptLength,
                fontCount = fontCount,
                fontBytes = fontBytes,
                onReleaseReader = releasePin,
            )
        } catch (error: IOException) {
            Log.w(TAG, "Failed reading cached ASS sidecar $key", error)
            synchronized(CACHE_LOCK) {
                markEntryForDeletionLocked(canonicalDir)
            }
            releasePin()
            LoadResult.Miss
        } catch (error: Throwable) {
            releasePin()
            throw error
        }
    }

    private fun parseAndValidateManifestLocked(
        entryDir: File,
        scriptFile: File,
        rawLines: List<String>,
    ): Pair<List<Triple<File, Long, String>>, Long>? {
        val lines = rawLines.dropLastWhile { it.isEmpty() }
        if (lines.size < 4 || lines[0] != MANIFEST_VERSION || lines.last() != MANIFEST_END_MARKER) {
            return null
        }
        val scriptParts = lines[1].split('\t')
        val expectedScriptBytes = if (scriptParts.size == 2 && scriptParts[0] == SCRIPT_MANIFEST_KEY) {
            scriptParts[1].toLongOrNull()
        } else {
            null
        }
        if (expectedScriptBytes == null || expectedScriptBytes < 0L || scriptFile.length() != expectedScriptBytes) {
            return null
        }
        val fontCountParts = lines[2].split('\t')
        val expectedFontCount = if (fontCountParts.size == 2 && fontCountParts[0] == FONTS_MANIFEST_KEY) {
            fontCountParts[1].toIntOrNull()
        } else {
            null
        }
        val fontLineCount = lines.size - 4
        if (expectedFontCount == null ||
            expectedFontCount < 0 ||
            expectedFontCount > MAX_CACHED_FONT_COUNT ||
            expectedFontCount != fontLineCount
        ) {
            return null
        }
        val fontEntries = ArrayList<Triple<File, Long, String>>(expectedFontCount)
        for (i in 3 until lines.size - 1) {
            val line = lines[i]
            val firstTab = line.indexOf('\t')
            val secondTab = if (firstTab > 0) line.indexOf('\t', firstTab + 1) else -1
            if (firstTab <= 0 || secondTab <= firstTab + 1 || secondTab + 1 >= line.length) {
                return null
            }
            val fileName = line.substring(0, firstTab)
            if (!FONT_FILE_NAME_REGEX.matches(fileName)) {
                return null
            }
            val expectedFontBytes = line.substring(firstTab + 1, secondTab).toLongOrNull()
            val fontName = line.substring(secondTab + 1)
            if (fontName.length > MAX_CACHED_FONT_NAME_LENGTH) {
                return null
            }
            val fontFile = File(entryDir, fileName)
            if (expectedFontBytes == null ||
                expectedFontBytes <= 0L ||
                expectedFontBytes > maxSingleFontBytes ||
                expectedFontBytes > Int.MAX_VALUE.toLong() ||
                !fontFile.isFile ||
                fontFile.length() != expectedFontBytes
            ) {
                return null
            }
            fontEntries.add(Triple(fontFile, expectedFontBytes, fontName))
        }
        return fontEntries to expectedScriptBytes
    }

    @Throws(IOException::class)
    private fun readExactBytes(file: File, expectedLength: Long): ByteArray {
        val size = expectedLength.toInt()
        val bytes = ByteArray(size)
        DataInputStream(BufferedInputStream(FileInputStream(file), SCRIPT_STREAM_BUFFER_BYTES)).use { input ->
            try {
                input.readFully(bytes)
            } catch (eof: EOFException) {
                throw IOException("Cached ASS font ${file.name} was truncated before $expectedLength bytes", eof)
            }
            if (input.read() != -1) {
                throw IOException("Cached ASS font ${file.name} grew past $expectedLength bytes")
            }
        }
        return bytes
    }

    /**
     * Begins staging a new cache entry if [responseHeaders] carry a validator
     * (`ETag` or `Last-Modified`) and the device has storage headroom. Returns
     * null when persistent caching is not applicable.
     */
    fun beginWrite(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
        declaredLength: Long,
        stableIdentity: String? = null,
    ): Writer? {
        runStartupMaintenanceIfNeeded()
        if (declaredLength in 0L until minCacheableWireBytes) return null
        val initialCap = effectiveMaxCacheBytes()
        if (initialCap <= 0L) return null
        val key = cacheKey(uri, responseHeaders, declaredLength, stableIdentity) ?: return null
        if (!cacheRoot.exists() && !cacheRoot.mkdirs()) return null
        val stagingDir = File(cacheRoot, "$key.tmp-${System.nanoTime()}")
        if (!stagingDir.mkdirs()) return null
        val stagedScriptFile = File(stagingDir, SCRIPT_FILE)
        val stagingSpillKey = canonicalOrSelf(stagedScriptFile)

        return object : Writer {
            private val manifestEntries = mutableListOf<String>()
            private val stagedFontFiles = mutableListOf<File>()
            private var stagedFontBytes = 0L
            private var stagedScriptBytes = 0L
            private var stagedManifestBytes = 64L
            private var spillReservedBytes = 0L
            private var lastFreeSpaceCheckBytes = 0L
            private var scriptStream: OutputStream? = null
            private var failed = false

            override fun openScriptOutputStream(): OutputStream {
                val buffered = BufferedOutputStream(FileOutputStream(stagedScriptFile), SCRIPT_STREAM_BUFFER_BYTES)
                val tracked = object : OutputStream() {
                    override fun write(b: Int) {
                        onBeforeScriptBytesStaged(1L)
                        buffered.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (len <= 0) return
                        onBeforeScriptBytesStaged(len.toLong())
                        buffered.write(b, off, len)
                    }

                    override fun flush() = buffered.flush()

                    override fun close() = buffered.close()
                }
                scriptStream = tracked
                return tracked
            }

            @Throws(IOException::class)
            private fun onBeforeScriptBytesStaged(added: Long) {
                val nextScriptBytes = stagedScriptBytes + added
                if (!failed && stagedFontBytes + nextScriptBytes > initialCap) {
                    // Entry will not fit the persistent cache cap; drop staged font
                    // files immediately so this staged script acts purely as a
                    // bounded spill file for the current playback.
                    failed = true
                    deleteStagedFontsQuietly()
                }
                if (failed) {
                    val deltaToReserve = nextScriptBytes - spillReservedBytes
                    if (deltaToReserve > 0L) {
                        reserveSpillBytesInternal(
                            key = stagingSpillKey,
                            additionalBytes = deltaToReserve,
                            currentReserved = spillReservedBytes,
                            lastCheckedAt = lastFreeSpaceCheckBytes,
                        ).also { checkedAt ->
                            spillReservedBytes += deltaToReserve
                            lastFreeSpaceCheckBytes = checkedAt
                        }
                    }
                }
                stagedScriptBytes = nextScriptBytes
            }

            override fun onFontDecoded(name: String, data: ByteArray): Boolean {
                if (failed) return false
                if (manifestEntries.size >= MAX_CACHED_FONT_COUNT ||
                    name.length > MAX_CACHED_FONT_NAME_LENGTH
                ) {
                    failed = true
                    deleteStagedFontsQuietly()
                    return false
                }
                // Bound staged font + script bytes live against the pre-staging cap so an
                // oversized ASS never fills low-storage flash before finish().
                if (stagedFontBytes + stagedScriptBytes + data.size.toLong() > initialCap) {
                    failed = true
                    deleteStagedFontsQuietly()
                    return false
                }
                val safeName = name.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
                val index = manifestEntries.size
                val fileName = "font_$index.bin"
                val entryLine = "$fileName\t${data.size}\t$safeName"
                val entryLineBytes = entryLine.toByteArray(Charsets.UTF_8).size.toLong() + 1L
                if (stagedManifestBytes + entryLineBytes > MAX_MANIFEST_BYTES) {
                    failed = true
                    deleteStagedFontsQuietly()
                    return false
                }
                val fontFile = File(stagingDir, fileName)
                return try {
                    fontFile.writeBytes(data)
                    manifestEntries.add(entryLine)
                    stagedManifestBytes += entryLineBytes
                    stagedFontFiles.add(fontFile)
                    stagedFontBytes += data.size.toLong()
                    true
                } catch (error: IOException) {
                    failed = true
                    deleteStagedFontsQuietly()
                    Log.w(TAG, "Failed staging ASS font $name", error)
                    false
                }
            }

            override fun finish(
                strippedScriptBytes: Long,
                totalWireBytes: Long,
                smallInMemoryMaxBytes: Long,
                allFontsComplete: Boolean,
            ): CommitResult {
                closeScriptStream()
                val totalEntryBytes = stagedFontBytes + strippedScriptBytes
                val shouldPersist = !failed &&
                    allFontsComplete &&
                    totalWireBytes >= minCacheableWireBytes &&
                    (manifestEntries.isNotEmpty() || strippedScriptBytes >= minCacheableWireBytes) &&
                    totalEntryBytes <= initialCap &&
                    stagedScriptFile.isFile &&
                    stagedScriptFile.length() == strippedScriptBytes
                if (shouldPersist) {
                    try {
                        val manifestText = buildString {
                            append(MANIFEST_VERSION).append('\n')
                            append(SCRIPT_MANIFEST_KEY).append('\t').append(strippedScriptBytes).append('\n')
                            append(FONTS_MANIFEST_KEY).append('\t').append(manifestEntries.size).append('\n')
                            for (entry in manifestEntries) {
                                append(entry).append('\n')
                            }
                            append(MANIFEST_END_MARKER).append('\n')
                        }
                        File(stagingDir, MANIFEST_FILE).writeText(manifestText, Charsets.UTF_8)
                        val targetDir = File(cacheRoot, key)
                        val canonicalTarget = canonicalOrSelf(targetDir)
                        synchronized(CACHE_LOCK) {
                            if (!isPinnedLocked(canonicalTarget)) {
                                if (targetDir.exists()) {
                                    deleteRecursivelyQuietly(targetDir)
                                }
                                if (stagingDir.renameTo(targetDir)) {
                                    releaseStagingReservationLocked()
                                    val committedScript = File(targetDir, SCRIPT_FILE)
                                    targetDir.setLastModified(clockMs())
                                    pinEntryLocked(canonicalTarget)
                                    evictIfNeededLocked(protectedDir = targetDir, capOverride = initialCap)
                                    val pinReleased = AtomicBoolean(false)
                                    return CommitResult.CachedOnDisk(
                                        file = committedScript,
                                        length = committedScript.length(),
                                        onReleaseReader = {
                                            if (pinReleased.compareAndSet(false, true)) {
                                                unpinEntry(targetDir, canonicalTarget)
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    } catch (error: IOException) {
                        Log.w(TAG, "Failed committing ASS cache entry $key", error)
                    }
                }
                return fallbackFromStaging(
                    stagedScriptFile = stagedScriptFile,
                    stagingDir = stagingDir,
                    strippedScriptBytes = strippedScriptBytes,
                    smallInMemoryMaxBytes = smallInMemoryMaxBytes,
                    releaseStagingReservation = ::releaseStagingReservation,
                )
            }

            override fun abort() {
                failed = true
                closeScriptStream()
                releaseStagingReservation()
                deleteRecursivelyQuietly(stagingDir)
            }

            private fun releaseStagingReservation() {
                synchronized(CACHE_LOCK) {
                    releaseStagingReservationLocked()
                }
            }

            private fun releaseStagingReservationLocked() {
                if (spillReservedBytes > 0L) {
                    releaseReservedSpillKeyLocked(stagingSpillKey)
                    spillReservedBytes = 0L
                }
            }

            private fun closeScriptStream() {
                val out = scriptStream ?: return
                scriptStream = null
                try {
                    out.close()
                } catch (error: IOException) {
                    failed = true
                    Log.w(TAG, "Failed closing staged ASS script stream", error)
                }
            }

            private fun deleteStagedFontsQuietly() {
                for (file in stagedFontFiles) {
                    deleteQuietly(file)
                }
                stagedFontFiles.clear()
                manifestEntries.clear()
                stagedFontBytes = 0L
            }
        }
    }

    /**
     * Creates a temporary spill file for a large (> 1 MiB) non-cacheable ASS
     * script so it never resides in the Java ART heap. Returns a
     * [SpillReservation] that tracks live byte reservations atomically across
     * concurrent writers and deletes the file when [SpillReservation.release]
     * runs.
     */
    @Throws(IOException::class)
    fun createSpillFile(
        initialReservedBytes: Long = 0L,
        alreadyAllocatedOnDisk: Boolean = false,
    ): SpillReservation {
        runStartupMaintenanceIfNeeded()
        val spillDir = File(cacheRoot, SPILL_DIR_NAME)
        if (!spillDir.exists() && !spillDir.mkdirs()) {
            throw IOException("Unable to create ASS spill directory ${spillDir.path}")
        }
        val created: File
        val canonical: File
        val initialCheckAt: Long
        synchronized(CACHE_LOCK) {
            pruneInactiveSpillFilesLocked(spillDir)
            val inactiveSpillBytes = inactiveSpillBytesLocked(spillDir)
            val needed = initialReservedBytes.coerceAtLeast(0L)
            checkSpillBudgetLocked(
                inactiveSpillBytes = inactiveSpillBytes,
                additionalBytes = needed,
                checkFreeSpace = !alreadyAllocatedOnDisk,
            )
            created = File.createTempFile("spill-", ".ass", spillDir)
            canonical = canonicalOrSelf(created)
            activeSpillReservedBytes[canonical] = needed
            totalActiveSpillBytes += needed
            initialCheckAt = needed
        }
        return object : SpillReservation {
            override val file: File = created
            private var reservedBytes = initialReservedBytes.coerceAtLeast(0L)
            private var lastFreeSpaceCheckBytes = initialCheckAt
            private var released = false

            @Throws(IOException::class)
            override fun reserveBytes(additionalBytes: Long) {
                if (additionalBytes <= 0L) return
                if (released) {
                    throw IOException("ASS spill reservation was already released")
                }
                val checkedAt = reserveSpillBytesInternal(
                    key = canonical,
                    additionalBytes = additionalBytes,
                    currentReserved = reservedBytes,
                    lastCheckedAt = lastFreeSpaceCheckBytes,
                )
                reservedBytes += additionalBytes
                lastFreeSpaceCheckBytes = checkedAt
            }

            override fun release() {
                if (released) return
                released = true
                releaseSpillFile(created)
            }
        }
    }

    /** Unregisters and deletes an owned spill file once its replay entry is gone. */
    fun releaseSpillFile(file: File) {
        synchronized(CACHE_LOCK) {
            releaseReservedSpillKeyLocked(canonicalOrSelf(file))
            deleteQuietly(file)
        }
    }

    internal fun activeSpillCount(): Int = synchronized(CACHE_LOCK) { activeSpillReservedBytes.size }

    internal fun activeSpillReservedBytes(): Long = synchronized(CACHE_LOCK) { totalActiveSpillBytes }

    internal fun pinnedEntryCount(): Int = synchronized(CACHE_LOCK) { pinnedEntryDirs.values.sum() }

    @Throws(IOException::class)
    private fun reserveSpillBytesInternal(
        key: File,
        additionalBytes: Long,
        currentReserved: Long,
        lastCheckedAt: Long,
    ): Long {
        val nextReserved = currentReserved + additionalBytes
        val checkFreeSpace = currentReserved == 0L || nextReserved - lastCheckedAt >= SPILL_FREE_SPACE_CHECK_INTERVAL_BYTES
        synchronized(CACHE_LOCK) {
            val spillDir = File(cacheRoot, SPILL_DIR_NAME)
            val inactiveSpillBytes = if (spillDir.isDirectory) inactiveSpillBytesLocked(spillDir) else 0L
            checkSpillBudgetLocked(
                inactiveSpillBytes = inactiveSpillBytes,
                additionalBytes = additionalBytes,
                checkFreeSpace = checkFreeSpace,
            )
            val previous = activeSpillReservedBytes[key] ?: 0L
            activeSpillReservedBytes[key] = previous + additionalBytes
            totalActiveSpillBytes += additionalBytes
        }
        return if (checkFreeSpace) nextReserved else lastCheckedAt
    }

    @Throws(IOException::class)
    private fun checkSpillBudgetLocked(
        inactiveSpillBytes: Long,
        additionalBytes: Long,
        checkFreeSpace: Boolean,
    ) {
        val projected = totalActiveSpillBytes + inactiveSpillBytes + additionalBytes
        if (projected > maxTotalSpillBytes) {
            throw IOException(
                "ASS spill storage cap reached ($projected / $maxTotalSpillBytes bytes)",
            )
        }
        if (checkFreeSpace) {
            val usable = try {
                usableSpaceProvider(cacheRoot)
            } catch (_: Throwable) {
                null
            }
            if (usable == null || usable - additionalBytes < minSpillFreeStorageBytes) {
                throw IOException(
                    "Insufficient free storage for ASS spill (usable=$usable, floor=$minSpillFreeStorageBytes)",
                )
            }
        }
    }

    private fun releaseReservedSpillKeyLocked(key: File) {
        val previous = activeSpillReservedBytes.remove(key) ?: return
        totalActiveSpillBytes = (totalActiveSpillBytes - previous).coerceAtLeast(0L)
    }

    private fun inactiveSpillBytesLocked(spillDir: File): Long =
        spillDir.listFiles()?.sumOf { file ->
            if (file.isFile && !activeSpillReservedBytes.containsKey(canonicalOrSelf(file))) {
                file.length()
            } else {
                0L
            }
        } ?: 0L

    private fun pinEntryLocked(canonicalDir: File) {
        pinnedEntryDirs[canonicalDir] = (pinnedEntryDirs[canonicalDir] ?: 0) + 1
    }

    private fun isPinnedLocked(canonicalDir: File): Boolean =
        (pinnedEntryDirs[canonicalDir] ?: 0) > 0

    private fun markEntryForDeletionLocked(canonicalDir: File) {
        pendingDeleteDirs.add(canonicalDir)
    }

    private fun deleteEntryIfUnpinnedLocked(entryDir: File, canonicalDir: File) {
        if (isPinnedLocked(canonicalDir)) {
            pendingDeleteDirs.add(canonicalDir)
        } else {
            pendingDeleteDirs.remove(canonicalDir)
            deleteRecursivelyQuietly(entryDir)
        }
    }

    private fun unpinEntry(entryDir: File, canonicalDir: File) {
        synchronized(CACHE_LOCK) {
            val remaining = (pinnedEntryDirs[canonicalDir] ?: 0) - 1
            if (remaining <= 0) {
                pinnedEntryDirs.remove(canonicalDir)
                if (pendingDeleteDirs.remove(canonicalDir)) {
                    deleteRecursivelyQuietly(entryDir)
                }
            } else {
                pinnedEntryDirs[canonicalDir] = remaining
            }
        }
    }

    private fun fallbackFromStaging(
        stagedScriptFile: File,
        stagingDir: File,
        strippedScriptBytes: Long,
        smallInMemoryMaxBytes: Long,
        releaseStagingReservation: () -> Unit,
    ): CommitResult {
        return try {
            if (strippedScriptBytes <= smallInMemoryMaxBytes) {
                val bytes = if (stagedScriptFile.isFile) stagedScriptFile.readBytes() else ByteArray(0)
                releaseStagingReservation()
                CommitResult.SmallInMemory(bytes)
            } else {
                // Release staging's spill reservation right before adopting the
                // already-written staged script as a spill file so its bytes are
                // neither double-counted against maxTotalSpillBytes nor subtracted
                // a second time from usableSpace on a same-filesystem rename.
                releaseStagingReservation()
                val reservation = createSpillFile(
                    initialReservedBytes = strippedScriptBytes,
                    alreadyAllocatedOnDisk = true,
                )
                try {
                    if (!stagedScriptFile.renameTo(reservation.file)) {
                        stagedScriptFile.copyTo(reservation.file, overwrite = true)
                    }
                    CommitResult.TempOnDisk(reservation, reservation.file.length())
                } catch (error: Throwable) {
                    reservation.release()
                    throw error
                }
            }
        } finally {
            releaseStagingReservation()
            deleteRecursivelyQuietly(stagingDir)
        }
    }

    private fun runStartupMaintenanceIfNeeded() {
        synchronized(CACHE_LOCK) {
            if (maintenanceRan || !cacheRoot.isDirectory) return
            maintenanceRan = true
            val now = clockMs()
            cacheRoot.listFiles()?.forEach { child ->
                when {
                    child.name.contains(".tmp-") -> {
                        if (now - child.lastModified() >= ORPHAN_TMP_AGE_MS) {
                            deleteRecursivelyQuietly(child)
                        }
                    }
                    child.name == SPILL_DIR_NAME && child.isDirectory -> {
                        pruneInactiveSpillFilesLocked(child)
                    }
                    child.isDirectory && maxEntryAgeMs > 0L && now - child.lastModified() > maxEntryAgeMs -> {
                        deleteEntryIfUnpinnedLocked(child, canonicalOrSelf(child))
                    }
                }
            }
            evictIfNeededLocked(protectedDir = null, capOverride = null)
        }
    }

    private fun pruneInactiveSpillFilesLocked(spillDir: File) {
        val existing = spillDir.listFiles()?.filter { it.isFile }.orEmpty()
        val now = clockMs()
        val inactiveKept = mutableListOf<File>()
        for (file in existing) {
            if (activeSpillReservedBytes.containsKey(canonicalOrSelf(file))) continue
            if (now - file.lastModified() >= ORPHAN_SPILL_AGE_MS) {
                deleteQuietly(file)
            } else {
                inactiveKept.add(file)
            }
        }
        if (inactiveKept.size > MAX_RETAINED_INACTIVE_SPILL_FILES) {
            inactiveKept.sortedBy { it.lastModified() }
                .take(inactiveKept.size - MAX_RETAINED_INACTIVE_SPILL_FILES)
                .forEach(::deleteQuietly)
        }
    }

    internal fun effectiveMaxCacheBytes(): Long {
        if (maxCacheBytes <= 0L) return 0L
        val usable = try {
            usableSpaceProvider(cacheRoot)
        } catch (_: Throwable) {
            null
        }
        // Fail closed when free space cannot be queried or is below the safety floor.
        if (usable == null || usable < minFreeStorageBytes) {
            return 0L
        }
        val headroomCap = minOf(
            usable / USABLE_SPACE_FRACTION_DIVISOR,
            usable - minFreeStorageBytes,
        )
        return minOf(maxCacheBytes, headroomCap).coerceAtLeast(0L)
    }

    private fun evictIfNeededLocked(protectedDir: File?, capOverride: Long?) {
        val entries = cacheRoot.listFiles()
            ?.filter { it.isDirectory && !it.name.contains(".tmp-") && it.name != SPILL_DIR_NAME }
            ?: return
        val now = clockMs()
        val live = mutableListOf<Pair<File, Long>>()
        var total = 0L
        for (dir in entries) {
            val canonicalDir = canonicalOrSelf(dir)
            if (dir != protectedDir &&
                !isPinnedLocked(canonicalDir) &&
                maxEntryAgeMs > 0L &&
                now - dir.lastModified() > maxEntryAgeMs
            ) {
                deleteRecursivelyQuietly(dir)
                continue
            }
            val size = directorySize(dir)
            total += size
            live.add(dir to size)
        }
        val cap = capOverride ?: effectiveMaxCacheBytes()
        if (total <= cap) return
        for ((dir, size) in live.sortedBy { it.first.lastModified() }) {
            if (total <= cap) break
            if (dir == protectedDir) continue
            if (isPinnedLocked(canonicalOrSelf(dir))) continue
            deleteRecursivelyQuietly(dir)
            total -= size
        }
    }

    private fun directorySize(dir: File): Long =
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    private fun deleteRecursivelyQuietly(file: File) {
        try {
            file.deleteRecursively()
        } catch (_: Throwable) {
        }
    }

    private fun deleteQuietly(file: File) {
        try {
            file.delete()
        } catch (_: Throwable) {
        }
    }

    private fun canonicalOrSelf(file: File): File =
        try {
            file.canonicalFile
        } catch (_: IOException) {
            file
        }

    internal fun diagnoseSkipReason(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
        declaredLength: Long,
        stableIdentity: String? = null,
    ): String {
        if (declaredLength in 0L until minCacheableWireBytes) return "below_min_wire"
        val cap = effectiveMaxCacheBytes()
        if (cap <= 0L) return "low_storage"
        if (cacheKey(uri, responseHeaders, declaredLength, stableIdentity) == null) return "no_validator"
        return "writer_unavailable"
    }

    internal companion object {
        private const val TAG = "SiloAssSidecar"
        private const val MANIFEST_FILE = "manifest.txt"
        private const val SCRIPT_FILE = "script.ass"
        private const val SCRIPT_MANIFEST_KEY = "script"
        private const val FONTS_MANIFEST_KEY = "fonts"
        private const val MANIFEST_END_MARKER = "END"
        private const val SPILL_DIR_NAME = "tmp-spill"
        private const val MANIFEST_VERSION = "v3"
        private const val SCRIPT_STREAM_BUFFER_BYTES = 64 * 1024
        private const val USABLE_SPACE_FRACTION_DIVISOR = 10L // At most 10% of free storage
        private const val ORPHAN_TMP_AGE_MS = 10L * 60L * 1000L // 10 minutes
        private const val ORPHAN_SPILL_AGE_MS = 2L * 60L * 60L * 1000L // 2 hours
        private const val MAX_RETAINED_INACTIVE_SPILL_FILES = 2
        private const val SPILL_FREE_SPACE_CHECK_INTERVAL_BYTES = 1024L * 1024L // Re-check usableSpace every 1 MiB
        internal const val MAX_CACHED_FONT_COUNT = 256
        internal const val MAX_CACHED_FONT_NAME_LENGTH = 512
        internal const val MAX_MANIFEST_BYTES = 256L * 1024L
        internal const val DEFAULT_MAX_CACHED_FONT_BYTES = 64L * 1024L * 1024L
        private val FONT_FILE_NAME_REGEX = Regex("^font_\\d+\\.bin$")

        private val CACHE_LOCK = Any()
        private val activeSpillReservedBytes = HashMap<File, Long>()
        private var totalActiveSpillBytes = 0L
        private val pinnedEntryDirs = HashMap<File, Int>()
        private val pendingDeleteDirs = HashSet<File>()
        private val VOLATILE_QUERY_PARAMS = setOf(
            "st",
            "token",
            "access_token",
            "api_key",
            "apikey",
            "sig",
            "signature",
            "expires",
            "exp",
            "auth",
            "x-silo-token",
        )

        const val DEFAULT_MAX_CACHE_BYTES = 256L * 1024L * 1024L // 256 MiB default LRU cap
        const val LOW_RAM_MAX_CACHE_BYTES = 128L * 1024L * 1024L
        const val MID_RAM_MAX_CACHE_BYTES = 256L * 1024L * 1024L
        const val HIGH_RAM_MAX_CACHE_BYTES = 384L * 1024L * 1024L
        const val DEFAULT_MIN_CACHEABLE_WIRE_BYTES = 4L * 1024L * 1024L // Only disk-cache >= 4 MiB ASS files
        const val DEFAULT_MAX_ENTRY_AGE_MS = 7L * 24L * 60L * 60L * 1000L // 7 days TTL
        const val DEFAULT_MIN_FREE_STORAGE_BYTES = 512L * 1024L * 1024L // Skip caching when < 512 MiB free
        const val DEFAULT_MAX_TOTAL_SPILL_BYTES = 256L * 1024L * 1024L // 256 MiB total active spill ceiling
        const val DEFAULT_MIN_SPILL_FREE_STORAGE_BYTES = 64L * 1024L * 1024L // 64 MiB emergency OS floor

        internal fun cacheKey(
            uri: Uri,
            responseHeaders: Map<String, List<String>>,
            declaredLength: Long,
            stableIdentity: String? = null,
        ): String? {
            if (hasNoStoreCacheControl(responseHeaders) || hasWildcardVary(responseHeaders)) {
                return null
            }
            val etag = firstHeaderIgnoreCase(responseHeaders, "ETag")?.trim().orEmpty()
            val lastModified = firstHeaderIgnoreCase(responseHeaders, "Last-Modified")?.trim().orEmpty()
            if (etag.isEmpty() && lastModified.isEmpty()) {
                return null
            }
            val semanticQuery = normalizedSemanticQuery(uri)
            val identity = stableIdentity?.takeIf(String::isNotBlank)?.let { stable ->
                if (semanticQuery.isNotEmpty()) "$stable?$semanticQuery" else stable
            } ?: normalizedUriIdentity(uri, semanticQuery)
            val rawKey = "$identity|$etag|$lastModified|$declaredLength"
            val digest = MessageDigest.getInstance("SHA-256").digest(rawKey.toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (b in digest) {
                    append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
                }
            }
        }

        private fun hasNoStoreCacheControl(headers: Map<String, List<String>>): Boolean {
            for ((key, values) in headers) {
                if (!key.equals("Cache-Control", ignoreCase = true)) continue
                for (value in values) {
                    val directives = value.split(',')
                    for (directive in directives) {
                        if (directive.trim().equals("no-store", ignoreCase = true)) {
                            return true
                        }
                    }
                }
            }
            return false
        }

        private fun hasWildcardVary(headers: Map<String, List<String>>): Boolean {
            for ((key, values) in headers) {
                if (!key.equals("Vary", ignoreCase = true)) continue
                for (value in values) {
                    for (token in value.split(',')) {
                        if (token.trim() == "*") {
                            return true
                        }
                    }
                }
            }
            return false
        }

        private fun normalizedSemanticQuery(uri: Uri): String =
            try {
                uri.queryParameterNames
                    .filter { it.lowercase(Locale.US) !in VOLATILE_QUERY_PARAMS }
                    .sorted()
                    .flatMap { name ->
                        uri.getQueryParameters(name)
                            .map { value -> "${Uri.encode(name)}=${Uri.encode(value)}" }
                    }
                    .joinToString("&")
            } catch (_: UnsupportedOperationException) {
                uri.encodedQuery.orEmpty()
            }

        private fun normalizedUriIdentity(uri: Uri, semanticQuery: String): String {
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            val authority = uri.encodedAuthority?.lowercase(Locale.US).orEmpty()
            val path = uri.encodedPath.orEmpty()
            return buildString {
                if (scheme.isNotEmpty()) append(scheme).append("://")
                append(authority)
                append(path)
                if (semanticQuery.isNotEmpty()) append('?').append(semanticQuery)
            }
        }

        private fun firstHeaderIgnoreCase(
            headers: Map<String, List<String>>,
            name: String,
        ): String? {
            for ((k, values) in headers) {
                if (k.equals(name, ignoreCase = true)) {
                    return values.firstOrNull()
                }
            }
            return null
        }
    }
}

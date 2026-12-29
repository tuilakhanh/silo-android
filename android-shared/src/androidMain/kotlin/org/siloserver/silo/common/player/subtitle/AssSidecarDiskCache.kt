package org.siloserver.silo.common.player.subtitle

import android.net.Uri
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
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
 * - Staging writes are bounded live against the pre-staging cap so an oversized
 *   entry aborts staging early instead of filling flash storage.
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
    private val usableSpaceProvider: (File) -> Long? = { dir ->
        val probe = generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() }
        probe?.usableSpace
    },
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    sealed interface CommitResult {
        data class CachedOnDisk(val file: File, val length: Long) : CommitResult
        data class TempOnDisk(val file: File, val length: Long) : CommitResult
        data class SmallInMemory(val bytes: ByteArray) : CommitResult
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

    data class Hit(
        val scriptFile: File,
        val scriptBytes: Long,
        val fontCount: Int,
        val fontBytes: Long,
    )

    private var maintenanceRan = false

    /**
     * Looks up a cached entry matching [uri] and HTTP [responseHeaders].
     * Validates the manifest and every referenced file under [CACHE_LOCK]
     * before mutating [fontReceiver], then streams each cached binary font into
     * [fontReceiver] one at a time and returns a [File] handle to the stripped
     * script (never loading the script into JVM heap).
     */
    fun tryLoad(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
        declaredLength: Long,
        stableIdentity: String? = null,
        fontReceiver: LibassBridge.FontReceiver,
    ): Hit? {
        runStartupMaintenanceIfNeeded()
        val key = cacheKey(uri, responseHeaders, declaredLength, stableIdentity) ?: return null
        val entryDir = File(cacheRoot, key)
        val manifest = File(entryDir, MANIFEST_FILE)
        val scriptFile = File(entryDir, SCRIPT_FILE)

        val validated: Pair<List<Triple<File, Long, String>>, Long>?
        val updatedMtime: Long
        synchronized(CACHE_LOCK) {
            if (!manifest.isFile || !scriptFile.isFile) return null
            val existingMtime = entryDir.lastModified()
            val now = clockMs()
            if (maxEntryAgeMs > 0L && now - existingMtime > maxEntryAgeMs) {
                deleteRecursivelyQuietly(entryDir)
                return null
            }
            val lines = try {
                manifest.readLines(Charsets.UTF_8)
            } catch (error: IOException) {
                Log.w(TAG, "Failed reading ASS cache manifest $key", error)
                deleteRecursivelyQuietly(entryDir)
                return null
            }
            if (lines.size < 2 || lines[0] != MANIFEST_VERSION) {
                deleteRecursivelyQuietly(entryDir)
                return null
            }
            val scriptParts = lines[1].split('\t')
            val expectedScriptBytes = if (scriptParts.size == 2 && scriptParts[0] == SCRIPT_MANIFEST_KEY) {
                scriptParts[1].toLongOrNull()
            } else {
                null
            }
            if (expectedScriptBytes == null || expectedScriptBytes < 0L || scriptFile.length() != expectedScriptBytes) {
                deleteRecursivelyQuietly(entryDir)
                return null
            }
            val fontEntries = ArrayList<Triple<File, Long, String>>(lines.size - 2)
            for (i in 2 until lines.size) {
                val line = lines[i]
                if (line.isEmpty()) continue
                val firstTab = line.indexOf('\t')
                val secondTab = if (firstTab > 0) line.indexOf('\t', firstTab + 1) else -1
                if (firstTab <= 0 || secondTab <= firstTab + 1 || secondTab + 1 >= line.length) {
                    deleteRecursivelyQuietly(entryDir)
                    return null
                }
                val fileName = line.substring(0, firstTab)
                val expectedFontBytes = line.substring(firstTab + 1, secondTab).toLongOrNull()
                val fontName = line.substring(secondTab + 1)
                val fontFile = File(entryDir, fileName)
                if (expectedFontBytes == null || expectedFontBytes <= 0L ||
                    !fontFile.isFile || fontFile.length() != expectedFontBytes
                ) {
                    deleteRecursivelyQuietly(entryDir)
                    return null
                }
                fontEntries.add(Triple(fontFile, expectedFontBytes, fontName))
            }
            entryDir.setLastModified(now)
            updatedMtime = entryDir.lastModified()
            validated = fontEntries to expectedScriptBytes
        }

        val (fontEntries, scriptLength) = validated ?: return null
        return try {
            var fontCount = 0
            var fontBytes = 0L
            for ((fontFile, expectedFontBytes, fontName) in fontEntries) {
                val bytes = fontFile.readBytes()
                if (bytes.size.toLong() != expectedFontBytes) {
                    throw IOException("Cached ASS font size mismatch for $fontName")
                }
                if (!fontReceiver.addFont(fontName, bytes)) {
                    // Caller media generation moved on; stop reading fonts immediately.
                    return null
                }
                fontCount++
                fontBytes += bytes.size.toLong()
            }
            if (!scriptFile.isFile || scriptFile.length() != scriptLength) {
                throw IOException("Cached ASS script size mismatch for $key")
            }
            Hit(
                scriptFile = scriptFile,
                scriptBytes = scriptLength,
                fontCount = fontCount,
                fontBytes = fontBytes,
            )
        } catch (error: IOException) {
            Log.w(TAG, "Failed reading cached ASS sidecar $key", error)
            synchronized(CACHE_LOCK) {
                // Only purge if another writer has not already replaced this directory.
                if (entryDir.isDirectory && entryDir.lastModified() == updatedMtime) {
                    deleteRecursivelyQuietly(entryDir)
                }
            }
            null
        }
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

        return object : Writer {
            private val manifestEntries = mutableListOf<String>()
            private val stagedFontFiles = mutableListOf<File>()
            private var stagedFontBytes = 0L
            private var stagedScriptBytes = 0L
            private var scriptStream: OutputStream? = null
            private var failed = false

            override fun openScriptOutputStream(): OutputStream {
                val buffered = BufferedOutputStream(FileOutputStream(stagedScriptFile), SCRIPT_STREAM_BUFFER_BYTES)
                val tracked = object : OutputStream() {
                    override fun write(b: Int) {
                        buffered.write(b)
                        onScriptBytesStaged(1L)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        buffered.write(b, off, len)
                        if (len > 0) onScriptBytesStaged(len.toLong())
                    }

                    override fun flush() = buffered.flush()

                    override fun close() = buffered.close()
                }
                scriptStream = tracked
                return tracked
            }

            private fun onScriptBytesStaged(added: Long) {
                stagedScriptBytes += added
                if (!failed && stagedFontBytes + stagedScriptBytes > initialCap) {
                    // Entry will not fit the persistent cache cap; drop staged font
                    // files immediately to avoid holding extra flash space while
                    // the stripped script finishes spilling for this playback.
                    failed = true
                    deleteStagedFontsQuietly()
                }
            }

            override fun onFontDecoded(name: String, data: ByteArray): Boolean {
                if (failed) return false
                // Bound staged font + script bytes live against the pre-staging cap so an
                // oversized ASS never fills low-storage flash before finish().
                if (stagedFontBytes + stagedScriptBytes + data.size.toLong() > initialCap) {
                    failed = true
                    deleteStagedFontsQuietly()
                    return false
                }
                val index = manifestEntries.size
                val fileName = "font_$index.bin"
                val fontFile = File(stagingDir, fileName)
                return try {
                    fontFile.writeBytes(data)
                    val safeName = name.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
                    manifestEntries.add("$fileName\t${data.size}\t$safeName")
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
                            for (entry in manifestEntries) {
                                append(entry).append('\n')
                            }
                        }
                        File(stagingDir, MANIFEST_FILE).writeText(manifestText, Charsets.UTF_8)
                        val targetDir = File(cacheRoot, key)
                        synchronized(CACHE_LOCK) {
                            if (targetDir.exists()) {
                                deleteRecursivelyQuietly(targetDir)
                            }
                            if (stagingDir.renameTo(targetDir)) {
                                val committedScript = File(targetDir, SCRIPT_FILE)
                                targetDir.setLastModified(clockMs())
                                evictIfNeededLocked(protectedDir = targetDir, capOverride = initialCap)
                                return CommitResult.CachedOnDisk(
                                    file = committedScript,
                                    length = committedScript.length(),
                                )
                            }
                        }
                    } catch (error: IOException) {
                        Log.w(TAG, "Failed committing ASS cache entry $key", error)
                    }
                }
                return fallbackFromStaging(stagedScriptFile, stagingDir, strippedScriptBytes, smallInMemoryMaxBytes)
            }

            override fun abort() {
                failed = true
                closeScriptStream()
                deleteRecursivelyQuietly(stagingDir)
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
     * script so it never resides in the Java ART heap. Registered in the
     * process-wide [activeSpillFiles] set until [releaseSpillFile] is called so
     * maintenance sweeps never delete an active spill file.
     */
    @Throws(IOException::class)
    fun createSpillFile(): File {
        runStartupMaintenanceIfNeeded()
        val spillDir = File(cacheRoot, SPILL_DIR_NAME)
        if (!spillDir.exists() && !spillDir.mkdirs()) {
            throw IOException("Unable to create ASS spill directory ${spillDir.path}")
        }
        synchronized(CACHE_LOCK) {
            pruneInactiveSpillFilesLocked(spillDir)
            val existingSpillBytes = directorySize(spillDir)
            if (existingSpillBytes >= MAX_TOTAL_SPILL_BYTES) {
                throw IOException(
                    "ASS spill storage cap reached ($existingSpillBytes / $MAX_TOTAL_SPILL_BYTES bytes)",
                )
            }
            val created = File.createTempFile("spill-", ".ass", spillDir)
            activeSpillFiles.add(created.canonicalFile)
            return created
        }
    }

    /** Unregisters and deletes an owned spill file once its replay entry is gone. */
    fun releaseSpillFile(file: File) {
        synchronized(CACHE_LOCK) {
            activeSpillFiles.remove(canonicalOrSelf(file))
            deleteQuietly(file)
        }
    }

    internal fun activeSpillCount(): Int = synchronized(CACHE_LOCK) { activeSpillFiles.size }

    private fun fallbackFromStaging(
        stagedScriptFile: File,
        stagingDir: File,
        strippedScriptBytes: Long,
        smallInMemoryMaxBytes: Long,
    ): CommitResult {
        return try {
            if (strippedScriptBytes <= smallInMemoryMaxBytes) {
                val bytes = if (stagedScriptFile.isFile) stagedScriptFile.readBytes() else ByteArray(0)
                CommitResult.SmallInMemory(bytes)
            } else {
                val spillFile = createSpillFile()
                try {
                    if (!stagedScriptFile.renameTo(spillFile)) {
                        stagedScriptFile.copyTo(spillFile, overwrite = true)
                    }
                    CommitResult.TempOnDisk(spillFile, spillFile.length())
                } catch (error: Throwable) {
                    releaseSpillFile(spillFile)
                    throw error
                }
            }
        } finally {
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
                        deleteRecursivelyQuietly(child)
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
            if (activeSpillFiles.contains(canonicalOrSelf(file))) continue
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
            if (dir != protectedDir && maxEntryAgeMs > 0L && now - dir.lastModified() > maxEntryAgeMs) {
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
        private const val SPILL_DIR_NAME = "tmp-spill"
        private const val MANIFEST_VERSION = "v2"
        private const val SCRIPT_STREAM_BUFFER_BYTES = 64 * 1024
        private const val USABLE_SPACE_FRACTION_DIVISOR = 10L // At most 10% of free storage
        private const val ORPHAN_TMP_AGE_MS = 10L * 60L * 1000L // 10 minutes
        private const val ORPHAN_SPILL_AGE_MS = 2L * 60L * 60L * 1000L // 2 hours
        private const val MAX_RETAINED_INACTIVE_SPILL_FILES = 2
        private const val MAX_TOTAL_SPILL_BYTES = 256L * 1024L * 1024L // 256 MiB total active spill ceiling

        private val CACHE_LOCK = Any()
        private val activeSpillFiles = HashSet<File>()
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

        internal fun cacheKey(
            uri: Uri,
            responseHeaders: Map<String, List<String>>,
            declaredLength: Long,
            stableIdentity: String? = null,
        ): String? {
            if (hasNoStoreCacheControl(responseHeaders)) {
                return null
            }
            val etag = firstHeaderIgnoreCase(responseHeaders, "ETag")?.trim().orEmpty()
            val lastModified = firstHeaderIgnoreCase(responseHeaders, "Last-Modified")?.trim().orEmpty()
            if (etag.isEmpty() && lastModified.isEmpty()) {
                return null
            }
            val identity = stableIdentity?.takeIf(String::isNotBlank) ?: normalizedUriIdentity(uri)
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

        private fun normalizedUriIdentity(uri: Uri): String {
            val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
            val authority = uri.authority?.lowercase(Locale.US).orEmpty()
            val path = uri.path.orEmpty()
            val filteredQuery = try {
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
            return buildString {
                if (scheme.isNotEmpty()) append(scheme).append("://")
                append(authority)
                append(path)
                if (filteredQuery.isNotEmpty()) append('?').append(filteredQuery)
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

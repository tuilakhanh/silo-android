package org.siloserver.silo.common.player.subtitle

import android.net.Uri
import android.util.Log
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import org.siloserver.silo.libass.LibassBridge

/**
 * Bounded LRU local disk cache for large external ASS sidecar subtitles.
 *
 * External ASS files with embedded `[Fonts]` routinely reach 60–200 MiB on the
 * wire while the actual script text is under 2 MiB. Caching the already-decoded
 * binary font payloads and stripped script locally (keyed by URI identity plus
 * HTTP `ETag` / `Last-Modified` / `Content-Length`) lets subsequent opens,
 * resumes, and seeks load in ~100–300 ms from flash storage without
 * re-downloading or re-UUdecoding hundreds of megabytes.
 *
 * Entries are only cached when the server supplies an `ETag` or `Last-Modified`
 * validator so server-side timing edits/resets automatically invalidate stale
 * entries.
 */
internal class AssSidecarDiskCache(
    private val cacheRoot: File,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    private val minCacheableWireBytes: Long = DEFAULT_MIN_CACHEABLE_WIRE_BYTES,
) {
    interface Writer {
        fun onFontDecoded(name: String, data: ByteArray)
        fun commit(strippedScript: ByteArray, totalWireBytes: Long)
        fun abort()
    }

    data class Hit(
        val strippedScript: ByteArray,
        val fontCount: Int,
        val fontBytes: Long,
    )

    private val ioLock = Any()

    /**
     * Looks up a cached entry matching [uri] and HTTP [responseHeaders]. When
     * found, feeds every cached binary font into [fontReceiver] and returns the
     * stripped script bytes; returns null on a miss or corrupt entry.
     */
    fun tryLoad(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
        declaredLength: Long,
        fontReceiver: LibassBridge.FontReceiver,
    ): Hit? {
        val key = cacheKey(uri, responseHeaders, declaredLength) ?: return null
        val entryDir = File(cacheRoot, key)
        val manifest = File(entryDir, MANIFEST_FILE)
        val scriptFile = File(entryDir, SCRIPT_FILE)
        if (!manifest.isFile || !scriptFile.isFile) return null

        return try {
            val lines = manifest.readLines(Charsets.UTF_8)
            if (lines.isEmpty() || lines[0] != MANIFEST_VERSION) {
                deleteRecursivelyQuietly(entryDir)
                return null
            }
            var fontCount = 0
            var fontBytes = 0L
            for (i in 1 until lines.size) {
                val line = lines[i]
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab + 1 >= line.length) continue
                val fileName = line.substring(0, tab)
                val fontName = line.substring(tab + 1)
                val fontFile = File(entryDir, fileName)
                if (!fontFile.isFile) {
                    deleteRecursivelyQuietly(entryDir)
                    return null
                }
                val bytes = fontFile.readBytes()
                fontReceiver.addFont(fontName, bytes)
                fontCount++
                fontBytes += bytes.size.toLong()
            }
            val script = scriptFile.readBytes()
            entryDir.setLastModified(System.currentTimeMillis())
            Hit(strippedScript = script, fontCount = fontCount, fontBytes = fontBytes)
        } catch (error: IOException) {
            Log.w(TAG, "Failed reading cached ASS sidecar $key", error)
            deleteRecursivelyQuietly(entryDir)
            null
        }
    }

    /**
     * Begins staging a new cache entry if [responseHeaders] carry a validator
     * (`ETag` or `Last-Modified`). Returns null when caching is not applicable.
     */
    fun beginWrite(
        uri: Uri,
        responseHeaders: Map<String, List<String>>,
        declaredLength: Long,
    ): Writer? {
        if (declaredLength in 0L until minCacheableWireBytes) return null
        val key = cacheKey(uri, responseHeaders, declaredLength) ?: return null
        if (!cacheRoot.exists() && !cacheRoot.mkdirs()) return null
        val stagingDir = File(cacheRoot, "$key.tmp-${System.nanoTime()}")
        if (!stagingDir.mkdirs()) return null

        return object : Writer {
            private val manifestEntries = mutableListOf<String>()
            private var stagedBytes = 0L
            private var failed = false

            override fun onFontDecoded(name: String, data: ByteArray) {
                if (failed) return
                val index = manifestEntries.size
                val fileName = "font_$index.bin"
                try {
                    File(stagingDir, fileName).writeBytes(data)
                    val safeName = name.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
                    manifestEntries.add("$fileName\t$safeName")
                    stagedBytes += data.size.toLong()
                } catch (error: IOException) {
                    failed = true
                    Log.w(TAG, "Failed staging ASS font $name", error)
                }
            }

            override fun commit(strippedScript: ByteArray, totalWireBytes: Long) {
                if (failed || totalWireBytes < minCacheableWireBytes || manifestEntries.isEmpty()) {
                    abort()
                    return
                }
                try {
                    File(stagingDir, SCRIPT_FILE).writeBytes(strippedScript)
                    val manifestText = buildString {
                        append(MANIFEST_VERSION).append('\n')
                        for (entry in manifestEntries) {
                            append(entry).append('\n')
                        }
                    }
                    File(stagingDir, MANIFEST_FILE).writeText(manifestText, Charsets.UTF_8)
                    val targetDir = File(cacheRoot, key)
                    synchronized(ioLock) {
                        if (targetDir.exists()) {
                            deleteRecursivelyQuietly(targetDir)
                        }
                        if (!stagingDir.renameTo(targetDir)) {
                            deleteRecursivelyQuietly(stagingDir)
                            return
                        }
                        targetDir.setLastModified(System.currentTimeMillis())
                        evictLruIfNeededLocked()
                    }
                } catch (error: IOException) {
                    Log.w(TAG, "Failed committing ASS cache entry $key", error)
                    abort()
                }
            }

            override fun abort() {
                failed = true
                deleteRecursivelyQuietly(stagingDir)
            }
        }
    }

    private fun evictLruIfNeededLocked() {
        val entries = cacheRoot.listFiles()
            ?.filter { it.isDirectory && !it.name.contains(".tmp-") }
            ?: return
        var total = 0L
        val sized = entries.map { dir ->
            val size = directorySize(dir)
            total += size
            dir to size
        }
        if (total <= maxCacheBytes) return
        for ((dir, size) in sized.sortedBy { it.first.lastModified() }) {
            if (total <= maxCacheBytes) break
            deleteRecursivelyQuietly(dir)
            total -= size
        }
    }

    private fun directorySize(dir: File): Long =
        dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    private fun deleteRecursivelyQuietly(file: File) {
        runCatching { file.deleteRecursively() }
    }

    internal companion object {
        private const val TAG = "SiloAssSidecar"
        private const val MANIFEST_FILE = "manifest.txt"
        private const val SCRIPT_FILE = "script.ass"
        private const val MANIFEST_VERSION = "v1"

        const val DEFAULT_MAX_CACHE_BYTES = 512L * 1024L * 1024L // 512 MiB LRU cap
        const val DEFAULT_MIN_CACHEABLE_WIRE_BYTES = 4L * 1024L * 1024L // Only disk-cache >= 4 MiB ASS files

        internal fun cacheKey(
            uri: Uri,
            responseHeaders: Map<String, List<String>>,
            declaredLength: Long,
        ): String? {
            val etag = firstHeaderIgnoreCase(responseHeaders, "ETag")?.trim().orEmpty()
            val lastModified = firstHeaderIgnoreCase(responseHeaders, "Last-Modified")?.trim().orEmpty()
            if (etag.isEmpty() && lastModified.isEmpty()) {
                return null
            }
            val stablePath = uri.path?.takeIf { it.isNotBlank() } ?: uri.toString()
            val rawKey = "$stablePath|$etag|$lastModified|$declaredLength"
            val digest = MessageDigest.getInstance("SHA-256").digest(rawKey.toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (b in digest) {
                    append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
                }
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

package com.pockref.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference

/** File-based LRU cache, shared by all decoder instances using the same directory. */
internal class DiskThumbnailCache(
    directory: File,
    maxBytes: Long,
) {
    private val cacheDir = directory.canonicalFile
    private val indexFile = File(cacheDir, "index")
    private val state = synchronized(states) {
        states.entries.removeAll { it.value.get() == null }
        states[cacheDir.path]?.get() ?: CacheState().also {
            states[cacheDir.path] = WeakReference(it)
        }
    }

    private class CacheState {
        val index = LinkedHashMap<String, File>(16, 0.75f, true)
        var initialized = false
        var maxBytes = Long.MAX_VALUE
    }

    companion object {
        private const val TEMP_PREFIX = ".thumbnail-"
        private val states = mutableMapOf<String, WeakReference<CacheState>>()
    }

    init {
        require(maxBytes >= 0)
        synchronized(state) {
            cacheDir.mkdirs()
            state.maxBytes = minOf(state.maxBytes, maxBytes)
            if (!state.initialized) {
                // Preserve the original one-time invalidation of broken v1 thumbnails.
                val marker = File(cacheDir, ".v2_migrated")
                if (marker.exists()) loadIndex()
                try {
                    marker.createNewFile()
                } catch (_: Exception) {
                    // Disk caching is best effort, including the legacy marker.
                }
                state.initialized = true
            }
            reconcileAndTrim()
            saveIndex()
        }
    }

    fun get(key: String): Bitmap? = synchronized(state) {
        val file = state.index[key] ?: return@synchronized null
        if (!file.isFile) {
            state.index.remove(key)
            saveIndex()
            return@synchronized null
        }
        BitmapFactory.decodeFile(file.absolutePath)
    }

    fun put(key: String, bitmap: Bitmap) {
        synchronized(state) {
            // Keys containing separators cannot be represented in the legacy index.
            if (key.isEmpty() || key.any { it == '\t' || it == '\n' || it == '\r' }) return
            cacheDir.mkdirs()
            val file = File(cacheDir, thumbnailCacheFileName(key))
            val written = writeAtomically(file) { out ->
                val compressed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, out)
                } else {
                    @Suppress("DEPRECATION")
                    bitmap.compress(Bitmap.CompressFormat.WEBP, 80, out)
                }
                check(compressed) { "Thumbnail compression failed" }
            }
            if (!written) return

            state.index.put(key, file)?.takeIf { it != file }?.delete()
            reconcileAndTrim()
            saveIndex()
        }
    }

    private fun loadIndex() {
        try {
            val names = mutableSetOf<String>()
            val keys = mutableSetOf<String>()
            indexFile.useLines { lines ->
                lines.forEach { line ->
                    val parts = line.split('\t')
                    check(parts.size == 3 && parts[0].isNotEmpty())
                    check(parts[2].toLongOrNull()?.let { it >= 0L } == true)
                    val name = parts[1]
                    check(File(name).name == name && name.endsWith(".webp"))
                    check(keys.add(parts[0]) && names.add(name))
                    val file = File(cacheDir, name)
                    if (file.isFile) state.index[parts[0]] = file
                }
            }
        } catch (_: Exception) {
            // Missing, truncated or invalid indexes make all WebP files reclaimable.
            state.index.clear()
        }
    }

    private fun reconcileAndTrim() {
        state.index.entries.removeAll { !it.value.isFile }
        val indexedNames = state.index.values.mapTo(mutableSetOf()) { it.name }
        var totalBytes = 0L
        cacheDir.listFiles()?.filter { it.isFile }?.forEach { file ->
            val thumbnail = file.extension.equals("webp", ignoreCase = true)
            val temporary = file.name.startsWith(TEMP_PREFIX) && file.name.endsWith(".tmp")
            if (thumbnail || temporary) {
                if ((temporary || file.name !in indexedNames) && file.delete()) return@forEach
                totalBytes += file.length()
            }
        }

        // Include files whose deletion failed in the actual total. Keep failed
        // evictions indexed so later writes can retry them.
        val entries = state.index.entries.iterator()
        while (totalBytes > state.maxBytes && entries.hasNext()) {
            val file = entries.next().value
            val size = file.length()
            if (file.delete() || !file.exists()) {
                totalBytes -= size
                entries.remove()
            }
        }
    }

    private fun saveIndex() {
        writeAtomically(indexFile) { out ->
            val contents = state.index.entries.joinToString("\n") { (key, file) ->
                "$key\t${file.name}\t${file.length()}"
            }
            out.write(contents.toByteArray(Charsets.UTF_8))
        }
    }

    private fun writeAtomically(file: File, write: (FileOutputStream) -> Unit): Boolean {
        var temporary: File? = null
        return try {
            val tempFile = File.createTempFile(TEMP_PREFIX, ".tmp", cacheDir)
            temporary = tempFile
            FileOutputStream(tempFile).use { out ->
                write(out)
                out.fd.sync()
            }
            Os.rename(tempFile.absolutePath, file.absolutePath)
            true
        } catch (_: Exception) {
            // The previously committed file remains usable on any write failure.
            false
        } finally {
            temporary?.delete()
        }
    }
}

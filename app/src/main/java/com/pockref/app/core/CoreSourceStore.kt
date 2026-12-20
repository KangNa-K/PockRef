package com.pockref.app.core

import android.content.Context
import android.system.Os
import com.pockref.app.model.SceneImage
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.WeakHashMap

/** Offsets use unsigned bits throughout the JSON ABI, including values above Long.MAX_VALUE. */
data class CoreSourceRef(
    val path: String,
    val offset: ULong = 0uL,
    val length: ULong,
    val hash: String? = null,
)

class CoreSourceStore private constructor(private val directory: File, private val cleanupRoot: File?) {
    constructor(directory: File) : this(directory, null)
    constructor(context: Context) : this(
        File(File(context.applicationContext.filesDir, "core_sources"), processDirectoryName),
        File(context.applicationContext.filesDir, "core_sources"),
    )

    private val byteSources = WeakHashMap<ByteArray, CoreSourceRef>()

    /** ByteArray keys have identity equality. Gesture copies reuse their already-written source. */
    @Synchronized
    fun put(bytes: ByteArray): CoreSourceRef {
        byteSources[bytes]?.takeIf { File(it.path).isFile }?.let { return it }
        ensureDirectory()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val destination = File(directory, hash)
        synchronized(writeLock) {
            if (!destination.isFile) {
                val temporary = File.createTempFile("source-", ".tmp", directory)
                try {
                    FileOutputStream(temporary).use { output ->
                        output.write(bytes)
                        output.fd.sync()
                    }
                    // Both paths share a filesystem. A failed rename leaves the prior blob intact.
                    Os.rename(temporary.absolutePath, destination.absolutePath)
                } finally {
                    temporary.delete()
                }
            }
            if (destination.length() != bytes.size.toLong()) {
                throw IOException("Core source blob has an unexpected length")
            }
        }
        return CoreSourceRef(destination.absolutePath, length = bytes.size.toULong(), hash = hash)
            .also { byteSources[bytes] = it }
    }

    fun sourceFor(
        image: SceneImage,
        sourceFile: File? = null,
        resolveBytes: ((SceneImage) -> ByteArray?)? = null,
    ): CoreSourceRef {
        preparedSource(image)?.let { return it }
        image.sourcePath?.let { path ->
            return CoreSourceRef(path, image.sourceOffset.toULong(), image.sourceLength.toULong(), image.sourceHash)
        }
        if (image.imageBytes.isNotEmpty()) return put(image.imageBytes)
        if (sourceFile != null && image.imageByteOffset >= 0 && image.imageByteLength > 0) {
            return CoreSourceRef(
                sourceFile.absolutePath,
                image.imageByteOffset.toULong(),
                image.imageByteLength.toULong(),
            ).also(::validate)
        }
        val bytes = resolveBytes?.invoke(image)
            ?: throw IOException("No readable file source for image '${image.id}'")
        return put(bytes)
    }

    @Synchronized
    fun preparedSource(image: SceneImage): CoreSourceRef? = image.sourcePath?.let {
        CoreSourceRef(it, image.sourceOffset.toULong(), image.sourceLength.toULong(), image.sourceHash)
    } ?: byteSources[image.imageBytes]

    @Synchronized
    fun preparedSource(bytes: ByteArray): CoreSourceRef? = byteSources[bytes]

    internal fun owns(source: CoreSourceRef): Boolean {
        val file = File(source.path).absoluteFile
        return file.parentFile == directory.absoluteFile && source.offset == 0uL && blobName.matches(file.name)
    }

    /** Call from an IO dispatcher before publishing imported images to the UI. */
    fun externalize(
        image: SceneImage,
        resolveBytes: ((SceneImage) -> ByteArray?)? = null,
        sourceFile: File? = null,
    ): SceneImage {
        val original = sourceFor(image, sourceFile, resolveBytes)
        val source = importSource(original)
        if (image.sourcePath == source.path && image.sourceOffset.toULong() == source.offset &&
            image.sourceLength.toULong() == source.length && image.sourceHash == source.hash &&
            image.imageBytes.isEmpty() && image.imageByteOffset == -1 && image.imageByteLength == 0
        ) return image
        return image.copy(
            imageBytes = ByteArray(0), imageByteOffset = -1, imageByteLength = 0,
            sourcePath = source.path, sourceOffset = source.offset.toLong(),
            sourceLength = source.length.toLong(), sourceHash = source.hash,
        )
    }

    /** Streams parser-owned ranges to durable content-addressed blobs without allocating image bytes. */
    @Synchronized
    fun importSource(source: CoreSourceRef): CoreSourceRef {
        val file = File(source.path).absoluteFile
        if (owns(source) && file.length().toULong() == source.length) {
            validate(source)
            return source.copy(hash = file.name)
        }
        val (offset, length) = checkedRegion(source)
        ensureDirectory()
        val temporary = File.createTempFile("source-", ".tmp", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            RandomAccessFile(source.path, "r").use { input ->
                input.seek(offset)
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var remaining = length
                    while (remaining > 0) {
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (count < 0) throw IOException("Core source was truncated during import")
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        remaining -= count
                    }
                    output.fd.sync()
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val destination = File(directory, hash)
            synchronized(writeLock) {
                if (!destination.isFile) Os.rename(temporary.absolutePath, destination.absolutePath)
                if (destination.length() != length) throw IOException("Core source blob has an unexpected length")
            }
            return CoreSourceRef(destination.absolutePath, length = source.length, hash = hash)
        } finally { temporary.delete() }
    }

    fun importRegion(source: CoreSourceRef): CoreSourceRef = importSource(source)

    fun contentHash(source: CoreSourceRef): String {
        val (offset, length) = checkedRegion(source)
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(source.path, "r").use { input ->
            input.seek(offset)
            val buffer = ByteArray(64 * 1024)
            var remaining = length
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw IOException("Core source ended before its declared length")
                digest.update(buffer, 0, count)
                remaining -= count
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun validate(source: CoreSourceRef) {
        checkedRegion(source)
    }

    fun read(source: CoreSourceRef): ByteArray {
        val (offset, length) = checkedRegion(source)
        if (length > Int.MAX_VALUE) throw IOException("Core source is too large for a Kotlin ByteArray")
        return RandomAccessFile(source.path, "r").use { input ->
            input.seek(offset)
            ByteArray(length.toInt()).also { input.readFully(it) }
        }
    }

    private fun checkedRegion(source: CoreSourceRef): Pair<Long, Long> {
        if (source.offset > Long.MAX_VALUE.toULong() || source.length > Long.MAX_VALUE.toULong()) {
            throw IOException("Core source region exceeds Android file address range")
        }
        val file = File(source.path)
        if (!file.isFile || !file.canRead()) throw IOException("Core source file is unavailable")
        val offset = source.offset.toLong()
        val length = source.length.toLong()
        val fileLength = file.length()
        if (offset > fileLength || length > fileLength - offset) {
            throw IOException("Core source region is outside its file")
        }
        return offset to length
    }

    private fun ensureDirectory() = synchronized(writeLock) {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Cannot create core source directory")
        }
        cleanupRoot?.let { root ->
            if (root.absolutePath !in cleanedRoots) {
                cleanupPreviousProcessSources(root, directory)
                cleanedRoots.add(root.absolutePath)
            }
        }
    }

    companion object {
        private val processDirectoryName = "process-${UUID.randomUUID()}"
        private val cleanedRoots = mutableSetOf<String>()
        private val blobName = Regex("[a-f0-9]{64}")
        private val processName = Regex("process-[a-f0-9-]{36}")
        private val temporaryName = Regex("source-.*\\.tmp")

        internal fun cleanupPreviousProcessSources(root: File, current: File) {
            root.listFiles()?.forEach { child ->
                if (child != current && (processName.matches(child.name) || blobName.matches(child.name) || temporaryName.matches(child.name))) {
                    child.deleteRecursively()
                }
            }
        }

        private val writeLock = Any()
    }
}

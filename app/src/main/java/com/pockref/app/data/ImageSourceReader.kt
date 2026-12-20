package com.pockref.app.data

import com.pockref.app.model.SceneImage
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.WeakHashMap

/** Reads encoded sources without depending on a parser's mutable file binding. */
object ImageSourceReader {
    private val inlineIdentities = WeakHashMap<ByteArray, String>()

    /** Capture the legacy scene file before handing an image to asynchronous work. */
    fun bind(image: SceneImage, legacySourceFile: File?): SceneImage {
        if (image.sourcePath != null || image.imageBytes.isNotEmpty() ||
            image.imageByteOffset < 0 || image.imageByteLength <= 0 || legacySourceFile == null
        ) {
            return image
        }
        return image.copy(
            sourcePath = legacySourceFile.absolutePath,
            sourceOffset = image.imageByteOffset.toLong(),
            sourceLength = image.imageByteLength.toLong(),
        )
    }

    fun length(image: SceneImage): Long = when {
        image.sourcePath != null -> image.sourceLength
        image.imageBytes.isNotEmpty() -> image.imageBytes.size.toLong()
        image.imageByteOffset >= 0 -> image.imageByteLength.toLong()
        else -> 0L
    }

    /** Explicit references are authoritative, including when their file is unavailable. */
    fun open(image: SceneImage, legacySourceFile: File? = null): InputStream? {
        val source = bind(image, legacySourceFile)
        source.sourcePath?.let { path ->
            return open(File(path), source.sourceOffset, source.sourceLength)
        }
        return source.imageBytes.takeIf { it.isNotEmpty() }?.let(::ByteArrayInputStream)
    }

    fun read(image: SceneImage, legacySourceFile: File? = null): ByteArray? {
        val source = bind(image, legacySourceFile)
        source.sourcePath?.let { path ->
            return read(File(path), source.sourceOffset, source.sourceLength)
        }
        return source.imageBytes.takeIf { it.isNotEmpty() }
    }

    fun open(file: File, offset: Long, length: Long): InputStream {
        val input = FileInputStream(file)
        try {
            checkRange(offset, length, input.channel.size())
            input.channel.position(offset)
            return RangeInputStream(input, length)
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }

    fun read(file: File, offset: Long, length: Long): ByteArray {
        if (length > Int.MAX_VALUE) throw IOException("Image source is too large for a ByteArray")
        return open(file, offset, length).use { input ->
            val bytes = ByteArray(length.toInt())
            var position = 0
            while (position < bytes.size) {
                val count = input.read(bytes, position, bytes.size - position)
                if (count < 0) throw EOFException("Image source was truncated")
                position += count
            }
            bytes
        }
    }

    /** Includes the source itself so equal-size replacements invalidate decoded caches. */
    fun identity(image: SceneImage, legacySourceFile: File? = null): String? {
        val source = bind(image, legacySourceFile)
        source.sourcePath?.let { path ->
            val file = File(path)
            val fileLength = file.length()
            val absolutePath = file.absolutePath
            return "file:${absolutePath.length}:$absolutePath:${source.sourceOffset}:${source.sourceLength}:" +
                "${source.sourceHash.orEmpty()}:$fileLength:${file.lastModified()}"
        }
        val bytes = source.imageBytes.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(inlineIdentities) {
            inlineIdentities.getOrPut(bytes) {
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                "inline:$digest:${bytes.size}"
            }
        }
    }

    private fun checkRange(offset: Long, length: Long, fileLength: Long) {
        if (offset < 0L || length <= 0L || offset > fileLength || length > fileLength - offset) {
            throw IOException("Image range is outside its source file: offset=$offset length=$length size=$fileLength")
        }
    }

    /** Owns its descriptor, so a concurrent parser rebind/release cannot redirect reads. */
    private class RangeInputStream(
        private val input: FileInputStream,
        private var remaining: Long,
    ) : InputStream() {
        private var closed = false

        override fun read(): Int {
            checkOpen()
            if (remaining == 0L) return -1
            val value = input.read()
            if (value < 0) throw EOFException("Image source was truncated")
            remaining--
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || offset > bytes.size || length > bytes.size - offset) {
                throw IndexOutOfBoundsException()
            }
            checkOpen()
            if (length == 0) return 0
            if (remaining == 0L) return -1
            val count = input.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
            if (count < 0) throw EOFException("Image source was truncated")
            remaining -= count
            return count
        }

        override fun skip(count: Long): Long {
            checkOpen()
            val skipped = input.skip(count.coerceIn(0L, remaining))
            remaining -= skipped
            return skipped
        }

        override fun available(): Int {
            checkOpen()
            return minOf(remaining, input.available().toLong()).toInt()
        }

        override fun close() {
            closed = true
            input.close()
        }

        private fun checkOpen() {
            if (closed) throw IOException("Image source stream is closed")
        }
    }
}

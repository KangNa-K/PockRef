package com.pockref.app.data

import androidx.compose.ui.geometry.Offset
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImageSourceReaderTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun inlineLegacyBytesRemainReadable() {
        val bytes = byteArrayOf(1, 2, 3)
        val image = image().copy(imageBytes = bytes)

        assertSame(bytes, ImageSourceReader.read(image))
        assertArrayEquals(bytes, ImageSourceReader.open(image)!!.use { it.readBytes() })
        assertEquals(3L, ImageSourceReader.length(image))
        assertNull(ImageSourceReader.read(image()))
    }

    @Test
    fun explicitReferenceWinsOverInlineAndLegacyOffsets() {
        val source = temporary.newFile().apply { writeBytes(byteArrayOf(11, 22, 33, 44)) }
        val image = image().copy(
            imageBytes = byteArrayOf(99),
            imageByteOffset = 0,
            imageByteLength = 1,
            sourcePath = source.absolutePath,
            sourceOffset = 1,
            sourceLength = 2,
        )

        assertArrayEquals(byteArrayOf(22, 33), ImageSourceReader.read(image))
        assertEquals(2L, ImageSourceReader.length(image))
    }

    @Test
    fun invalidExplicitReferenceFailsWithoutFallingBackToOtherData() {
        val source = temporary.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val image = image().copy(
            imageBytes = byteArrayOf(99),
            sourcePath = source.absolutePath,
            sourceOffset = 2,
            sourceLength = 2,
        )

        assertThrows(IOException::class.java) { ImageSourceReader.read(image) }
        source.delete()
        assertThrows(IOException::class.java) { ImageSourceReader.open(image) }
    }

    @Test
    fun legacyBindingRemainsFixedWhenParserSourceChanges() {
        val first = temporary.newFile().apply { writeBytes(byteArrayOf(0, 11, 12, 0)) }
        val second = temporary.newFile().apply { writeBytes(byteArrayOf(0, 21, 22, 0)) }
        val legacy = image().copy(imageByteOffset = 1, imageByteLength = 2)
        val bound = ImageSourceReader.bind(legacy, first)

        assertEquals(first.absolutePath, bound.sourcePath)
        assertArrayEquals(byteArrayOf(11, 12), ImageSourceReader.read(bound, second))
        assertSame(bound, ImageSourceReader.bind(bound, second))
        assertArrayEquals(byteArrayOf(21, 22), ImageSourceReader.read(legacy, second))
    }

    @Test
    fun decoderRemembersLegacyImageBindingAcrossRebindAndRelease() {
        val first = temporary.newFile().apply { writeBytes(byteArrayOf(0, 11, 12)) }
        val second = temporary.newFile().apply { writeBytes(byteArrayOf(0, 21, 22)) }
        val legacy = image().copy(imageByteOffset = 1, imageByteLength = 2)
        val decoder = SceneImageDecoder(null)

        decoder.setSourceFile(first)
        assertArrayEquals(byteArrayOf(11, 12), decoder.readImageBytes(legacy))
        decoder.setSourceFile(second)
        assertArrayEquals(byteArrayOf(11, 12), decoder.readImageBytes(legacy))
        decoder.release()
        assertArrayEquals(byteArrayOf(11, 12), decoder.readImageBytes(legacy))
    }

    @Test
    fun independentStreamsStopAtTheirImageBoundary() {
        val source = temporary.newFile().apply { writeBytes(byteArrayOf(0, 11, 12, 21, 22, 99)) }
        ImageSourceReader.open(source, 1, 2).use { first ->
            ImageSourceReader.open(source, 3, 2).use { second ->
                assertEquals(11, first.read())
                assertEquals(21, second.read())
                assertEquals(1L, first.skip(Long.MAX_VALUE))
                assertEquals(-1, first.read())
                assertEquals(0, first.read(ByteArray(0)))
                assertEquals(22, second.read())
                assertEquals(-1, second.read())
            }
        }
    }

    @Test
    fun rangesRejectNegativeEmptyOutOfBoundsAndOverflowingValues() {
        val source = temporary.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val invalidRanges = listOf(
            -1L to 1L,
            0L to -1L,
            0L to 0L,
            3L to 1L,
            2L to 2L,
            Long.MAX_VALUE to 1L,
            1L to Long.MAX_VALUE,
        )

        invalidRanges.forEach { (offset, length) ->
            assertThrows(IOException::class.java) {
                ImageSourceReader.open(source, offset, length).close()
            }
        }
        assertThrows(IOException::class.java) {
            ImageSourceReader.read(source, 0, Int.MAX_VALUE.toLong() + 1)
        }
    }

    @Test
    fun fileOffsetsLargerThanIntRemainAddressable() {
        val source = temporary.newFile()
        val offset = Int.MAX_VALUE.toLong() + 32
        RandomAccessFile(source, "rw").use {
            it.seek(offset)
            it.write(byteArrayOf(41, 42))
        }

        assertArrayEquals(byteArrayOf(41, 42), ImageSourceReader.read(source, offset, 2))
    }

    @Test
    fun truncationAndClosedStreamsFailExplicitly() {
        val source = temporary.newFile().apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val stream = ImageSourceReader.open(source, 1, 3)
        try {
            RandomAccessFile(source, "rw").use { it.setLength(1) }
            assertThrows(EOFException::class.java) { stream.read() }
        } finally {
            stream.close()
        }
        assertThrows(IOException::class.java) { stream.read() }
    }

    @Test
    fun identitiesTrackHashPathRangeAndEqualSizeInlineReplacements() {
        val source = temporary.newFile().apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val fileImage = image().copy(sourcePath = source.absolutePath, sourceLength = 2, sourceHash = "first")
        val identity = ImageSourceReader.identity(fileImage)

        assertNotEquals(identity, ImageSourceReader.identity(fileImage.copy(sourceOffset = 1)))
        assertNotEquals(identity, ImageSourceReader.identity(fileImage.copy(sourceLength = 3)))
        assertNotEquals(identity, ImageSourceReader.identity(fileImage.copy(sourceHash = "second")))
        assertNotEquals(identity, ImageSourceReader.identity(fileImage.copy(sourcePath = "${source.absolutePath}.other")))
        assertNotEquals(
            ImageSourceReader.identity(image().copy(imageBytes = byteArrayOf(1, 2))),
            ImageSourceReader.identity(image().copy(imageBytes = byteArrayOf(3, 4))),
        )
        assertEquals(
            ImageSourceReader.identity(image().copy(imageBytes = byteArrayOf(1, 2))),
            ImageSourceReader.identity(image().copy(imageBytes = byteArrayOf(1, 2))),
        )
    }

    @Test
    fun legacyCustomScenesPublishIndependentRangesAcrossOpenAndRelease() {
        val firstBytes = byteArrayOf(11, 12, 13)
        val first = temporary.newFile().apply { writeBytes(customScene(firstBytes)) }
        val second = temporary.newFile().apply { writeBytes(customScene(byteArrayOf(21, 22, 23))) }
        val codec = PurSceneCodec()
        try {
            val image = codec.readFromFile(first).images.single()
            assertEquals(first.absolutePath, image.sourcePath)
            assertEquals(0, image.imageBytes.size)
            codec.readFromFile(second)
            codec.release()
            assertArrayEquals(firstBytes, codec.imageDecoder.readImageBytes(image))
        } finally {
            codec.release()
        }
    }

    @Test
    fun streamSceneBackingRemainsReadableAfterCodecRelease() {
        val bytes = byteArrayOf(31, 32, 33)
        val codec = PurSceneCodec().apply { initCacheDir(temporary.root) }
        val image = try {
            customScene(bytes).inputStream().use { codec.read(it) }.images.single()
        } finally {
            codec.release()
        }

        assertEquals(temporary.root, File(image.sourcePath!!).parentFile)
        assertArrayEquals(bytes, ImageSourceReader.read(image))
    }

    @Test
    fun codecOwnedStreamBackingCanBeReleasedAfterSourceCopy() {
        val codec = PurSceneCodec().apply { initCacheDir(temporary.root) }
        val scene = try {
            customScene(byteArrayOf(41, 42, 43)).inputStream().use(codec::read)
        } catch (error: Throwable) {
            codec.release()
            throw error
        }
        val source = File(scene.images.single().sourcePath!!)
        val original = scene.images.single()
        val copiedBytes = checkNotNull(ImageSourceReader.read(original))
        val durableFile = File(temporary.root, "durable-image.bin").apply { writeBytes(copiedBytes) }
        val durableImage = original.copy(
            imageBytes = ByteArray(0),
            imageByteOffset = -1,
            imageByteLength = 0,
            sourcePath = durableFile.absolutePath,
            sourceOffset = 0,
            sourceLength = copiedBytes.size.toLong(),
            sourceHash = null,
        )
        val durableScene = scene.copy(images = listOf(durableImage))

        try {
            assertTrue(source.isFile)
            assertNotEquals(source.absolutePath, durableImage.sourcePath)
            codec.releaseSceneSources(scene, durableScene)
            assertFalse(source.exists())
            assertArrayEquals(byteArrayOf(41, 42, 43), ImageSourceReader.read(durableImage))
        } finally {
            codec.release()
        }
    }

    /** Version 1 private scenes contain inline payloads followed by fixed image metadata. */
    private fun customScene(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { data ->
            data.write("PRFA".toByteArray(Charsets.US_ASCII))
            data.writeIntLe(1)
            data.writeText("legacy")
            data.writeLong(0L)
            data.writeIntLe(1)
            data.writeText("image")
            data.writeText("test.png")
            data.writeText("image/png")
            data.writeIntLe(bytes.size)
            data.write(bytes)
            data.writeIntLe(1)
            data.writeIntLe(1)
            // Center, display size, color adjustment, rotation, and scale.
            listOf(0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f, 1f).forEach { value ->
                data.writeIntLe(value.toRawBits())
            }
            data.writeBoolean(false)
            data.writeBoolean(false)
            data.writeIntLe(0)
        }
        return output.toByteArray()
    }

    private fun DataOutputStream.writeIntLe(value: Int) = writeInt(Integer.reverseBytes(value))

    private fun DataOutputStream.writeText(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeIntLe(bytes.size)
        write(bytes)
    }

    private fun image() = SceneImage(
        id = "image",
        name = "test.png",
        mimeType = "image/png",
        intrinsicWidth = 1,
        intrinsicHeight = 1,
        center = Offset.Zero,
        displaySize = Size2D(1f, 1f),
    )
}

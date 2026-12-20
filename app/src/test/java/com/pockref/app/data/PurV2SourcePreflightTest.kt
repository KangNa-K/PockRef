package com.pockref.app.data

import androidx.compose.ui.geometry.Offset
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PurV2SourcePreflightTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun malformedFileSourceFailsBeforeResolvingOrWriting() {
        val source = temporary.newFile().apply { writeBytes(ByteArray(16)) }
        val workDir = temporary.newFolder()
        val output = ByteArrayOutputStream()
        val writer = PurV2SceneWriter(workDir) { error("Preflight must use the explicit source") }
        val image = image().copy(
            imageBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47),
            sourcePath = source.absolutePath,
            sourceLength = source.length(),
        )

        assertThrows(IllegalArgumentException::class.java) {
            writer.write(PockRefScene(images = listOf(image)), output)
        }
        assertEquals(0, output.size())
        assertEquals(0, workDir.listFiles()!!.size)
    }

    @Test
    fun invalidFileRangeFailsBeforeResolvingOrWriting() {
        val source = temporary.newFile().apply { writeBytes(ByteArray(16)) }
        val workDir = temporary.newFolder()
        val output = ByteArrayOutputStream()
        val writer = PurV2SceneWriter(workDir) { error("Preflight must use the explicit range") }
        val image = image().copy(
            imageBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47),
            sourcePath = source.absolutePath,
            sourceOffset = 8,
            sourceLength = 16,
        )

        assertThrows(IOException::class.java) {
            writer.write(PockRefScene(images = listOf(image)), output)
        }
        assertEquals(0, output.size())
        assertEquals(0, workDir.listFiles()!!.size)
    }

    @Test
    fun offsetOnlyLegacyImagesArePreflightedThroughTheResolver() {
        val workDir = temporary.newFolder()
        val output = ByteArrayOutputStream()
        var resolutions = 0
        val writer = PurV2SceneWriter(workDir) {
            resolutions++
            ByteArray(16)
        }
        val image = image().copy(imageByteOffset = 10, imageByteLength = 16)

        assertThrows(IllegalArgumentException::class.java) {
            writer.write(PockRefScene(images = listOf(image)), output)
        }
        assertEquals(1, resolutions)
        assertEquals(0, output.size())
        assertEquals(0, workDir.listFiles()!!.size)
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

package com.pockref.app.ui

import androidx.compose.ui.geometry.Offset
import com.pockref.app.data.ImageSourceReader
import com.pockref.app.model.PockRefUiState
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageSourceIdentityTest {
    @Test
    fun posterizeKeysTrackAuthoritativeFilePathRangeAndHash() {
        val original = image().copy(
            imageBytes = byteArrayOf(99),
            sourcePath = "/sources/original",
            sourceOffset = 2,
            sourceLength = 3,
            sourceHash = "first",
        )
        val token = posterizeSourceToken(original)

        assertEquals("${ImageSourceReader.identity(original)}:1x1", token)
        sourceChanges(original).forEach { changed ->
            assertNotEquals(token, posterizeSourceToken(changed))
        }
        assertEquals(token, posterizeSourceToken(original.copy(imageBytes = byteArrayOf(42))))
    }

    @Test
    fun equalSizeInlineReplacementsInvalidatePosterizeAndPreserveCompleteDiffs() {
        val original = image().copy(imageBytes = byteArrayOf(1, 2))
        val changed = original.copy(imageBytes = byteArrayOf(3, 4), center = Offset(10f, 20f))

        assertNotEquals(posterizeSourceToken(original), posterizeSourceToken(changed))
        assertReplaced(original, changed)
    }

    @Test
    fun fileSourceChangesDuringMovementPreserveCompleteImages() {
        val original = image().copy(
            sourcePath = "/sources/original",
            sourceOffset = 2,
            sourceLength = 3,
            sourceHash = "first",
        )

        sourceChanges(original).forEach { changed ->
            assertReplaced(original, changed.copy(center = Offset(10f, 20f)))
        }
    }

    @Test
    fun movementWithTheSameSourceKeepsTheFieldLevelDiff() {
        val original = image().copy(sourcePath = "/sources/original", sourceLength = 3)
        val changed = original.copy(center = Offset(10f, 20f))
        val before = PockRefUiState(images = listOf(original))

        assertTrue(computeSceneDiff(before, before.copy(images = listOf(changed))) is SceneDiff.UpdateImage)
    }

    private fun sourceChanges(image: SceneImage) = listOf(
        image.copy(sourcePath = "/sources/replacement"),
        image.copy(sourceOffset = image.sourceOffset + 1),
        image.copy(sourceLength = image.sourceLength + 1),
        image.copy(sourceHash = "second"),
    )

    private fun assertReplaced(original: SceneImage, changed: SceneImage) {
        val before = PockRefUiState(images = listOf(original))
        val diff = computeSceneDiff(before, before.copy(images = listOf(changed)))
        assertTrue(diff is SceneDiff.ReplaceImages)
        diff as SceneDiff.ReplaceImages
        assertEquals(listOf(original), diff.oldImages)
        assertEquals(listOf(changed), diff.newImages)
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

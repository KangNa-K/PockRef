package com.pockref.app.ui

import android.view.KeyEvent.*
import androidx.compose.ui.geometry.Offset
import com.pockref.app.model.PockRefUiState
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import org.junit.Assert.*
import org.junit.Test

class CanvasShortcutsTest {
    private val board = PockRefUiState(
        images = listOf("a", "b", "c").map { id ->
            SceneImage(id = id, name = id, mimeType = "image/png", intrinsicWidth = 100,
                intrinsicHeight = 100, center = Offset.Zero, displaySize = Size2D(100f, 100f))
        },
        groups = listOf(SceneGroup(id = "g", name = "Group", imageIds = listOf("a", "b"))),
    )

    @Test fun shortcutTableHasUniqueBindingsAndExactModifiers() {
        for (key in CanvasShortcut.entries) assertEquals(key, CanvasShortcut.match(key.code, key.modifiers))
        assertNull(CanvasShortcut.match(KEYCODE_D, META_ALT_ON))
        assertEquals(CanvasShortcut.ZOOM_IN, CanvasShortcut.match(KEYCODE_EQUALS, META_CTRL_ON or META_SHIFT_ON))
        assertEquals(CanvasShortcut.ZOOM_IN, CanvasShortcut.match(KEYCODE_NUMPAD_ADD, META_CTRL_ON))
    }

    @Test fun selectAllAndNavigationStayWithinEditedGroup() {
        val state = board.copy(editingGroupId = "g").selectAllCanvasImages()
        assertEquals(setOf("a", "b"), state.selectedImageIds)
        assertTrue(state.selectedGroupIds.isEmpty())
        assertEquals("a", state.adjacentImageId(true))
        assertEquals("b", state.copy(selectedImageId = "a").adjacentImageId(false))
        assertEquals(setOf("g"), board.selectAllCanvasImages().selectedGroupIds)
    }

    @Test fun protectedSelectionsAndDialogsBlockDelete() {
        val locked = board.copy(images = board.images.map { it.copy(locked = it.id == "b") })
        assertFalse(locked.selectAllCanvasImages().allowsShortcut(CanvasShortcut.DELETE))
        assertFalse(board.copy(showSaveSceneNameDialog = true).allowsShortcut(CanvasShortcut.DELETE))
        assertFalse(board.copy(globalImageLock = true).allowsShortcut(CanvasShortcut.ALL))
        assertFalse(board.copy(lockCanvasFrozen = true).allowsShortcut(CanvasShortcut.ZOOM_IN))
        assertFalse(board.allowsShortcut(CanvasShortcut.OPEN))
    }

    @Test fun markupAndCropUseTheirOwnCommands() {
        val markup = board.copy(markupModeActive = true)
        assertEquals(PockRefAction.DeleteSelectedMarkup, CanvasShortcut.DELETE.resolve(markup))
        assertFalse(markup.allowsShortcut(CanvasShortcut.PACK))
        val crop = board.copy(cropImageId = "c")
        assertEquals(PockRefAction.CancelCrop, CanvasShortcut.CLEAR.resolve(crop))
        assertFalse(crop.allowsShortcut(CanvasShortcut.DELETE))
    }

    @Test fun homeAllowsPasteAndAnEmptiedSavedBoardCanStillSaveOrUndo() {
        val home = PockRefUiState()
        assertTrue(home.allowsShortcut(CanvasShortcut.PASTE))
        assertFalse(home.allowsShortcut(CanvasShortcut.SAVE))
        assertFalse(home.allowsShortcut(CanvasShortcut.UNDO))

        val emptiedBoard = home.copy(canDirectSave = true, hasUnsavedChanges = true)
        assertTrue(emptiedBoard.allowsShortcut(CanvasShortcut.SAVE))
        assertTrue(emptiedBoard.allowsShortcut(CanvasShortcut.UNDO))
        assertFalse(emptiedBoard.copy(showUnsavedChangesDialog = true).allowsShortcut(CanvasShortcut.OPEN))
    }
}

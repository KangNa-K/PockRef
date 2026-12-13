package com.pockref.app.ui

import com.pockref.app.model.PockRefUiState
import org.junit.Assert.*
import org.junit.Test

class KeyWeaveActionsTest {
    private val board = PockRefUiState(blankCanvasOpen = true, canvasScale = 2f)
    private val actions = mutableListOf<PockRefAction>()

    @Test fun exactWhitelistRejectsOtherNames() {
        assertEquals(40, keyWeaveShortcuts.size)
        assertEquals(CanvasShortcut.entries.toSet(), keyWeaveShortcuts.values.toSet())
        assertEquals("unknown_action", board.dispatchKeyWeave("DELETE", actions::add))
        assertTrue(actions.isEmpty())
    }

    @Test fun zoomReadsCurrentScaleAndRespectsFreeze() {
        assertNull(board.copy(globalImageLock = true).dispatchKeyWeave("canvas.zoom.in", actions::add))
        assertEquals("restricted", board.copy(lockCanvasFrozen = true).dispatchKeyWeave("canvas.zoom.in", actions::add))
        assertEquals(listOf(PockRefAction.SetCanvasZoom(2.4f)), actions)
    }

    @Test fun cropAndMarkupUseTheirOwnCommands() {
        val crop = board.copy(cropImageId = "a")
        assertEquals("restricted", crop.dispatchKeyWeave("edit.delete", actions::add))
        assertNull(crop.dispatchKeyWeave("selection.deselect", actions::add))
        val markup = board.copy(markupModeActive = true, selectedMarkupId = "m")
        assertNull(markup.dispatchKeyWeave("edit.delete", actions::add))
        assertEquals(listOf(PockRefAction.CancelCrop, PockRefAction.DeleteSelectedMarkup), actions)
    }

    @Test fun rejectsUnavailableCommandsBeforeDispatch() {
        for (id in listOf("file.save", "file.open", "file.import", "file.export", "file.exportImages",
            "edit.paste", "window.help", "window.settings")) {
            assertEquals("requires_main_window", board.dispatchKeyWeave(id, actions::add))
        }
        assertEquals("no_selection", board.dispatchKeyWeave("edit.delete", actions::add))
        assertEquals("nothing_to_undo", board.dispatchKeyWeave("edit.undo", actions::add))
        assertEquals("restricted", board.copy(isBusy = true).dispatchKeyWeave("canvas.fit", actions::add))
        assertTrue(actions.isEmpty())
        assertNull(board.copy(canDirectSave = true).dispatchKeyWeave("file.save", actions::add))
        assertEquals(listOf(PockRefAction.RequestSaveScene), actions)
    }
}

package com.pockref.app.ui

import com.pockref.app.model.PockRefUiState
import com.pockref.app.model.groupContaining
import com.pockref.app.model.isImageLocked
import com.pockref.app.model.selectedGroups
import com.pockref.app.ui.CanvasShortcut.*

internal val keyWeaveShortcuts = mapOf(
    "edit.undo" to UNDO,
    "edit.redo" to REDO,
    "file.save" to SAVE,
    "file.import" to IMPORT,
    "edit.paste" to PASTE,
    "layout.pack" to PACK,
    "file.open" to OPEN,
    "file.export" to EXPORT,
    "file.exportImages" to EXPORT_IMAGES,
    "selection.all" to ALL,
    "selection.deselect" to CLEAR,
    "edit.duplicate" to DUPLICATE,
    "edit.delete" to DELETE,
    "selection.group" to GROUP,
    "selection.ungroup" to UNGROUP,
    "selection.lock" to LOCK,
    "canvas.lock" to CANVAS_LOCK,
    "canvas.focus" to FOCUS,
    "canvas.fit" to FIT,
    "image.previous" to PREVIOUS,
    "image.next" to NEXT,
    "canvas.zoom.in" to ZOOM_IN,
    "canvas.zoom.out" to ZOOM_OUT,
    "canvas.zoom.reset" to RESET_ZOOM,
    "image.gray" to GRAY,
    "image.flipH" to FLIP_H,
    "image.flipV" to FLIP_V,
    "image.reset" to RESET,
    "image.crop" to CROP,
    "image.markup" to DRAW,
    "image.front" to FRONT,
    "image.back" to BACK,
    "align.left" to LEFT,
    "align.right" to RIGHT,
    "align.top" to TOP,
    "align.bottom" to BOTTOM,
    "align.width" to WIDTH,
    "align.height" to HEIGHT,
    "window.settings" to SETTINGS,
    "window.help" to HELP,
)

// A null result acknowledges dispatch. File IO, decoding and rendering may finish later.
internal fun PockRefUiState.dispatchKeyWeave(id: String, dispatch: (PockRefAction) -> Unit): String? {
    val key = keyWeaveShortcuts[id] ?: return "unknown_action"
    // The overlay has no keyboard focus for clipboard reads, Activity dialogs or pickers.
    when (key) {
        OPEN, IMPORT, PASTE, EXPORT, EXPORT_IMAGES, HELP, SETTINGS -> return "requires_main_window"
        SAVE -> if (!canDirectSave) return "requires_main_window"
        else -> Unit
    }
    if (pendingSaveSceneLaunch || !allowsShortcut(key)) return "restricted"
    val action = key.resolve(this) ?: return "unsupported_action"
    if (requiresGroupFlattening && action.mutatesUnflattenedScene()) return "restricted"
    when (key) {
        UNDO -> if (!canUndo) return "nothing_to_undo"
        REDO -> if (!canRedo) return "nothing_to_redo"
        NEXT, PREVIOUS -> if (adjacentImageId(key == NEXT) == null) return "no_images"
        ALL, PACK -> if (images.isEmpty()) return "no_images"
        GROUP -> if (editingGroupId != null || selectedImageIds.any { groupContaining(it) != null }) {
            return "invalid_group"
        }
        UNGROUP -> if (selectedGroups.isEmpty()) return "invalid_group"
        CROP -> if (selectedImageIds.size != 1) return "select_one_image"
        LEFT, RIGHT, TOP, BOTTOM, WIDTH, HEIGHT -> if (selectedImageIds.size < 2) return "select_multiple"
        else -> Unit
    }
    when (key) {
        DELETE, DUPLICATE, GROUP, UNGROUP, LOCK, FOCUS, GRAY, FLIP_H, FLIP_V, RESET,
        CROP, FRONT, BACK, LEFT, RIGHT, TOP, BOTTOM, WIDTH, HEIGHT -> {
            if (markupModeActive) {
                if (selectedMarkupId == null && selectedMarkupIds.isEmpty()) return "no_selection"
            } else {
                if (selectedImageIds.isEmpty()) return "no_selection"
                if (key != LOCK && key != FOCUS && selectedImageIds.any { isImageLocked(it) }) {
                    return "locked"
                }
            }
        }
        else -> Unit
    }
    dispatch(action)
    return null
}

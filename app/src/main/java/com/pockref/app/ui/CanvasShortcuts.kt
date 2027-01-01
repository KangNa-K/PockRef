package com.pockref.app.ui

import android.view.KeyEvent
import android.view.KeyEvent.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pockref.app.model.AlignMode
import com.pockref.app.model.PockRefUiState
import com.pockref.app.model.isCanvasOpen

private const val CTRL = META_CTRL_ON
private const val ALT = META_ALT_ON
private const val SHIFT = META_SHIFT_ON

internal enum class CanvasShortcut(
    val label: String,
    val code: Int,
    val modifiers: Int = 0,
    val action: PockRefAction? = null,
) {
    HELP("快捷键", KEYCODE_F1),
    SETTINGS("设置", KEYCODE_U, CTRL, PockRefAction.SetSettingsSheetOpen(true)),
    OPEN("首页打开图板", KEYCODE_L, CTRL),
    IMPORT("导入图片", KEYCODE_I, CTRL),
    PASTE("粘贴图片", KEYCODE_V, CTRL, PockRefAction.ImportFromClipboard),
    SAVE("保存图板", KEYCODE_S, CTRL, PockRefAction.RequestSaveScene),
    EXPORT("导出画布", KEYCODE_E, CTRL, PockRefAction.ExportCanvas),
    EXPORT_IMAGES("导出选中图片", KEYCODE_I, CTRL or SHIFT, PockRefAction.ExportSelected),
    UNDO("撤销", KEYCODE_Z, CTRL, PockRefAction.Undo),
    REDO("重做", KEYCODE_Z, CTRL or SHIFT, PockRefAction.Redo),
    ALL("全选", KEYCODE_A, CTRL, PockRefAction.SelectAllImages),
    CLEAR("取消选择或退出组", KEYCODE_ESCAPE, action = PockRefAction.Deselect),
    DUPLICATE("创建副本", KEYCODE_D, CTRL, PockRefAction.DuplicateSelected),
    DELETE("删除选中项", KEYCODE_FORWARD_DEL, action = PockRefAction.DeleteSelected),
    GROUP("编组", KEYCODE_G, CTRL, PockRefAction.CreateGroup),
    UNGROUP("解散组", KEYCODE_G, CTRL or SHIFT, PockRefAction.UngroupSelected),
    LOCK("锁定或解锁选中项", KEYCODE_L, ALT, PockRefAction.ToggleLockSelected),
    CANVAS_LOCK("全局锁定或解锁", KEYCODE_R, CTRL, PockRefAction.ToggleGlobalImageLock),
    FOCUS("聚焦选区", KEYCODE_SPACE, action = PockRefAction.FocusSelection),
    FIT("显示整个图板", KEYCODE_SPACE, CTRL, PockRefAction.FitToScreen),
    PREVIOUS("上一张", KEYCODE_DPAD_LEFT, action = PockRefAction.FocusAdjacent(false)),
    NEXT("下一张", KEYCODE_DPAD_RIGHT, action = PockRefAction.FocusAdjacent(true)),
    ZOOM_IN("放大画布", KEYCODE_PLUS, CTRL),
    ZOOM_OUT("缩小画布", KEYCODE_MINUS, CTRL),
    RESET_ZOOM("缩放至 100%", KEYCODE_0, CTRL, PockRefAction.SetCanvasZoom(1f)),
    GRAY("灰度", KEYCODE_G, ALT, PockRefAction.ConvertToGrayscale),
    FLIP_H("水平镜像", KEYCODE_H, ALT or SHIFT, PockRefAction.FlipHorizontal),
    FLIP_V("垂直镜像", KEYCODE_V, ALT or SHIFT, PockRefAction.FlipVertical),
    RESET("复原变换", KEYCODE_T, CTRL or SHIFT, PockRefAction.ResetTransform),
    CROP("裁切图片", KEYCODE_C, CTRL or ALT or SHIFT, PockRefAction.EnterCropMode),
    DRAW("进入标注", KEYCODE_D, CTRL or SHIFT, PockRefAction.SetMarkupModeActive(true)),
    FRONT("置顶", KEYCODE_DPAD_UP, action = PockRefAction.BringToFront),
    BACK("置底", KEYCODE_DPAD_DOWN, action = PockRefAction.SendToBack),
    PACK("一键排版", KEYCODE_P, CTRL, PockRefAction.ExecuteAutoLayout),
    LEFT("左对齐", KEYCODE_DPAD_LEFT, CTRL, PockRefAction.BatchAlign(AlignMode.ALIGN_LEFT)),
    RIGHT("右对齐", KEYCODE_DPAD_RIGHT, CTRL, PockRefAction.BatchAlign(AlignMode.ALIGN_RIGHT)),
    TOP("顶部对齐", KEYCODE_DPAD_UP, CTRL, PockRefAction.BatchAlign(AlignMode.ALIGN_TOP)),
    BOTTOM("底部对齐", KEYCODE_DPAD_DOWN, CTRL, PockRefAction.BatchAlign(AlignMode.ALIGN_BOTTOM)),
    WIDTH("等宽排列", KEYCODE_DPAD_RIGHT, CTRL or ALT, PockRefAction.BatchAlign(AlignMode.ALIGN_WIDTH)),
    HEIGHT("等高排列", KEYCODE_DPAD_LEFT, CTRL or ALT, PockRefAction.BatchAlign(AlignMode.ALIGN_HEIGHT));

    val keys: String get() = buildString {
        if (modifiers and CTRL != 0) append("Ctrl+")
        if (modifiers and ALT != 0) append("Alt+")
        if (modifiers and SHIFT != 0) append("Shift+")
        append(when (code) {
            KEYCODE_DPAD_LEFT -> "←"
            KEYCODE_DPAD_RIGHT -> "→"
            KEYCODE_DPAD_UP -> "↑"
            KEYCODE_DPAD_DOWN -> "↓"
            KEYCODE_FORWARD_DEL -> "Del"
            KEYCODE_ESCAPE -> "Esc"
            KEYCODE_SPACE -> "空格"
            KEYCODE_PLUS -> "+"
            KEYCODE_MINUS -> "−"
            else -> KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
        })
    }

    companion object {
        fun match(code: Int, modifiers: Int): CanvasShortcut? {
            if (modifiers == CTRL || modifiers == (CTRL or SHIFT)) {
                if (code == KEYCODE_EQUALS || code == KEYCODE_PLUS) return ZOOM_IN
            }
            val key = when (code) {
                KEYCODE_NUMPAD_ADD -> KEYCODE_PLUS
                KEYCODE_NUMPAD_SUBTRACT -> KEYCODE_MINUS
                KEYCODE_NUMPAD_0 -> KEYCODE_0
                KEYCODE_DEL -> KEYCODE_FORWARD_DEL
                else -> code
            }
            return entries.firstOrNull { it.code == key && it.modifiers == modifiers }
        }
    }
}

internal fun PockRefUiState.allowsShortcut(key: CanvasShortcut): Boolean {
    if (model3DEdit != null) return false
    if (isBusy || isSaving || practiceState != null || practiceConfigSheetOpen || settingsSheetOpen ||
        importSourceMenuOpen || showBackgroundPicker || showExportDialog || showExportCanvasDialog ||
        showUnsavedChangesDialog || showSaveSceneNameDialog || renameDialogValue != null ||
        pendingMarkupTextPosition != null || showBatchOptimizeConfirm || recentMultiSelectMode ||
        transientDragImageIds.isNotEmpty() || boxSelectRect != null
    ) return false
    if (draftMarkupStroke != null) return false
    if (key == CanvasShortcut.HELP) return true
    if (!isCanvasOpen) return when (key) {
        CanvasShortcut.OPEN, CanvasShortcut.IMPORT, CanvasShortcut.PASTE -> true
        CanvasShortcut.SAVE, CanvasShortcut.UNDO, CanvasShortcut.REDO -> canDirectSave
        else -> false
    }
    if (key == CanvasShortcut.OPEN || lockCanvasFrozen) return false
    if (cropImageId != null) return key == CanvasShortcut.CLEAR
    if (markupModeActive) return when (key) {
        CanvasShortcut.UNDO, CanvasShortcut.REDO, CanvasShortcut.DELETE, CanvasShortcut.DUPLICATE -> true
        else -> false
    }
    if (globalImageLock) return when (key) {
        CanvasShortcut.CANVAS_LOCK, CanvasShortcut.FIT, CanvasShortcut.ZOOM_IN,
        CanvasShortcut.ZOOM_OUT, CanvasShortcut.RESET_ZOOM -> true
        else -> false
    }
    when (key) {
        CanvasShortcut.DELETE, CanvasShortcut.GRAY, CanvasShortcut.CROP, CanvasShortcut.RESET,
        CanvasShortcut.FRONT, CanvasShortcut.BACK -> {
            if (images.any { it.locked && it.id in selectedImageIds } ||
                groups.any { it.positionLocked && it.id in selectedGroupIds }
            ) return false
        }
        else -> Unit
    }
    return true
}

internal fun CanvasShortcut.resolve(state: PockRefUiState): PockRefAction? = when (this) {
    CanvasShortcut.ZOOM_IN -> PockRefAction.SetCanvasZoom(state.canvasScale * 1.2f)
    CanvasShortcut.ZOOM_OUT -> PockRefAction.SetCanvasZoom(state.canvasScale / 1.2f)
    CanvasShortcut.DELETE -> if (state.markupModeActive) PockRefAction.DeleteSelectedMarkup else action
    CanvasShortcut.DUPLICATE -> if (state.markupModeActive) PockRefAction.DuplicateSelectedMarkup else action
    CanvasShortcut.CLEAR -> when {
        state.cropImageId != null -> PockRefAction.CancelCrop
        state.boxSelectMode -> PockRefAction.ExitBoxSelectMode
        else -> action
    }
    else -> action
}

@Composable
internal fun ShortcutDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("键盘快捷键") },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text("主窗口支持以下快捷键。使用悬浮窗时，可在 KeyWeave 的 PockRef 软件预设中开启「悬浮窗联动」，用映射按键控制画布。建议将 Tab 映射为「切换极简模式」，也可轻点悬浮窗顶部横条切换。") }
                items(CanvasShortcut.entries) { shortcut ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(shortcut.label, Modifier.weight(1f))
                        Text(shortcut.keys, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

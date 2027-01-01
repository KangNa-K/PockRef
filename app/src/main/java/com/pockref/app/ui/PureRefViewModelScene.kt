package com.pockref.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import com.pockref.app.data.ImageOptimizer
import com.pockref.app.data.ImageTileKey
import com.pockref.app.data.ImageTilePlanner
import com.pockref.app.data.ImageTileRequest
import com.pockref.app.data.decodeOriginalImage
import com.pockref.app.data.sceneImageFromOriginalImport
import com.pockref.app.core.CoreSourceRef
import com.pockref.app.model.GLB_MIME_TYPE
import com.pockref.app.model.Model3D
import com.pockref.app.model.Model3DEditSession
import com.pockref.app.model.Model3DView
import com.pockref.app.model.isGlbDocument
import com.pockref.app.model.isImageLocked
import com.pockref.app.model.model3DEditId
import com.pockref.app.model3d.Model3DRenderer
import com.pockref.app.model.CanvasMarkupStroke
import com.pockref.app.model.CanvasMarkupText
import com.pockref.app.model.CropAspect
import com.pockref.app.model.CropRect
import com.pockref.app.model.ExportFormat
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneImage
import com.pockref.app.model.SceneNaming
import com.pockref.app.model.Size2D
import com.pockref.app.model.hasSceneContent
import com.pockref.app.model.toScene
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.update

class PockRefViewModelScene(private val mainVm: PockRefViewModel) {
    private data class SceneToOpen(val uri: Uri, val dropRecentOnFailure: Boolean)

    private var sceneToOpenAfterConfirmation: SceneToOpen? = null
    private val optimizationBackupLifecycle = OptimizationBackupLifecycle(
        mainVm.getApplication<Application>().cacheDir,
    )
    private val optimizationRunLock = Any()
    private var optimizationRunGeneration = 0L
    private var pendingOptimizationBackup: OptimizationBackupLifecycle.PendingBackup? = null
    private var optimizationCompletionJob: Job? = null
    private var optimizationUndoInProgress = false

    private val supportedImageMimes = setOf(
        "image/jpeg", "image/png", "image/webp", "image/gif",
    )
    private val supportedExtensions = setOf("jpg", "jpeg", "png", "webp", "gif")

    /**
     * Compute a placement origin for new images that avoids
     * overlapping with existing images. Returns the top-left
     * corner (in scene coordinates) where new images should
     * start being placed. Uses the AABB of existing images
     * and places new content below them with a gap.
     */
    private fun computePlacementOrigin(existingImages: List<SceneImage>, gap: Float = 8f): Offset {
        if (existingImages.isEmpty()) return Offset.Zero
        val bounds = imagesBounds(existingImages) ?: return Offset.Zero
        // Place new images below the existing images' bounding box.
        return Offset(bounds.left, bounds.bottom + gap)
    }

    /**
     * V_NOW (2026-06-12 "剪贴板多张导入" extension): inner
     * helper that iterates every [ClipData.Item] in the
     * clipboard and decodes it as an image. Returns the
     * successfully-decoded [SceneImage]s plus a per-item
     * failure count. Must be called from
     * [Dispatchers.IO] (the [importFromClipboard] caller
     * is already inside a `withContext(Dispatchers.IO)`
     * block).
     *
     * Per-item failure modes (no URI, unsupported scheme,
     * empty bytes, decode error, etc.) are caught and
     * counted in [ClipboardImportResult.failedCount] —
     * a single bad item never aborts the rest of the
     * batch. The caller surfaces a partial-success
     * snackbar when [ClipboardImportResult.failedCount]
     * is non-zero.
     *
     * Items that aren't images (text clips, URL labels,
     * etc.) are silently skipped — the previous
     * single-item code only checked `description.mimeType`
     * for the whole clip; for multi-item clips we check
     * each item's MIME individually.
     */
    private fun importAllFromClipboard(): ClipboardImportResult {
        val app = mainVm.getApplication<Application>()
        val clipboard = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as? android.content.ClipboardManager
            ?: return ClipboardImportResult(emptyList(), 0)
        val clip = clipboard.primaryClip ?: return ClipboardImportResult(emptyList(), 0)
        if (clip.itemCount == 0) return ClipboardImportResult(emptyList(), 0)
        val existingImages = mainVm._uiState.value.images
        val existingCount = existingImages.size
        val imageSpacing = 8f
        val placementOrigin = computePlacementOrigin(existingImages, imageSpacing)

        val imported = mutableListOf<SceneImage>()
        var failedCount = 0
        // V_NOW (2026-06-12 "剪贴板多张导入" extension):
        // cascadeOrigin tracks the placement Y for the
        // next image — each new image drops below the
        // previous one with [imageSpacing] of breathing
        // room. Stacking starts at [placementOrigin]
        // (below the existing canvas) so the new images
        // never overlap the user's existing layout.
        var cascadeY = placementOrigin.y
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            // Try to get the URI from the item — Android
            // stores clipboard image data in (a) a
            // content URI via item.getUri(), (b) an
            // inline URI on API 31+, or (c) as a text
            // representation that happens to be a URI
            // string. The coerceToText fallback catches
            // case (c) and the very rare "browser copied
            // an image address as text" case.
            val uri = item.uri
                ?: try {
                    (item.coerceToText(app)?.toString()?.trim() ?: "").toUri()
                } catch (_: Exception) { null }
            if (uri == null) {
                failedCount++
                continue
            }
            val scheme = uri.scheme
            if (scheme !in listOf("content", "file", "android.resource")) {
                failedCount++
                continue
            }
            // Per-item try/catch so a single bad URI
            // doesn't abort the whole batch (e.g. one
            // content URI's provider has been revoked
            // while the rest are still readable).
            val decoded = try {
                decodeClipboardItem(uri)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w(
                    "PockRefClipboard",
                    "importAll: ${e.javaClass.simpleName} for $uri: ${e.message}",
                )
                null
            }
            if (decoded == null) {
                failedCount++
                continue
            }
            val imgIndex = imported.size
            val baseWidth = decoded.width.toFloat().coerceAtMost(720f)
            val scale = baseWidth / decoded.width.toFloat()
            val baseHeight = decoded.height * scale
            imported.add(
                SceneImage(
                    name = "剪贴板图片_${existingCount + imgIndex + 1}",
                    mimeType = decoded.mimeType,
                    imageBytes = decoded.bytes,
                    intrinsicWidth = decoded.width,
                    intrinsicHeight = decoded.height,
                    center = Offset(
                        placementOrigin.x + baseWidth / 2f,
                        cascadeY + baseHeight / 2f,
                    ),
                    displaySize = Size2D(baseWidth, baseHeight),
                    zIndex = existingCount + imgIndex,
                )
            )
            // Advance the cascade for the next image.
            cascadeY += baseHeight + imageSpacing
        }
        return ClipboardImportResult(imported.map(mainVm.coreCoordinator.runtime::compactImage), failedCount)
    }

    /**
     * Decode a single clipboard item's URI into
     * (bytes, mimeType, width, height). Returns null
     * on any decode failure (open fails, image bounds
     * are invalid, etc.). Caller decides
     * what to do with nulls.
     */
    private fun decodeClipboardItem(uri: Uri): ClipboardDecodedImage? {
        val rawBytes = mainVm.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return null
        if (rawBytes.isEmpty()) return null
        var mime = mainVm.contentResolver.getType(uri)
        if (mime == null) {
            val uriStr = uri.toString()
            mime = when {
                uriStr.endsWith(".png", ignoreCase = true) -> "image/png"
                uriStr.endsWith(".webp", ignoreCase = true) -> "image/webp"
                else -> "image/jpeg"
            }
        }
        val result = decodeOriginalImage(rawBytes, mime)
            ?: return null
        return ClipboardDecodedImage(
            bytes = result.bytes,
            mimeType = result.mimeType,
            width = result.width,
            height = result.height,
        )
    }

    /**
     * V_NOW (2026-06-12 "剪贴板多张导入" extension): a
     * single decoded clipboard image. Internal DTO so
     * [importAllFromClipboard] and [decodeClipboardItem]
     * can communicate without dragging Kotlin's stdlib
     * tuple types into the public surface.
     */
    private data class ClipboardDecodedImage(
        val bytes: ByteArray,
        val mimeType: String,
        val width: Int,
        val height: Int,
    )

    /**
     * V_NOW (2026-06-12 "剪贴板多张导入" extension):
     * the result of a multi-item clipboard import.
     * [imported] is the list of successfully-decoded
     * [SceneImage]s; [failedCount] is the number of
     * items that were skipped (no URI, bad scheme,
     * decode failure, etc.). The caller turns
     * [failedCount] into a partial-success snackbar.
     */
    private data class ClipboardImportResult(
        val imported: List<SceneImage>,
        val failedCount: Int,
    )

    fun dropImages(uris: List<Uri>, dragPermission: android.view.DragAndDropPermissions? = null, positionInWindow: Offset? = null) {
        if (uris.isEmpty() || mainVm._uiState.value.model3DEditId != null) {
            dragPermission?.release()
            return
        }
        val dropState = mainVm._uiState.value
        val operationToken = mainVm.beginSceneOperation()
        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            var modelFailure: Throwable? = null
            val imported = try {
                withContext(Dispatchers.IO) {
                    val filtered = uris.filter { uri ->
                        val mime = mainVm.contentResolver.getType(uri) ?: ""
                        val name = mainVm.queryDisplayNameSync(uri) ?: uri.lastPathSegment.orEmpty()
                        val ext = name.substringAfterLast('.', "").lowercase()
                        isGlbDocument(name, mime) || mime in supportedImageMimes || ext in supportedExtensions
                    }
                    if (filtered.isEmpty()) return@withContext emptyList<SceneImage>()

                    val existingImages = mainVm._uiState.value.images
                    val existingCount = existingImages.size
                    filtered.mapIndexedNotNull { index, uri ->
                        val displayName = mainVm.queryDisplayNameSync(uri) ?: uri.lastPathSegment
                        val originalMime = mainVm.contentResolver.getType(uri) ?: "application/octet-stream"
                        if (isGlbDocument(displayName, originalMime)) {
                            return@mapIndexedNotNull try {
                                importModel(uri, displayName, existingCount + index)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                modelFailure = error
                                null
                            } catch (error: LinkageError) {
                                modelFailure = IOException("设备无法加载 3D 渲染组件", error)
                                null
                            }
                        }
                        val rawBytes = mainVm.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: return@mapIndexedNotNull null
                        val importedImage = decodeOriginalImage(rawBytes, originalMime)
                            ?: return@mapIndexedNotNull null
                        val columnWidth = importedImage.width.toFloat().coerceAtMost(720f)
                        val totalIndex = existingCount + index

                        sceneImageFromOriginalImport(
                            name = displayName ?: "image_${totalIndex + 1}",
                            imported = importedImage,
                            center = Offset.Zero,
                            zIndex = totalIndex,
                            displayWidth = columnWidth,
                        )
                    }.map(mainVm.coreCoordinator.runtime::compactImage)
                        .let { layoutDroppedImages(it, dropState, positionInWindow) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                dragPermission?.release()
                throw e
            } catch (error: Throwable) {
                dragPermission?.release()
                if (!mainVm.isSceneOperationActive(operationToken)) return@launch
                mainVm.reportError("拖拽导入图片失败: ${error.message ?: error.javaClass.simpleName}", error)
                mainVm.setBusy(false)
                return@launch
            }

            dragPermission?.release()

            if (!mainVm.isSceneOperationActive(operationToken)) return@launch

            modelFailure?.let { mainVm.reportError("导入 3D 模型失败：${it.message.orEmpty()}", it) }
            if (imported.isEmpty()) {
                if (modelFailure == null) mainVm.reportError("没有可导入的图片或 3D 模型")
                mainVm.setBusy(false)
                return@launch
            }
            mainVm.recordUndoState()
            val hasOpenPur = mainVm.currentSceneUri != null && mainVm.isImportedPurFile
            if (!hasOpenPur) {
                mainVm.untitledCounter++
                // Use the project's [SceneNaming] convention so the
                // stored name never carries the unsaved marker and
                // matches whatever the rest of the app produces for
                // first-time scene names ("Untitled N", not
                // "untitled_N").
                val newName = SceneNaming.nextUntitled(mainVm.untitledCounter)
                mainVm._uiState.update { state ->
                    val merged = state.mergeImportedImages(imported)
                    state.copy(
                        sceneName = newName,
                        blankCanvasOpen = false,
                        images = merged.images,
                        groups = merged.groups,
                        selectedGroupIds = emptySet(),
                        editingGroupId = merged.editingGroupId,
                        selectedImageId = imported.lastOrNull()?.id ?: state.selectedImageId,
                        selectedImageIds = imported.mapTo(linkedSetOf()) { it.id },
                        isDragOver = false,
                    ).normalizeSelection().syncHistoryFlags(mainVm.undoStackSize, mainVm.redoStackSize)
                }
            } else {
                mainVm._uiState.update { state ->
                    val merged = state.mergeImportedImages(imported)
                    state.copy(
                        blankCanvasOpen = false,
                        images = merged.images,
                        groups = merged.groups,
                        selectedGroupIds = emptySet(),
                        editingGroupId = merged.editingGroupId,
                        selectedImageId = imported.lastOrNull()?.id ?: state.selectedImageId,
                        selectedImageIds = imported.mapTo(linkedSetOf()) { it.id },
                        isDragOver = false,
                    ).normalizeSelection().syncHistoryFlags(mainVm.undoStackSize, mainVm.redoStackSize)
                }
            }
            mainVm.notifyContentChanged()
            // Preserve release-point placement and the user's current view.
            mainVm.setBusy(false)
        }
    }

    private fun calculateSampleSize(width: Int, height: Int, reqW: Int, reqH: Int): Int {
        var sampleSize = 1
        val halfW = width / 2
        val halfH = height / 2
        // V_NOW (2026-06-08 user feedback "导出图不清晰 /
        // 没有原图画质"): the original loop aimed for
        // source ≥ reqW (any smallest), which meant the
        // first-pass decode could be 2x larger than the
        // exact target. The exact resize stage then
        // downscaled 2x via Bitmap.createBitmap with
        // filter=false (nearest-neighbor), which is the
        // main reason the export looked "fuzzy / pixelated"
        // — nearest-neighbor drops pixels in blocks. We
        // now aim for source ≥ 2x reqW so the exact
        // resize can use bilinear (filter=true) at ≤0.5x
        // shrink, which is the sweet spot for preserving
        // detail. We also raise the cap from 8 to 16 so
        // huge source images (8K+) still get sampled down
        // enough that the exact resize doesn't blow the
        // heap on a 32MB ARGB_8888 intermediate.
        while (halfW / sampleSize >= reqW * 2 && halfH / sampleSize >= reqH * 2) {
            sampleSize *= 2
        }
        return sampleSize.coerceAtMost(16)
    }

    fun importImages(uris: List<Uri>, modelsOnly: Boolean = false) {
        if (uris.isEmpty() || mainVm._uiState.value.model3DEditId != null) return
        val operationToken = mainVm.beginSceneOperation()
        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            var modelFailure: Exception? = null
            val (imported, failedCount) = try {
                withContext(Dispatchers.IO) {
                    val existingImages = mainVm._uiState.value.images
                    val existingCount = existingImages.size
                    val imageSpacing = 8f
                    val placementOrigin = computePlacementOrigin(existingImages, imageSpacing)
                    var failures = 0
                    val images = uris.mapIndexedNotNull { index, uri ->
                        val displayName = mainVm.queryDisplayNameSync(uri)
                        val originalMime = mainVm.contentResolver.getType(uri) ?: "application/octet-stream"
                        if (modelsOnly || isGlbDocument(displayName ?: uri.lastPathSegment, originalMime)) {
                            return@mapIndexedNotNull try {
                                importModel(uri, displayName, existingCount + index).let { image ->
                                    image.copy(center = placementOrigin, initialCenter = placementOrigin)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                modelFailure = error
                                failures++
                                null
                            } catch (error: LinkageError) {
                                modelFailure = IOException("设备无法加载 3D 渲染组件", error)
                                failures++
                                null
                            }
                        }
                        val rawBytes = mainVm.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        if (rawBytes == null) {
                            failures++
                            Log.w("PockRefImport", "Cannot read image uri=$uri")
                            return@mapIndexedNotNull null
                        }
                        val result = decodeOriginalImage(rawBytes, originalMime)
                        if (result == null) {
                            failures++
                            val header = rawBytes.take(16).joinToString("") {
                                (it.toInt() and 0xff).toString(16).padStart(2, '0')
                            }
                            Log.w(
                                "PockRefImport",
                                "Cannot decode image name=${mainVm.queryDisplayName(uri)} " +
                                    "mime=$originalMime bytes=${rawBytes.size} header=$header",
                            )
                            return@mapIndexedNotNull null
                        }
                        val baseWidth = result.width.toFloat().coerceAtMost(720f)
                        val baseHeight = result.height.toFloat() * baseWidth / result.width.coerceAtLeast(1)
                        // Grid layout: 4 columns max, placed below
                        // existing images.
                        val maxColumns = 4
                        val col = index % maxColumns
                        val row = index / maxColumns
                        val centerX = placementOrigin.x + col * (baseWidth + imageSpacing) + baseWidth / 2f
                        val centerY = placementOrigin.y + row * (baseHeight + imageSpacing) + baseHeight / 2f
                        val importedImage = sceneImageFromOriginalImport(
                            name = displayName ?: "image_${existingCount + index + 1}",
                            imported = result,
                            center = Offset(centerX, centerY),
                            zIndex = existingCount + index,
                            displayWidth = baseWidth,
                        )
                        val preview = mainVm.imageDecoder.decodeThumbnail(importedImage)
                        if (preview == null) {
                            failures++
                            val header = rawBytes.take(16).joinToString("") {
                                (it.toInt() and 0xff).toString(16).padStart(2, '0')
                            }
                            Log.w(
                                "PockRefImport",
                                "Pixel decode failed name=${importedImage.name} " +
                                    "mime=$originalMime bytes=${rawBytes.size} header=$header",
                            )
                            return@mapIndexedNotNull null
                        }
                        preview.bitmap.recycle()
                        mainVm.coreCoordinator.runtime.compactImage(importedImage)
                    }
                    images to failures
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Throwable) {
                if (!mainVm.isSceneOperationActive(operationToken)) return@launch
                mainVm.reportError("导入图片失败: ${error.message ?: error.javaClass.simpleName}", error)
                mainVm.setBusy(false)
                return@launch
            }
            if (!mainVm.isSceneOperationActive(operationToken)) return@launch
            modelFailure?.let { mainVm.reportError("导入 3D 模型失败：${it.message.orEmpty()}", it) }
            if (imported.isEmpty()) {
                if (modelFailure == null) mainVm.reportError("没有可导入的图片，设备不支持其图片编码")
                mainVm.setBusy(false)
                return@launch
            }
            if (failedCount > 0 && modelFailure == null) {
                mainVm.reportError("已导入 ${imported.size} 张，另有 $failedCount 张因编码不受支持而跳过")
            }
            mainVm.recordUndoState()
            mainVm._uiState.update { state ->
                val newSelection = imported.mapTo(linkedSetOf()) { it.id }
                val merged = state.mergeImportedImages(imported)
                state.copy(
                    blankCanvasOpen = false,
                    images = merged.images,
                    groups = merged.groups,
                    selectedGroupIds = emptySet(),
                    editingGroupId = merged.editingGroupId,
                    selectedImageId = imported.lastOrNull()?.id ?: state.selectedImageId,
                    selectedImageIds = newSelection.ifEmpty { state.selectedImageIds },
                ).normalizeSelection().syncHistoryFlags(mainVm.undoStackSize, mainVm.redoStackSize)
            }
            mainVm.notifyContentChanged()
            if (mainVm._uiState.value.images.size == imported.size) {
                mainVm.batchController.executeAutoLayout()
            } else {
                mainVm.batchController.executeImportedAutoLayout(
                    imported.mapTo(linkedSetOf()) { it.id },
                )
            }
            mainVm.batchController.fitToScreen()
            mainVm.setBusy(false)
        }
    }

    private suspend fun importModel(uri: Uri, displayName: String?, zIndex: Int): SceneImage {
        val cache = mainVm.getApplication<Application>().cacheDir
        val staging = File.createTempFile("model-import-", ".glb", cache)
        try {
            val input = mainVm.contentResolver.openInputStream(uri) ?: error("无法读取 GLB 文件")
            val length = input.use { source ->
                staging.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(buffer)
                        if (count == -1) break
                        written += count
                        require(written <= 64L * 1024 * 1024) { "GLB 文件超过 64 MiB" }
                        output.write(buffer, 0, count)
                    }
                    written
                }
            }
            val source = CoreSourceRef(staging.absolutePath, length = length.toULong())
            val view = Model3DView()
            val preview = Model3DRenderer(source).use { renderer ->
                renderer.initialize()
                renderer.snapshot(view, 1024)
            }
            val name = displayName?.takeIf(String::isNotBlank)
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { isGlbDocument(it, null) }
                ?: "模型 ${zIndex + 1}.glb"
            return mainVm.coreCoordinator.runtime.compactImage(
                SceneImage(
                    name = name, mimeType = "image/png", imageBytes = preview,
                    intrinsicWidth = 1024, intrinsicHeight = 1024,
                    center = Offset.Zero, displaySize = Size2D(480f, 480f), zIndex = zIndex,
                    model3D = Model3D(source, view),
                ),
            )
        } finally {
            staging.delete()
        }
    }

    internal fun beginModel3DEdit(imageId: String, floatingWindow: Boolean) {
        mainVm._uiState.update { state ->
            val model = state.images.firstOrNull { it.id == imageId }?.model3D ?: return@update state
            val eligible = !state.isBusy && !state.isSaving && !state.markupModeActive &&
                state.cropImageId == null && state.practiceState == null &&
                state.model3DEditId == null && !state.isImageLocked(imageId) &&
                state.selectedImageIds.singleOrNull() == imageId && state.selectedGroupIds.isEmpty()
            if (!eligible) state else state.copy(
                model3DEdit = Model3DEditSession(imageId, floatingWindow, model.view),
                colorSample = null,
            )
        }
    }

    internal fun commitModel3DEdit(action: PockRefAction.CommitModel3DEdit) {
        val state = mainVm._uiState.value
        val original = state.images.firstOrNull { it.id == action.imageId } ?: return
        if (state.model3DEditId != action.imageId || original.model3D != action.original || state.isBusy) return
        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            try {
                val rendered = withContext(Dispatchers.IO) {
                    mainVm.coreCoordinator.runtime.compactImage(
                        original.copy(
                            imageBytes = action.preview, imageByteOffset = -1, imageByteLength = 0,
                            sourcePath = null, sourceOffset = 0, sourceLength = 0, sourceHash = null,
                            intrinsicWidth = 2048, intrinsicHeight = 2048,
                            model3D = action.original.copy(view = action.view),
                        ),
                    )
                }
                val current = mainVm._uiState.value
                if (current.model3DEditId != action.imageId || current.isImageLocked(action.imageId) ||
                    current.images.none { it === original }) return@launch
                mainVm.recordUndoState()
                mainVm._uiState.update {
                    it.copy(images = it.images.map { image -> if (image.id == rendered.id) rendered else image },
                        model3DEdit = null).syncHistoryFlags(mainVm.undoStackSize, mainVm.redoStackSize)
                }
                mainVm.notifyContentChanged()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mainVm.reportError("保存 3D 视角失败：${error.message.orEmpty()}", error)
                mainVm._uiState.update { it.copy(model3DEdit = null) }
            } finally {
                mainVm.setBusy(false)
            }
        }
    }

    /**
     * Import images from the system clipboard. Reads
     * [ClipboardManager] in an IO coroutine, decodes each
     * image's bytes, and adds one or more [SceneImage]s to
     * the scene. Supports the multi-item clipboard format
     * — when the user copies multiple images in some
     * gallery apps / browsers, the [ClipData] has
     * `itemCount > 1` and each item carries its own URI.
     *
     * Per-item failures are isolated: a single item that
     * can't be decoded / opened does NOT abort the rest
     * of the batch. The snackbar reports the per-item
     * failure count when the batch is partial-success.
     *
     * Surfaces errors via [PockRefViewModel.reportError].
     */
    fun importFromClipboard() {
        val operationToken = mainVm.beginSceneOperation()
        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            // V_NOW (2026-06-12 "剪贴板多张导入" extension):
            // result is a (imported, failedCount) pair so
            // partial successes can be reported in the
            // snackbar (e.g. "已导入 3 张剪贴板图片,2 张失败").
            val batchResult = try {
                withContext(Dispatchers.IO) {
                    importAllFromClipboard()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Throwable) {
                if (!mainVm.isSceneOperationActive(operationToken)) return@launch
                mainVm.reportError("从剪贴板导入失败: ${error.message ?: error.javaClass.simpleName}", error)
                mainVm.setBusy(false)
                return@launch
            }
            if (!mainVm.isSceneOperationActive(operationToken)) return@launch
            val imported = batchResult.imported
            val failedCount = batchResult.failedCount
            if (imported.isEmpty()) {
                mainVm.reportError("剪贴板中没有可用的图片", null)
                mainVm.setBusy(false)
                return@launch
            }
            // V_NOW (2026-06-12 "剪贴板多张导入" extension):
            // report partial-success when some items
            // failed. Full success uses the same concise
            // message as before; full failure is already
            // caught by the imported.isEmpty() branch above.
            if (failedCount > 0) {
                mainVm.reportError("已导入 ${imported.size} 张剪贴板图片,${failedCount} 张失败")
            }
            mainVm.recordUndoState()
            mainVm._uiState.update { state ->
                val newSelection = imported.mapTo(linkedSetOf()) { it.id }
                val merged = state.mergeImportedImages(imported)
                state.copy(
                    blankCanvasOpen = false,
                    images = merged.images,
                    groups = merged.groups,
                    selectedGroupIds = emptySet(),
                    editingGroupId = merged.editingGroupId,
                    selectedImageId = imported.lastOrNull()?.id ?: state.selectedImageId,
                    selectedImageIds = newSelection.ifEmpty { state.selectedImageIds },
                ).normalizeSelection().syncHistoryFlags(mainVm.undoStackSize, mainVm.redoStackSize)
            }
            mainVm.notifyContentChanged()
            if (mainVm._uiState.value.images.size == imported.size) {
                mainVm.batchController.executeAutoLayout()
            } else {
                mainVm.batchController.executeImportedAutoLayout(
                    imported.mapTo(linkedSetOf()) { it.id },
                )
            }
            mainVm.batchController.fitToScreen()
            mainVm.setBusy(false)
        }
    }
    fun loadScene(uri: Uri, dropRecentOnFailure: Boolean = false) {
        val state = mainVm._uiState.value
        if (state.isSaving || state.showBatchOptimizeConfirm || state.batchOptimizeState.isRunning) return
        if (state.model3DEdit != null) mainVm._uiState.update { it.copy(model3DEdit = null) }
        val operationToken = mainVm.beginSceneOperation()
        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            val scene = try {
                mainVm.sceneSaveMutex.withLock {
                    withContext(Dispatchers.IO) {
                        mainVm.takePersistableSceneAccess(uri)
                        mainVm.openSceneFile(uri).use { sceneFile ->
                            val kotlinScene = mainVm.codec.readFromFile(sceneFile.file)
                            var compactedScene: PockRefScene? = null
                            try {
                                val runtimeScene = mainVm.coreCoordinator.runtime.readScene(
                                    sceneFile.file.absolutePath,
                                    kotlinScene,
                                )
                                mainVm.coreCoordinator.runtime.compactSources(runtimeScene).also {
                                    compactedScene = it
                                }
                            } finally {
                                mainVm.codec.releaseSceneSources(kotlinScene, compactedScene)
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Throwable) {
                if (!mainVm.isSceneOperationActive(operationToken)) return@launch
                // User request: when a recent file fails to
                // open from the launch page, remove only the
                // stale recent-list entry. Do not call
                // RemoveRecentScene here — that path deletes
                // the underlying .pur file for swipe-delete.
                if (dropRecentOnFailure) {
                    mainVm.dropRecentSceneFromList(uri.toString())
                }
                mainVm.reportError(openSceneFailureMessage(error), error)
                mainVm.setBusy(false)
                return@launch
            }
            if (!mainVm.isSceneOperationActive(operationToken)) return@launch
            mainVm.currentSceneUri = uri
            mainVm.isImportedPurFile = mainVm.queryDisplayNameSync(uri)?.endsWith(".pur", ignoreCase = true) == true
            mainVm.autoSaveManager.clearRecoveryBackups()
            mainVm.undoStack.clear()
            mainVm.redoStack.clear()
            mainVm.sceneGestureActive = false
            mainVm.gestureUndoRecorded = false
            mainVm.rememberRecentScene(uri, mainVm.queryDisplayNameSync(uri)?.let { SceneNaming.fromPurFileName(it) } ?: scene.name.ifBlank { "Scene" }, "Opened")
            mainVm._uiState.update {
                val bg = if (scene.backgroundColorIsPersisted) {
                    scene.backgroundColor
                } else {
                    // Legacy/external .pur files do not carry a canvas color;
                    // keep their historical behavior of using the app default.
                    mainVm.appPrefs.defaultBackgroundPreset.color
                }
                // V_NOW (2026-06-11): prefer the disk
                // filename (URI display name) over the
                // scene-internal name so that when the
                // user renames the file in a file
                // manager the app reflects the new
                // name. Only fall back to
                // [scene.name] when the URI query
                // returns null (e.g. the provider
                // doesn't support DISPLAY_NAME).
                val uriDisplayName = mainVm.queryDisplayNameSync(uri)
                val displaySceneName = if (!uriDisplayName.isNullOrBlank()) {
                    SceneNaming.fromPurFileName(uriDisplayName)
                } else {
                    scene.name.ifBlank { "Scene" }
                }
                it.copy(
                    blankCanvasOpen = false,
                    sceneName = SceneNaming.sanitizeForStorage(displaySceneName),
                    backgroundColor = bg,
                    backgroundCustomColor = bg,
                    images = scene.images,
                    groups = scene.groups,
                    selectedGroupIds = emptySet(),
                    requiresGroupFlattening = scene.requiresGroupFlattening,
                    editingGroupId = null,
                    markupStrokes = scene.markupStrokes,
                    markupTexts = scene.markupTexts,
                    markupSourceMetadata = scene.markupSourceMetadata,
                    markupCompatibilityWarning = scene.markupCompatibilityWarning,
                    watermark = scene.watermark,
                    watermarkSheetOpen = false,
                    markupLayers = scene.markupLayers,
                    activeMarkupLayerId = scene.activeMarkupLayerId,
                    sceneDefaultSpacing = scene.defaultSpacing,
                    sceneDefaultAlignment = scene.defaultAlignment,
                    markupVisible = true,
                    markupModeActive = false,
                    draftMarkupStroke = null,
                    markupSessionBaseStrokes = null,
                    markupSessionBaseTexts = null,
                    pendingMarkupTextPosition = null,
                    pendingMarkupTextValue = "",
                    pendingMarkupTextFontSize = 80f,
                    editingMarkupTextId = null,
                    // Newly opened scene starts with nothing selected —
                    // the user picks by tapping. The previous behavior
                    // (auto-select the last image) made the "edit
                    // happens to whatever happens to be last in the .pur
                    // file" footgun very easy to hit, especially when the
                    // .pur has 50+ images.
                    selectedImageId = null,
                    selectedImageIds = emptySet(),
                    lockRetainedHdImageId = null,
                    multiSelectMode = false,
                    canUndo = false,
                    canRedo = false,
                    canvasOffset = Offset.Zero,
                    canvasScale = 1f,
                    fittedImageId = null,
                    transientDragImageIds = emptySet(),
                    transientDragMarkupIds = emptySet(),
                    transientDragDelta = Offset.Zero,
                ).clearPosterizePreview()
            }
            mainVm.coreCoordinator.reset(scene)
            mainVm.lastSaveSnapshotHash = mainVm.computeQuickHash(mainVm._uiState.value.toScene())
            mainVm.syncDirectSaveState()
            mainVm.batchController.fitToScreen()
            mainVm.setBusy(false)
        }
    }

    fun restoreAutoSave(scene: PockRefScene) {
        mainVm.undoStack.clear()
        mainVm.redoStack.clear()
        mainVm.markupHistory.clear()
        mainVm.sceneGestureActive = false
        mainVm.gestureUndoRecorded = false
        mainVm.currentSceneUri = null
        mainVm.isImportedPurFile = false
        mainVm.lastSaveSnapshotHash = ""
        mainVm._uiState.update {
            it.copy(
                sceneName = SceneNaming.sanitizeForStorage(scene.name.ifBlank { "Scene" }),
                backgroundColor = scene.backgroundColor,
                backgroundCustomColor = scene.backgroundColor,
                images = scene.images,
                groups = scene.groups,
                selectedGroupIds = emptySet(),
                requiresGroupFlattening = scene.requiresGroupFlattening,
                editingGroupId = null,
                markupStrokes = scene.markupStrokes,
                markupTexts = scene.markupTexts,
                    markupSourceMetadata = scene.markupSourceMetadata,
                    markupCompatibilityWarning = scene.markupCompatibilityWarning,
                watermark = scene.watermark,
                watermarkSheetOpen = false,
                    markupLayers = scene.markupLayers,
                    activeMarkupLayerId = scene.activeMarkupLayerId,
                sceneDefaultSpacing = scene.defaultSpacing,
                sceneDefaultAlignment = scene.defaultAlignment,
                markupVisible = true,
                markupModeActive = false,
                draftMarkupStroke = null,
                markupSessionBaseStrokes = null,
                markupSessionBaseTexts = null,
                pendingMarkupTextPosition = null,
                pendingMarkupTextValue = "",
                pendingMarkupTextFontSize = 80f,
                editingMarkupTextId = null,
                selectedImageId = null,
                selectedImageIds = emptySet(),
                posterizeControlsVisible = false,
                posterizeLevels = null,
                posterizeTargetImageIds = emptySet(),
                lockRetainedHdImageId = null,
                multiSelectMode = false,
                canUndo = false,
                canRedo = false,
                canvasOffset = Offset.Zero,
                canvasScale = 1f,
                fittedImageId = null,
                transientDragImageIds = emptySet(),
                transientDragMarkupIds = emptySet(),
                transientDragDelta = Offset.Zero,
            ).clearPosterizePreview()
        }
        mainVm.coreCoordinator.reset(scene)
        mainVm.syncDirectSaveState()
        mainVm.batchController.fitToScreen()
    }

    private fun openSceneFailureMessage(error: Throwable): String {
        if (hasCause(error) { it is OutOfMemoryError }) {
            return "打开文件失败:文件过大，内存不足"
        }
        if (hasCause(error) { it is SecurityException || it.isPermissionDeniedFileError() }) {
            return "打开文件失败:没有文件读取权限"
        }
        if (hasCause(error) { it is java.io.FileNotFoundException }) {
            return "打开文件失败:找不到文件"
        }
        return "打开文件失败"
    }

    private fun hasCause(error: Throwable, predicate: (Throwable) -> Boolean): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (predicate(current)) return true
            current = current.cause
        }
        return false
    }

    private fun Throwable.isPermissionDeniedFileError(): Boolean {
        if (this !is java.io.FileNotFoundException) return false
        val text = message.orEmpty()
        return text.contains("EACCES", ignoreCase = true) ||
            text.contains("Permission denied", ignoreCase = true)
    }

    fun saveScene(uri: Uri) {
        mainVm.viewModelScope.launch {
            val success = performSave(uri, truncate = false)
            if (success || !mainVm._uiState.value.showBatchOptimizeConfirm) {
                finishPendingClose(success)
            }
        }
    }

    fun saveSceneDirect() {
        val uri = mainVm.currentSceneUri ?: return
        val state = mainVm._uiState.value
        if (state.isBusy || state.isSaving || state.showBatchOptimizeConfirm || state.batchOptimizeState.isRunning) return
        mainVm.viewModelScope.launch {
            if (writeSceneToFile(uri, truncate = true)) {
                Toast.makeText(mainVm.getApplication<Application>(), "已保存", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun performSave(uri: Uri, truncate: Boolean): Boolean {
        val scene = mainVm._uiState.value.toScene()
        val config = ImageOptimizer.saveOptimizeConfig()

        val lazyTasks = scene.images.mapNotNull { image ->
            if (image.model3D != null) return@mapNotNull null
            val estimatedSize = com.pockref.app.data.ImageSourceReader.length(image)
                .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            if (estimatedSize < config.minCompressThreshold) return@mapNotNull null
            ImageOptimizer.LazyBatchTask(
                imageId = image.id,
                imageName = image.name,
                estimatedSize = estimatedSize,
                mimeType = image.mimeType,
                bytesLoader = {
                    mainVm.resolveRawImageBytes(image)
                },
            )
        }

        if (lazyTasks.isEmpty()) {
            return writeSceneToFile(uri, truncate)
        }

        mainVm.pendingBatchTasks = null
        mainVm.pendingLazyTasks = lazyTasks
        mainVm.pendingSaveUri = uri
        mainVm.pendingSaveTruncate = truncate

        mainVm._uiState.update {
            it.copy(
                showBatchOptimizeConfirm = true,
            )
        }
        return false
    }

    fun confirmBatchOptimize() {
        val lazyTasks = mainVm.pendingLazyTasks ?: return
        val uri = mainVm.pendingSaveUri ?: return
        val truncate = mainVm.pendingSaveTruncate

        val setup = try {
            synchronized(optimizationRunLock) {
                if (pendingOptimizationBackup != null || optimizationUndoInProgress) {
                    return
                }
                val backup = optimizationBackupLifecycle.begin()
                optimizationRunGeneration += 1L
                optimizationCompletionJob?.cancel()
                optimizationCompletionJob = null
                pendingOptimizationBackup = backup
                optimizationRunGeneration to backup
            }
        } catch (error: Exception) {
            mainVm.reportError("无法创建图片优化撤销备份", error)
            return
        }
        val generation = setup.first
        val backupRun = setup.second

        mainVm._uiState.update {
            it.copy(
                showBatchOptimizeConfirm = false,
                isSaving = true,
            )
        }
        mainVm.setBusy(true)

        mainVm.imageOptimizer.startLazyBatchOptimize(
            tasks = lazyTasks,
            config = ImageOptimizer.saveOptimizeConfig(),
            concurrency = ImageOptimizer.DEFAULT_CONCURRENCY,
            onItemComplete = { result ->
                synchronized(optimizationRunLock) {
                    if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                        return@synchronized
                    }
                    val currentImage = mainVm._uiState.value.images.find { it.id == result.imageId }
                        ?: return@synchronized
                    val originalBytes = mainVm.resolveRawImageBytes(currentImage)
                        .takeIf { it.isNotEmpty() }
                        ?: throw IOException("Cannot read original image ${currentImage.name} for backup")
                    if (!optimizationBackupLifecycle.writeOriginal(
                            backupRun,
                            result.imageId,
                            originalBytes,
                            currentImage.mimeType,
                        )
                    ) {
                        return@synchronized
                    }
                    mainVm._uiState.update { state ->
                        val updatedImages = state.images.map { image ->
                            if (image.id == result.imageId) {
                                val newWidth = if (result.width > 0) result.width else image.intrinsicWidth
                                val newHeight = if (result.height > 0) result.height else image.intrinsicHeight
                                image.copy(
                                    imageBytes = result.bytes,
                                    mimeType = result.mimeType,
                                    intrinsicWidth = newWidth,
                                    intrinsicHeight = newHeight,
                                    imageByteOffset = -1,
                                    imageByteLength = 0,
                                    sourcePath = null,
                                    sourceOffset = 0L,
                                    sourceLength = 0L,
                                    sourceHash = null,
                                )
                            } else image
                        }
                        state.copy(images = updatedImages)
                    }
                }
            },
            onProgress = { progress ->
                mainVm.viewModelScope.launch(Dispatchers.Main) {
                    synchronized(optimizationRunLock) {
                        if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                            return@synchronized
                        }
                        mainVm._uiState.update { state ->
                            state.copy(
                                batchOptimizeState = com.pockref.app.model.BatchOptimizeState(
                                    status = if (progress.isPaused) com.pockref.app.model.BatchOptimizeStatus.PAUSED else com.pockref.app.model.BatchOptimizeStatus.RUNNING,
                                    total = progress.total,
                                    completed = progress.completed,
                                    failed = progress.failed,
                                    skipped = progress.skipped,
                                    totalOriginalBytes = progress.totalOriginalBytes,
                                    totalOptimizedBytes = progress.totalOptimizedBytes,
                                    currentImageName = progress.currentImageName,
                                    isPaused = progress.isPaused,
                                ),
                            )
                        }
                    }
                }
            },
            onComplete = { progress ->
                synchronized(optimizationRunLock) {
                    if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                        return@synchronized
                    }
                    if (progress.isCancelled) {
                        commitOptimizationBackup(backupRun)
                        pendingOptimizationBackup = null
                        optimizationCompletionJob = null
                        return@synchronized
                    }
                    val job = mainVm.viewModelScope.launch(
                        Dispatchers.Main,
                        start = CoroutineStart.LAZY,
                    ) {
                        synchronized(optimizationRunLock) {
                            if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                                return@launch
                            }
                        }
                        applyBatchResultsAndSave(uri, truncate, progress, generation, backupRun)
                    }
                    optimizationCompletionJob = job
                    job.invokeOnCompletion {
                        synchronized(optimizationRunLock) {
                            if (optimizationRunGeneration == generation && pendingOptimizationBackup === backupRun) {
                                commitOptimizationBackup(backupRun)
                                pendingOptimizationBackup = null
                                optimizationCompletionJob = null
                            }
                        }
                    }
                    job.start()
                }
            },
        )
    }

    fun skipBatchOptimize() {
        val uri = mainVm.pendingSaveUri ?: return
        val truncate = mainVm.pendingSaveTruncate
        mainVm._uiState.update {
            it.copy(
                showBatchOptimizeConfirm = false,
                isSaving = true,
            )
        }

        mainVm.viewModelScope.launch {
            val saved = writeSceneToFile(uri, truncate)
            finishPendingClose(saved)
        }
    }

    fun cancelBatchOptimize() {
        val completionJob = synchronized(optimizationRunLock) {
            optimizationRunGeneration += 1L
            val job = optimizationCompletionJob
            optimizationCompletionJob = null
            pendingOptimizationBackup?.let(::commitOptimizationBackup)
            pendingOptimizationBackup = null
            job
        }
        mainVm.imageOptimizer.cancelBatchOptimize()
        completionJob?.cancel()
        sceneToOpenAfterConfirmation = null
        mainVm._uiState.update {
            it.copy(
                batchOptimizeState = com.pockref.app.model.BatchOptimizeState(
                    status = com.pockref.app.model.BatchOptimizeStatus.CANCELLED,
                ),
                isSaving = false,
                pendingCloseAfterSave = false,
            )
        }
        mainVm.setBusy(false)
    }

    fun pauseBatchOptimize() {
        mainVm.imageOptimizer.pauseBatchOptimize()
        mainVm._uiState.update {
            it.copy(
                batchOptimizeState = it.batchOptimizeState.copy(
                    status = com.pockref.app.model.BatchOptimizeStatus.PAUSED,
                    isPaused = true,
                ),
            )
        }
    }

    fun resumeBatchOptimize() {
        mainVm.imageOptimizer.resumeBatchOptimize()
        mainVm._uiState.update {
            it.copy(
                batchOptimizeState = it.batchOptimizeState.copy(
                    status = com.pockref.app.model.BatchOptimizeStatus.RUNNING,
                    isPaused = false,
                ),
            )
        }
    }

    fun retryFailedOptimization() {
        val lazyTasks = mainVm.pendingLazyTasks ?: return
        val failedIds = mainVm.imageOptimizer.batchProgress.value.failedIds
        if (lazyTasks.none { it.imageId in failedIds }) return
        val uri = mainVm.pendingSaveUri ?: return
        val truncate = mainVm.pendingSaveTruncate
        val setup = try {
            synchronized(optimizationRunLock) {
                if (pendingOptimizationBackup != null || optimizationUndoInProgress) return
                val backup = optimizationBackupLifecycle.begin(preserveCommitted = true)
                optimizationRunGeneration += 1L
                pendingOptimizationBackup = backup
                optimizationRunGeneration to backup
            }
        } catch (error: Exception) {
            mainVm.reportError("无法创建图片优化撤销备份", error)
            return
        }
        val generation = setup.first
        val backupRun = setup.second
        mainVm._uiState.update {
            it.copy(
                batchOptimizeState = it.batchOptimizeState.copy(
                    status = com.pockref.app.model.BatchOptimizeStatus.RUNNING,
                ),
            )
        }
        mainVm.imageOptimizer.retryFailedLazy(
            originalTasks = lazyTasks,
            config = ImageOptimizer.saveOptimizeConfig(),
            concurrency = 1,
            onItemComplete = { result ->
                synchronized(optimizationRunLock) {
                    if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                        return@synchronized
                    }
                    val currentImage = mainVm._uiState.value.images.find { it.id == result.imageId }
                        ?: return@synchronized
                    val originalBytes = mainVm.resolveRawImageBytes(currentImage)
                        .takeIf { it.isNotEmpty() }
                        ?: throw IOException("Cannot read original image ${currentImage.name} for backup")
                    if (!optimizationBackupLifecycle.writeOriginal(
                            backupRun,
                            result.imageId,
                            originalBytes,
                            currentImage.mimeType,
                        )
                    ) {
                        return@synchronized
                    }
                    mainVm._uiState.update { state ->
                        state.copy(images = state.images.map { image ->
                            if (image.id == result.imageId) {
                                val newWidth = if (result.width > 0) result.width else image.intrinsicWidth
                                val newHeight = if (result.height > 0) result.height else image.intrinsicHeight
                                image.copy(
                                    imageBytes = result.bytes,
                                    mimeType = result.mimeType,
                                    intrinsicWidth = newWidth,
                                    intrinsicHeight = newHeight,
                                    imageByteOffset = -1,
                                    imageByteLength = 0,
                                    sourcePath = null,
                                    sourceOffset = 0L,
                                    sourceLength = 0L,
                                    sourceHash = null,
                                )
                            } else image
                        })
                    }
                }
            },
            onProgress = { progress ->
                mainVm.viewModelScope.launch(Dispatchers.Main) {
                    synchronized(optimizationRunLock) {
                        if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                            return@synchronized
                        }
                        mainVm._uiState.update { state ->
                            state.copy(
                                batchOptimizeState = com.pockref.app.model.BatchOptimizeState(
                                    status = com.pockref.app.model.BatchOptimizeStatus.RUNNING,
                                    total = progress.total,
                                    completed = progress.completed,
                                    failed = progress.failed,
                                    skipped = progress.skipped,
                                    totalOriginalBytes = progress.totalOriginalBytes,
                                    totalOptimizedBytes = progress.totalOptimizedBytes,
                                    currentImageName = progress.currentImageName,
                                ),
                            )
                        }
                    }
                }
            },
            onComplete = { progress ->
                synchronized(optimizationRunLock) {
                    if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                        return@synchronized
                    }
                    if (progress.isCancelled) {
                        commitOptimizationBackup(backupRun)
                        pendingOptimizationBackup = null
                        optimizationCompletionJob = null
                        return@synchronized
                    }
                    val job = mainVm.viewModelScope.launch(
                        Dispatchers.Main,
                        start = CoroutineStart.LAZY,
                    ) {
                        synchronized(optimizationRunLock) {
                            if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                                return@launch
                            }
                        }
                        applyBatchResultsAndSave(uri, truncate, progress, generation, backupRun)
                    }
                    optimizationCompletionJob = job
                    job.invokeOnCompletion {
                        synchronized(optimizationRunLock) {
                            if (optimizationRunGeneration == generation && pendingOptimizationBackup === backupRun) {
                                commitOptimizationBackup(backupRun)
                                pendingOptimizationBackup = null
                                optimizationCompletionJob = null
                            }
                        }
                    }
                    job.start()
                }
            },
        )
    }

    private fun commitOptimizationBackup(
        backupRun: OptimizationBackupLifecycle.PendingBackup,
    ): Boolean {
        val commit = optimizationBackupLifecycle.commit(backupRun)
        if (!commit.accepted) return false
        mainVm.backupDir = commit.currentDirectory
        mainVm._uiState.update { state ->
            state.copy(canUndoOptimization = commit.currentDirectory?.exists() == true)
        }
        return true
    }

    private suspend fun applyBatchResultsAndSave(
        uri: Uri,
        truncate: Boolean,
        progress: ImageOptimizer.BatchProgress,
        generation: Long,
        backupRun: OptimizationBackupLifecycle.PendingBackup,
    ) {
        synchronized(optimizationRunLock) {
            if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) return
        }
        try {
            withContext(Dispatchers.IO) {
                mainVm.imageOptimizer.writeBatchOptimizeLog(progress)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("PockRefSave", "Could not write optimization log", error)
        }
        val saveSuccess = writeSceneToFile(uri, truncate, generation)

        val outcome = synchronized(optimizationRunLock) {
            if (optimizationRunGeneration != generation || pendingOptimizationBackup !== backupRun) {
                return@synchronized null
            }
            if (!commitOptimizationBackup(backupRun)) return@synchronized null
            val currentBackup = mainVm.backupDir
            pendingOptimizationBackup = null
            optimizationCompletionJob = null
            saveSuccess to currentBackup
        } ?: return

        mainVm._uiState.update { state ->
            state.copy(
                batchOptimizeState = com.pockref.app.model.BatchOptimizeState(
                    status = com.pockref.app.model.BatchOptimizeStatus.COMPLETED,
                    total = progress.total,
                    completed = progress.completed,
                    failed = progress.failed,
                    skipped = progress.skipped,
                    totalOriginalBytes = progress.totalOriginalBytes,
                    totalOptimizedBytes = progress.totalOptimizedBytes,
                ),
                canUndoOptimization = if (outcome.first) {
                    outcome.second?.exists() == true
                } else {
                    state.canUndoOptimization
                },
            )
        }
        finishPendingClose(outcome.first)
    }

    private fun finishPendingClose(saved: Boolean) {
        if (!mainVm._uiState.value.pendingCloseAfterSave) return
        mainVm._uiState.update { it.copy(pendingCloseAfterSave = false) }
        if (saved) completeSceneTransition()
        else mainVm._uiState.update { it.copy(showUnsavedChangesDialog = true) }
    }

    private suspend fun writeSceneToFile(
        uri: Uri,
        truncate: Boolean,
        optimizationGeneration: Long? = null,
    ): Boolean {
        mainVm._uiState.update { it.copy(isBusy = true, isSaving = true) }
        try {
            mainVm.sceneSaveMutex.withLock {
                val scene = mainVm._uiState.value.toScene()
                withContext(Dispatchers.IO) {
                    val t0 = System.nanoTime()
                    val cacheDir = mainVm.getApplication<Application>().cacheDir
                    mainVm.sceneFileWriter.write(
                        encode = { output ->
                            val staged = File.createTempFile("core-save-", ".pur", cacheDir)
                            try {
                                mainVm.coreCoordinator.runtime.writeScene(scene, staged, "pureRefV2") { file ->
                                    file.outputStream().use { mainVm.codec.writePureRefCompatible(scene, it, cacheDir) }
                                }
                                staged.inputStream().use { it.copyTo(output) }
                            } finally {
                                staged.delete()
                            }
                        },
                        openDestination = {
                            mainVm.takePersistableSceneAccess(uri)
                            mainVm.contentResolver.openOutputStream(uri, if (truncate) "wt" else "w")
                        },
                    )
                    Log.d("PockRefSave", "Saved scene in ${(System.nanoTime() - t0) / 1_000_000}ms")
                }
                mainVm.currentSceneUri = uri
                mainVm.isImportedPurFile = true
                mainVm.lastSaveSnapshotHash = mainVm.computeQuickHash(scene)
                mainVm.syncDirectSaveState()
                mainVm.rememberRecentScene(
                    uri,
                    scene.name.ifBlank { mainVm.queryDisplayNameSync(uri) ?: "Scene" },
                    "Saved",
                )
            }
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (error: Throwable) {
            Log.e("PockRefSave", "writeSceneToFile failed", error)
            val message = if (hasCause(error) { it is SecurityException || it.isPermissionDeniedFileError() }) {
                "保存失败：没有文件的写入权限"
            } else {
                "保存场景失败: ${error.message ?: error.javaClass.simpleName}"
            }
            mainVm.reportError(message, error)
            return false
        } finally {
            synchronized(optimizationRunLock) {
                if (optimizationGeneration == null || optimizationRunGeneration == optimizationGeneration) {
                    mainVm._uiState.update { it.copy(isBusy = false, isSaving = false) }
                }
            }
        }
    }

    fun undoLastOptimization() {
        val bDir = synchronized(optimizationRunLock) {
            if (optimizationUndoInProgress || pendingOptimizationBackup != null) return
            (optimizationBackupLifecycle.currentDirectory() ?: mainVm.backupDir)
                ?.takeIf(File::exists)
                ?.also { optimizationUndoInProgress = true }
                ?: return
        }

        mainVm.viewModelScope.launch(Dispatchers.IO) {
            try {
                val restored = mainVm._uiState.value.images.map { image ->
                    val backup = optimizationBackupLifecycle.readOriginal(bDir, image.id)
                    if (backup != null) {
                        val mime = backup.mimeType ?: image.mimeType
                        mainVm.coreCoordinator.runtime.compactImage(image.copy(
                            imageBytes = backup.bytes, mimeType = mime, imageByteOffset = -1, imageByteLength = 0,
                            sourcePath = null, sourceOffset = 0L, sourceLength = 0L, sourceHash = null,
                        ))
                    } else image
                }

                withContext(Dispatchers.Main) {
                    mainVm._uiState.update { state ->
                        state.copy(
                            images = restored,
                            canUndoOptimization = bDir.exists(),
                        )
                    }
                    mainVm.notifyContentChanged()
                    val consumed = optimizationBackupLifecycle.consume(bDir)
                    if (consumed && mainVm.backupDir == bDir) mainVm.backupDir = null
                    mainVm._uiState.update { state ->
                        state.copy(canUndoOptimization = !consumed && mainVm.backupDir?.exists() == true)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                withContext(Dispatchers.Main) {
                    mainVm.reportError("撤销图片优化失败", error)
                }
            } finally {
                synchronized(optimizationRunLock) {
                    optimizationUndoInProgress = false
                }
            }
        }
    }

    fun enterCropMode() {
        val state = mainVm._uiState.value
        // The selection sheet is driven by selectedImageIds, while
        // selectedImageId is only the legacy primary-selection field.
        // Keep crop usable when a single selection came through a path
        // that populated the set but did not populate the primary id.
        val selectedId = state.selectedImageId
            ?: state.selectedImageIds.singleOrNull()
            ?: return
        // V_NOW: locked images can't be cropped. Without this
        // guard the crop overlay would render and commit a
        // pixel-level change despite the user's lock intent.
        val selectedImage = state.images.firstOrNull { it.id == selectedId }
        if (selectedImage?.locked == true || selectedImage?.model3D != null) return
        // Restore the image's existing crop rect (if any)
        // so the user can adjust a previous crop. If no
        // crop exists, start with the full-image default.
        val existingCrop = selectedImage?.cropRect ?: CropRect()
        mainVm._uiState.update { it.copy(cropImageId = selectedId, cropRect = existingCrop, cropAspect = CropAspect.FREE, cropRotation = 0f) }
    }

    fun cancelCrop() {
        mainVm._uiState.update { it.copy(cropImageId = null, cropRect = CropRect(), cropAspect = CropAspect.FREE, cropRotation = 0f) }
    }

    fun updateCropRect(cropRect: CropRect) {
        val state = mainVm._uiState.value
        val aspect = state.cropAspect
        if (aspect != CropAspect.FREE) {
            val image = state.images.find { it.id == state.cropImageId } ?: return
            val constrained = constrainToAspect(cropRect, aspect, image.intrinsicWidth, image.intrinsicHeight)
            mainVm._uiState.update { it.copy(cropRect = constrained) }
        } else {
            mainVm._uiState.update { it.copy(cropRect = cropRect) }
        }
    }

    private fun constrainToAspect(rect: CropRect, aspect: CropAspect, imgW: Int, imgH: Int): CropRect {
        // V_NOW: math fix (user feedback "调整好选区,点击
        // 应用后,图片没有变化"). The previous formula had
        // two bugs:
        //
        //   1. The branch condition compared
        //      `currentW / currentH > targetAspect` — this
        //      is the rect's NORMALIZED aspect, not its
        //      PIXEL aspect. Since the [CropRect] coords are
        //      normalized over [0, 1] in image space, the
        //      pixel aspect of the selection is
        //      `(currentW / currentH) * imgAspect`, NOT
        //      `currentW / currentH`. Comparing the wrong
        //      metric made the "too wide / too tall" branch
        //      decision incorrect for any image where
        //      [imgAspect] != 1.0.
        //
        //   2. The `newW` / `newH` math multiplied by
        //      `imgH / imgW` or `imgW / imgH` to keep the
        //      PIXEL aspect at `targetAspect`, but the
        //      result was `newW = currentH * (targetAspect /
        //      imgAspect)` and `newH = currentW * (imgAspect
        //      / targetAspect)`. The `coerceIn(0f, 1f -
        //      newW)` then failed silently when `newW > 1f`
        //      (range became [0, negative], clamping
        //      produced `left = 0, right = newW > 1f` —
        //      out-of-bounds rect). The downstream
        //      [commitCrop] then hit its `isValid()` /
        //      `cropPixelW <= 0` early return and silently
        //      called [cancelCrop] — the user saw
        //      "nothing happened" on Apply.
        //
        // Fixed formula: keep the newH branch's "freeze H,
        // scale W to hit targetAspect" direction; pick the
        // branch by comparing the actual PIXEL aspect
        // (`currentW / currentH) * imgAspect`) against
        // `targetAspect`. The `coerceIn` lower bound uses
        // `(1f - newW).coerceAtLeast(0f)` to defend against
        // the `newW > 1f` clamp-reversal case
        // (see [clampOffsetToScene] for the same pattern).
        val targetAspect = aspect.ratioW / aspect.ratioH
        val imgAspect = imgW.toFloat() / imgH.toFloat()
        val currentW = rect.cropWidth
        val currentH = rect.cropHeight
        val currentPxAspect = if (currentH > 0f) (currentW / currentH) * imgAspect else targetAspect
        val newW: Float
        val newH: Float
        if (currentPxAspect > targetAspect) {
            // Selection is too wide in pixels: freeze H,
            // scale W down to hit targetAspect.
            newH = currentH
            newW = currentH * (targetAspect / imgAspect)
        } else {
            // Selection is too tall in pixels: freeze W,
            // scale H down to hit targetAspect.
            newW = currentW
            newH = currentW * (imgAspect / targetAspect)
        }
        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f
        val cl = (cx - newW / 2f).coerceIn(0f, (1f - newW).coerceAtLeast(0f))
        val ct = (cy - newH / 2f).coerceIn(0f, (1f - newH).coerceAtLeast(0f))
        return CropRect(left = cl, top = ct, right = cl + newW, bottom = ct + newH)
    }

    fun setCropAspect(aspect: CropAspect) {
        val state = mainVm._uiState.value
        val image = state.images.find { it.id == state.cropImageId } ?: return
        val newRect = state.cropRect.withAspect(aspect, image.intrinsicWidth, image.intrinsicHeight)
        mainVm._uiState.update { it.copy(cropAspect = aspect, cropRect = newRect) }
    }

    fun setCropRotation(degrees: Float) {
        // V_NOW: accumulate, not overwrite. The crop UI's two
        // rotate buttons (PureRefApp.kt crop overlay) dispatch
        // SetCropRotation(-90f) / SetCropRotation(90f) — the
        // user expects each tap to rotate by another 90° from
        // the current value (e.g. tap -90° twice → -180°, tap
        // -90° four times → 0° mod 360). The previous code set
        // `cropRotation = degrees` directly, so successive taps
        // were idempotent and the second + third + fourth taps
        // had no visible effect. Normalize to (-180, 180] to
        // keep the displayed "X°" label compact.
        mainVm._uiState.update { current ->
            val raw = current.cropRotation + degrees
            val normalized = ((raw % 360f) + 360f) % 360f
            val signed = if (normalized > 180f) normalized - 360f else normalized
            current.copy(cropRotation = signed)
        }
    }

    /**
     * Copy the currently selected image to [uri] without decoding or
     * re-encoding it. The legacy action still carries [ExportFormat], but
     * the export is intentionally format-independent now: original bytes
     * are copied verbatim so JPEG/GIF/WebP data never receives another
     * lossy encode.
     */
    fun exportSelected(uri: Uri) {
        val state = mainVm._uiState.value
        val targets = if (state.selectedImageIds.isNotEmpty()) {
            state.images.filter { it.id in state.selectedImageIds }
        } else if (state.selectedImageId != null) {
            state.images.filter { it.id == state.selectedImageId }
        } else {
            emptyList()
        }
        val image = targets.firstOrNull() ?: return
        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            try {
                withContext(Dispatchers.IO) {
                    val bytes = mainVm.resolveRawImageBytes(image)
                    if (bytes.isEmpty()) error("无法读取原始图片数据")
                    val outputStream = mainVm.contentResolver.openOutputStream(uri)
                        ?: error("无法打开目标 URI 的输出流")
                    outputStream.use { stream -> stream.write(bytes) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Throwable) {
                mainVm.reportError("导出图片失败: ${error.message ?: error.javaClass.simpleName}", error)
            } finally {
                mainVm.setBusy(false)
            }
        }
    }

    fun exportSelectedGif(uri: Uri) {
        val state = mainVm._uiState.value
        val imageId = when {
            state.selectedImageIds.size == 1 -> state.selectedImageIds.first()
            state.selectedImageIds.isEmpty() -> state.selectedImageId
            else -> null
        } ?: return
        val image = state.images.firstOrNull { it.id == imageId } ?: return
        if (!image.mimeType.equals("image/gif", ignoreCase = true)) return
        if (image == state.images.find { it.id == state.cropImageId }) return

        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            try {
                withContext(Dispatchers.IO) {
                    val bytes = mainVm.resolveRawImageBytes(image)
                    if (bytes.isEmpty()) error("无法读取 GIF 数据")
                    val outputStream = mainVm.contentResolver.openOutputStream(uri)
                        ?: error("无法打开目标 URI 的输出流")
                    outputStream.use { stream ->
                        stream.write(bytes)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Throwable) {
                mainVm.reportError("导出 GIF 失败: ${error.message ?: error.javaClass.simpleName}", error)
            } finally {
                mainVm.setBusy(false)
            }
        }
    }

    private fun originalExportMime(image: SceneImage): String {
        if (image.model3D != null) return GLB_MIME_TYPE
        return image.mimeType
            .takeIf { it.startsWith("image/", ignoreCase = true) }
            ?: "application/octet-stream"
    }

    private suspend fun writeOriginal(image: SceneImage, output: java.io.OutputStream) {
        val source = image.model3D?.source
        if (source == null) {
            val bytes = mainVm.resolveRawImageBytes(image)
            check(bytes.isNotEmpty()) { "无法读取原始图片数据" }
            output.write(bytes)
            return
        }
        java.io.RandomAccessFile(source.path, "r").use { input ->
            input.seek(source.offset.toLong())
            var remaining = source.length.toLong()
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val count = minOf(remaining, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, count)
                output.write(buffer, 0, count)
                remaining -= count
            }
        }
    }

    private fun originalExportFileName(image: SceneImage): String {
        val name = image.name
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
            .ifBlank { "image" }
        val dot = name.lastIndexOf('.')
        val mime = originalExportMime(image).lowercase()
        val preferredExtension = when (mime) {
            GLB_MIME_TYPE -> "glb"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/avif" -> "avif"
            "image/heic", "image/heif" -> "heic"
            "image/bmp" -> "bmp"
            "image/svg+xml" -> "svg"
            else -> "img"
        }
        if (dot > 0 && dot < name.lastIndex) {
            val currentExtension = name.substring(dot + 1).lowercase()
            val compatible = when {
                mime == GLB_MIME_TYPE -> currentExtension == "glb"
                !mime.startsWith("image/") -> true
                preferredExtension == "img" -> true
                mime == "image/jpeg" || mime == "image/jpg" ->
                    currentExtension == "jpg" || currentExtension == "jpeg"
                else -> currentExtension == preferredExtension
            }
            if (compatible) return name
        }
        val baseName = if (dot > 0) name.substring(0, dot) else name
        return "$baseName.$preferredExtension"
    }

    /**
     * Copy every selected image into a user-chosen folder without decoding
     * or re-encoding. The source MIME and bytes are preserved, so an
     * animated GIF stays animated and a JPEG is never compressed again.
     */
    fun exportOriginalsToTree(treeUri: Uri) {
        val state = mainVm._uiState.value
        val targets = if (state.selectedImageIds.isNotEmpty()) {
            state.images.filter { it.id in state.selectedImageIds }
        } else if (state.selectedImageId != null) {
            state.images.filter { it.id == state.selectedImageId }
        } else {
            emptyList()
        }
        if (targets.isEmpty()) return

        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            try {
                withContext(Dispatchers.IO) {
                    val resolver = mainVm.contentResolver
                    val documentId = DocumentsContract.getTreeDocumentId(treeUri)
                    val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                    val candidateMimes = targets
                        .map(::originalExportMime)
                        .distinct()
                    var probeUri: Uri? = null
                    for ((index, mime) in candidateMimes.withIndex()) {
                        val probeExtension = when (mime.lowercase()) {
                            "image/jpeg", "image/jpg" -> "jpg"
                            "image/png" -> "png"
                            "image/webp" -> "webp"
                            "image/gif" -> "gif"
                            else -> "img"
                        }
                        probeUri = runCatching {
                            DocumentsContract.createDocument(
                                resolver,
                                parentUri,
                                mime,
                                "__pockref_export_probe_${System.currentTimeMillis()}_$index.$probeExtension",
                            )
                        }.getOrNull()
                        if (probeUri != null) break
                    }
                    val createdProbeUri = probeUri
                    if (createdProbeUri == null) {
                        mainVm.reportError("无法在此文件夹创建原始图片,请尝试选择 Download 或 Documents 文件夹。")
                        return@withContext
                    }
                    runCatching { DocumentsContract.deleteDocument(resolver, createdProbeUri) }

                    var successCount = 0
                    var failCount = 0
                    for (image in targets) {
                        var documentUri: Uri? = null
                        try {
                            documentUri = DocumentsContract.createDocument(
                                resolver,
                                parentUri,
                                originalExportMime(image),
                                originalExportFileName(image),
                            ) ?: error("无法创建目标文件")
                            resolver.openOutputStream(documentUri)?.use { stream ->
                                writeOriginal(image, stream)
                            } ?: error("无法打开目标文件")
                            successCount++
                        } catch (error: Throwable) {
                            if (error is kotlinx.coroutines.CancellationException) throw error
                            if (documentUri != null) {
                                runCatching { DocumentsContract.deleteDocument(resolver, documentUri) }
                            }
                            Log.w(
                                "PockRefExport",
                                "original export failed for ${image.name}: ${error.message}",
                            )
                            failCount++
                        }
                    }
                    if (failCount > 0) {
                        mainVm.reportError("原始图片导出完成: $successCount 张成功, $failCount 张失败")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Throwable) {
                mainVm.reportError(
                    "原始图片导出失败: ${error.message ?: error.javaClass.simpleName}",
                    error,
                )
            } finally {
                mainVm.setBusy(false)
            }
        }
    }

    /**
     * Legacy rendered batch path retained for compatibility with older
     * callers. The current selection UI uses [exportOriginalsToTree].
     */
    fun exportBatchToTree(treeUri: Uri, format: ExportFormat) {
        val state = mainVm._uiState.value
        val targets = if (state.selectedImageIds.isNotEmpty()) {
            state.images.filter { it.id in state.selectedImageIds }
        } else if (state.selectedImageId != null) {
            state.images.filter { it.id == state.selectedImageId }
        } else {
            emptyList()
        }
        if (targets.isEmpty()) return
        // Don't allow exporting an image that's mid-crop
        // (its display state is stale). If ANY target is in-crop,
        // we bail — partial-batch export would leave the user with
        // a folder of mixed-state images, which is more confusing
        // than just saying "finish the crop first".
        val cropId = state.cropImageId
        if (cropId != null && targets.any { it.id == cropId }) {
            return
        }
        val mime = when (format) {
            ExportFormat.PNG -> "image/png"
            ExportFormat.JPEG -> "image/jpeg"
        }
        val extension = when (format) {
            ExportFormat.PNG -> "png"
            ExportFormat.JPEG -> "jpg"
        }
        // ACTION_OPEN_DOCUMENT_TREE returns a tree URI like
        //   content://com.android.externalstorage.documents/tree/primary%3ADownload
        // but DocumentsContract.createDocument() requires a
        // document URI like
        //   content://.../tree/primary%3ADownload/document/primary%3ADownload
        // Passing the raw tree URI causes createDocument to
        // return null on Samsung devices (the provider can't
        // resolve the document ID from a tree-only path).
        // Convert tree URI → document URI once, then use it
        // for all createDocument calls.
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            try {
                withContext(Dispatchers.IO) {
                    val resolver = mainVm.contentResolver
                    // V_NOW: pre-flight check. The user's "multi-
                    // select batch export always fails" symptom
                    // was traced to the picked folder's
                    // DocumentsProvider silently returning null
                    // from [DocumentsContract.createDocument] for
                    // every image — common with cloud-sync
                    // providers (Samsung Cloud, OneDrive, Google
                    // Drive under some configurations), with
                    // read-only share targets, and with some
                    // Samsung fork paths under /storage/emulated/0
                    // that grant read but not write. The
                    // per-image try/catch would have masked the
                    // cause and surfaced it as the unhelpful
                    // "批量导出完成: 0 张成功, N 张失败" — the
                    // user couldn't tell whether it was a bug,
                    // a permission issue, or a wrong folder.
                    //
                    // Doing ONE createDocument with a unique
                    // temp name before the loop costs ~1ms and
                    // converts the silent-fail into a clear
                    // "this folder doesn't support image
                    // export" message naming the provider. The
                    // temp file is deleted immediately after
                    // creation so the user's folder stays clean
                    // (cleanup failure is logged but non-fatal
                    // — the file is hidden by leading
                    // underscores and easy to filter).
                    // V_NOW2: dual-preflight to differentiate the
                    // two real reasons the user's multi-select
                    // batch export fails:
                    //
                    //   (A) folder is read-only / provider doesn't
                    //       support createDocument at all
                    //       (Samsung Cloud, some OneDrive shares,
                    //       OEM fork paths under /storage/emulated/0
                    //       that grant read but not write)
                    //   (B) folder is fine, but provider has a
                    //       MIME whitelist that REJECTS the user's
                    //       chosen format (Google Drive + image/png
                    //       or image/jpeg; OneDrive has the same
                    //       pattern)
                    //
                    // Try octet-stream only if the requested MIME fails.
                    // Both test documents must be cleaned up when created.
                    suspend fun tryCreateDocument(
                        testMime: String,
                        testName: String,
                    ): android.net.Uri? {
                        return try {
                            DocumentsContract.createDocument(
                                resolver,
                                docUri,
                                testMime,
                                testName,
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            android.util.Log.w(
                                "PockRefExport",
                                "preflight createDocument threw " +
                                    "(mime=$testMime): " +
                                    "${e.javaClass.simpleName}: ${e.message}",
                            )
                            null
                        }
                    }
                    suspend fun deleteIfPresent(uri: android.net.Uri?) {
                        if (uri == null) return
                        try {
                            DocumentsContract.deleteDocument(resolver, uri)
                        } catch (e: Exception) {
                            android.util.Log.w(
                                "PockRefExport",
                                "preflight cleanup failed: ${e.message}",
                            )
                        }
                    }
                    val preflightStamp = System.currentTimeMillis()
                    val preflightUriUser = tryCreateDocument(
                        testMime = mime,
                        testName = "__pockref_preflight_test__" +
                            "${preflightStamp}__.$extension",
                    )
                    val preflightUriOctet = if (preflightUriUser == null) {
                        tryCreateDocument(
                            testMime = "application/octet-stream",
                            testName = "__pockref_preflight_test_octet__" +
                                "${preflightStamp}__.bin",
                        )
                    } else null
                    val userMimeFailed = preflightUriUser == null
                    val octetFailed = preflightUriOctet == null
                    deleteIfPresent(preflightUriOctet)
                    deleteIfPresent(preflightUriUser)
                    if (userMimeFailed && octetFailed) {
                        // Case (A): the folder rejects BOTH image
                        // MIME and octet-stream → the provider
                        // either doesn't allow file creation at
                        // all (read-only share / cloud-sync
                        // without write permission) or doesn't
                        // implement createDocument for this tree
                        // (some Samsung fork paths under
                        // /storage/emulated/0). Old advice still
                        // applies: try a different folder.
                        val auth = treeUri.authority
                        android.util.Log.w(
                            "PockRefExport",
                            "preflight failed: BOTH mime rejected " +
                                "(authority=$auth, mime=$mime, " +
                                "octet also failed) — folder is read-only " +
                                "or provider doesn't support createDocument",
                        )
                        mainVm.reportError(
                            "无法在此文件夹创建文件 (provider=$auth)。" +
                                "请尝试选择 Download 或 Documents 这样的本地文件夹重试。",
                        )
                        return@withContext
                    }
                    if (userMimeFailed) {
                        // Case (B): folder accepts file creation
                        // (octet-stream worked) but the chosen
                        // image MIME is on the provider's
                        // blacklist. Tell the user to try the
                        // OTHER format (PNG ↔ JPG) — most of
                        // these providers reject exactly one
                        // of the two — or pick a different
                        // folder.
                        val auth = treeUri.authority
                        val formatName = if (mime == "image/png") "PNG" else "JPG"
                        val otherFormat = if (mime == "image/png") "JPG" else "PNG"
                        android.util.Log.w(
                            "PockRefExport",
                            "preflight partial: user-mime=$mime rejected, " +
                                "octet-stream accepted (authority=$auth). " +
                                "Provider has a MIME whitelist. " +
                                "Suggest retry with $otherFormat.",
                        )
                        mainVm.reportError(
                            "此文件夹拒绝 $formatName 格式 (provider=$auth)。" +
                                "可以尝试切换为 $otherFormat 格式,或选择其他文件夹。",
                        )
                        return@withContext
                    }
                    // The chosen MIME is accepted; proceed with the export.
                    var successCount = 0
                    var failCount = 0
                    // V3 diagnostic: log the tree URI's
                    // authority + the MIME we're about to
                    // create with. The "无法使用此文件夹"
                    // failure mode the user reported can
                    // mean several things:
                    //   (a) the picked folder's DocumentsProvider
                    //       doesn't support createDocument for
                    //       image/png (some cloud providers
                    //       whitelist MIME types)
                    //   (b) the per-task write grant was
                    //       revoked before this ran
                    //   (c) the persistable grant succeeded
                    //       but the URI was malformed
                    //   (d) some other provider-specific bug
                    // Capturing the authority + the first
                    // createDocument return (URI or null)
                    // narrows this to (a)/(b)/(c)/(d) in
                    // one logcat line.
                    val treeAuthority = treeUri.authority
                    android.util.Log.i(
                        "PockRefExport",
                        "batch start: tree=$treeUri authority=$treeAuthority " +
                            "mime=$mime targetCount=${targets.size}",
                    )
                    for (image in targets) {
                        var documentUri: Uri? = null
                        var completed = false
                        try {
                            val baseName = image.name.ifBlank { "Untitled" }
                            val displayName = "$baseName.$extension"
                            // DocumentsContract.createDocument handles
                            // collision-disambiguation on the SAF side,
                            // so we pass the desired name verbatim.
                            documentUri = try {
                                DocumentsContract.createDocument(
                                    resolver,
                                    docUri,
                                    mime,
                                    displayName,
                                )
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (innerCreate: Exception) {
                                // Some providers throw rather than
                                // returning null on permission /
                                // capability errors. Surface the
                                // exception class + message in the
                                // log so the user can read it off
                                // logcat for diagnosis.
                                android.util.Log.w(
                                    "PockRefExport",
                                    "createDocument threw for $displayName: " +
                                        "${innerCreate.javaClass.simpleName}: ${innerCreate.message}",
                                )
                                null
                            }
                            if (documentUri == null) {
                                android.util.Log.w(
                                    "PockRefExport",
                                    "createDocument returned null for $displayName " +
                                        "(authority=$treeAuthority mime=$mime)",
                                )
                                failCount++
                                continue
                            }
                            val bytes = mainVm.resolveImageBytes(image)
                            val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                ?: error("无法解码图片数据")
                            var bitmapToRecycle = source
                            try {
                                val crop = image.cropRect
                                val croppedSource = if (crop != null) {
                                    val cx = (crop.left * source.width).toInt().coerceIn(0, source.width - 1)
                                    val cy = (crop.top * source.height).toInt().coerceIn(0, source.height - 1)
                                    val cw = ((crop.right - crop.left) * source.width).toInt().coerceIn(1, source.width - cx)
                                    val ch = ((crop.bottom - crop.top) * source.height).toInt().coerceIn(1, source.height - cy)
                                    Bitmap.createBitmap(source, cx, cy, cw, ch)
                                        .also { if (it !== source) source.recycle() }
                                } else {
                                    source
                                }
                                bitmapToRecycle = croppedSource
                                val matrix = android.graphics.Matrix()
                                matrix.postScale(image.scale, image.scale)
                                if (image.rotationDegrees != 0f) {
                                    matrix.postRotate(
                                        image.rotationDegrees,
                                        croppedSource.width / 2f,
                                        croppedSource.height / 2f,
                                    )
                                }
                                if (image.flipX || image.flipY) {
                                    val sx = if (image.flipX) -1f else 1f
                                    val sy = if (image.flipY) -1f else 1f
                                    matrix.postScale(sx, sy, croppedSource.width / 2f, croppedSource.height / 2f)
                                }
                                val rendered = if (matrix.isIdentity) croppedSource
                                else Bitmap.createBitmap(croppedSource, 0, 0, croppedSource.width, croppedSource.height, matrix, true)
                                    .also { if (it !== croppedSource) croppedSource.recycle() }
                                bitmapToRecycle = rendered
                                val outputStream = resolver.openOutputStream(documentUri)
                                    ?: error("无法打开目标 URI 的输出流")
                                outputStream.use { stream ->
                                    val compressFormat = when (format) {
                                        ExportFormat.PNG -> Bitmap.CompressFormat.PNG
                                        ExportFormat.JPEG -> Bitmap.CompressFormat.JPEG
                                    }
                                    val ok = rendered.compress(compressFormat, 95, stream)
                                    if (!ok) error("图片编码失败")
                                }
                            } finally {
                                if (!bitmapToRecycle.isRecycled) bitmapToRecycle.recycle()
                            }
                            completed = true
                            successCount++
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (innerError: Throwable) {
                            // One bad image shouldn't kill the whole
                            // batch — log and continue. The final
                            // error message below summarizes how
                            // many landed and how many failed.
                            Log.w(
                                "PockRef",
                                "exportBatch: failed to write ${image.name}: ${innerError.message}",
                            )
                            failCount++
                        } finally {
                            if (!completed) deleteIfPresent(documentUri)
                        }
                    }
                    if (failCount > 0) {
                        mainVm.reportError("批量导出完成: ${successCount} 张成功, ${failCount} 张失败")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Throwable) {
                // V3: include the authority in the error message
                // so the user can tell which provider failed
                // (com.android.providers.media for /Documents,
                // com.google.android.apps.docs.storage for Drive,
                // etc.) without having to dig through logcat.
                val auth = treeUri.authority
                mainVm.reportError(
                    "批量导出失败 [provider=$auth]: " +
                        "${error.message ?: error.javaClass.simpleName}",
                    error,
                )
                android.util.Log.w(
                    "PockRefExport",
                    "batch top-level error: ${error.javaClass.simpleName}: ${error.message}",
                    error,
                )
            } finally {
                mainVm.setBusy(false)
            }
        }
    }

    fun commitCrop() {
        val state = mainVm._uiState.value
        val cropId = state.cropImageId ?: return
        val cropRect = state.cropRect
        if (!cropRect.isValid()) { cancelCrop(); return }
        val image = state.images.find { it.id == cropId } ?: return

        val cropPixelW = (cropRect.cropWidth * image.intrinsicWidth).toInt()
        val cropPixelH = (cropRect.cropHeight * image.intrinsicHeight).toInt()
        if (cropPixelW <= 0 || cropPixelH <= 0) { cancelCrop(); return }

        // Non-destructive crop: instead of modifying the
        // bitmap pixels, store the crop rect on the
        // SceneImage. The original pixel data is preserved
        // so the user can re-adjust or remove the crop
        // later. The display renderer (drawSceneImage)
        // applies the crop rect as a clip/mask at draw
        // time. The display size is adjusted to match the
        // cropped aspect ratio.
        val oldDisplayW = image.displaySize.width
        val oldDisplayH = image.displaySize.height
        // V_NOW (2026-06-11): use the PIXEL-SPACE aspect
        // ratio of the crop, not the normalized
        // cropWidth/cropHeight ratio. [cropWidth] and
        // [cropHeight] are in 0..1 normalized space, so
        // their ratio is NOT the visual aspect ratio of
        // the cropped pixels. For a 1:1 crop on a 16:9
        // image, [withAspect] returns a normalized rect
        // whose cropWidth/cropHeight ratio is 0.5625 (a
        // vertical letterbox column) — the pixel-space
        // aspect is 1.0. Using 0.5625 here caused the
        // new displaySize to be 0.5625:1 instead of 1:1,
        // so [drawSceneImage] would non-uniformly stretch
        // the square crop into a tall narrow box.
        val imgAspect = if (image.intrinsicHeight > 0)
            image.intrinsicWidth.toFloat() / image.intrinsicHeight.toFloat()
        else 1f
        val cropAspect = (cropRect.cropWidth / cropRect.cropHeight) * imgAspect
        val newDisplayW: Float
        val newDisplayH: Float
        if (oldDisplayW / oldDisplayH > cropAspect) {
            newDisplayH = oldDisplayH
            newDisplayW = oldDisplayH * cropAspect
        } else {
            newDisplayW = oldDisplayW
            newDisplayH = oldDisplayW / cropAspect
        }
        // If cropRect covers the full image (0,0,1,1),
        // store null to indicate "no crop" — this lets
        // the user remove a previous crop by dragging
        // the handles back to the edges.
        val storedCrop = if (cropRect.left <= 0.001f && cropRect.top <= 0.001f &&
            cropRect.right >= 0.999f && cropRect.bottom >= 0.999f) null else cropRect
        val nativeCrop = org.json.JSONObject().put("type", "crop").put("imageId", cropId)
            .put("cropRect", org.json.JSONObject().put("left", cropRect.left).put("top", cropRect.top)
                .put("right", cropRect.right).put("bottom", cropRect.bottom))
            .put("policy", org.json.JSONObject().put("globalImageLock", state.globalImageLock)
                .put("requiresGroupFlattening", state.requiresGroupFlattening)
                .put("editingGroupId", state.editingGroupId ?: org.json.JSONObject.NULL))
        mainVm.mutateScene(nativeCommand = nativeCrop) {
            copy(
                images = images.map { img ->
                    if (img.id != cropId) img else img.copy(
                        cropRect = storedCrop,
                        displaySize = Size2D(newDisplayW, newDisplayH),
                    )
                },
            )
        }
        mainVm._uiState.update {
            it.copy(cropImageId = null, cropRect = CropRect(), cropAspect = CropAspect.FREE, cropRotation = 0f)
        }
    }

    fun onOpenScene(uri: Uri, dropRecentOnFailure: Boolean = false) {
        val state = mainVm._uiState.value
        if (state.isBusy || state.isSaving || state.showBatchOptimizeConfirm || state.batchOptimizeState.isRunning) return
        requestSceneTransition(SceneToOpen(uri, dropRecentOnFailure))
    }

    fun onCloseScene() = requestSceneTransition()

    private fun requestSceneTransition(sceneToOpen: SceneToOpen? = null) {
        if (mainVm._uiState.value.isSaving) return
        mainVm._uiState.update { if (it.model3DEdit == null) it else it.copy(model3DEdit = null) }
        sceneToOpenAfterConfirmation = sceneToOpen
        if (mainVm.hasUnsavedChanges) {
            mainVm._uiState.update { it.copy(showUnsavedChangesDialog = true) }
        } else {
            completeSceneTransition()
        }
    }

    private fun completeSceneTransition() {
        val sceneToOpen = sceneToOpenAfterConfirmation
        sceneToOpenAfterConfirmation = null
        if (sceneToOpen == null) closeScene() else loadScene(sceneToOpen.uri, sceneToOpen.dropRecentOnFailure)
    }

    fun onUnsavedDialogSave() {
        mainVm._uiState.update { it.copy(showUnsavedChangesDialog = false) }
        val uri = mainVm.currentSceneUri
        if (uri == null) {
            mainVm._uiState.update { it.copy(triggerSaveAsFromDialog = true, pendingCloseAfterSave = true) }
            return
        }
        mainVm._uiState.update { it.copy(pendingCloseAfterSave = true) }
        mainVm.viewModelScope.launch {
            val success = performSave(uri, truncate = true)
            if (success) {
                finishPendingClose(true)
            } else if (!mainVm._uiState.value.showBatchOptimizeConfirm) {
                // V_NOW (user bug report — "保存完成后未保存的更改弹窗
                // 一直显示"): [performSave] returns `false` in TWO
                // distinct cases and the old code treated both as
                // "save failed, re-show the unsaved-changes dialog":
                //
                //   (a) Real failure — disk full, write threw, etc.
                //       Re-showing the dialog is correct: the user's
                //       data is unsaved, they need to know.
                //
                //   (b) Pending the batch-optimize-confirm prompt.
                //       When [ImageOptimizer.saveOptimizeConfig] finds
                //       images that exceed [minCompressThreshold],
                //       [performSave] flips
                //       `showBatchOptimizeConfirm = true` and returns
                //       false WITHOUT actually writing — it's a
                //       "save is queued, waiting for the user's
                //       yes/no on the optimize dialog" state, not a
                //       failure. Re-showing the unsaved-changes
                //       dialog on top of (or before the user even sees)
                //       the optimize-confirm dialog is what produced
                //       the "stuck on the unsaved-changes dialog"
                //       symptom the user reported.
                //
                // Differentiate via [showBatchOptimizeConfirm]: if
                // it's set, we're in case (b) — leave the
                // unsaved-changes dialog hidden, the user will
                // resolve the optimize-confirm flow instead.
                // Otherwise we're in case (a) — re-show the
                // dialog as before.
                finishPendingClose(false)
            }
        }
    }

    fun onUnsavedDialogDiscard() {
        mainVm._uiState.update { it.copy(showUnsavedChangesDialog = false) }
        completeSceneTransition()
    }

    fun onUnsavedDialogCancel() {
        sceneToOpenAfterConfirmation = null
        mainVm._uiState.update { it.copy(showUnsavedChangesDialog = false) }
    }

    private fun closeScene() {
        mainVm.invalidateSceneOperations()
        mainVm.undoStack.clear()
        mainVm.redoStack.clear()
        mainVm.currentSceneUri = null
        mainVm.codec.release()
        mainVm.autoSaveManager.clearRecoveryBackups()
        mainVm.recoverySessionManager.resetSession()
        // V_NOW (follow-up after "1 min never fires"
        // bug): the previous version of this function
        // also reset `mainVm.lastAutoSaveSnapshotHash =
        // ""` here. That in-memory field was the
        // auto-save loop's `hasContentChanged` source.
        // It's been removed — the auto-save content-
        // change decision now lives in
        // [AutoSaveManager.autoSave]'s SHA-256 hash
        // compare, which reads the live [uiState.value]
        // on every tick and doesn't depend on a per-
        // [uiState.update] notification path.
        // [AutoSaveManager.clearAutoSaveState] (above)
        // already wipes the durable
        // [KEY_LAST_CONTENT_HASH] + [KEY_LAST_SAVE_TS],
        // which is what the next-loop-tick SHA-256
        // compare uses as its baseline.
        mainVm.isImportedPurFile = false
        mainVm.lastSaveSnapshotHash = ""
        // Reuse the last preset the user picked, so closing one scene and
        // starting the next keeps the canvas on the same colour.
        val defaultBg = mainVm.appPrefs.defaultBackgroundPreset.color
        mainVm._uiState.update {
            it.copy(
                // Closing the scene leaves the canvas empty but the
                // counter-1 still represents the last auto-name we
                // handed out; +1 is the natural "next" name when the
                // user imports the next batch of images.
                sceneName = SceneNaming.nextUntitled(mainVm.untitledCounter + 1),
                backgroundColor = defaultBg,
                backgroundCustomColor = defaultBg,
                showBackgroundPicker = false,
                settingsSheetOpen = false,
                pendingCloseAfterSave = false,
                images = emptyList(),
                groups = emptyList(),
                requiresGroupFlattening = false,
                editingGroupId = null,
                markupStrokes = emptyList(),
                markupTexts = emptyList(),
                markupLayers = listOf(com.pockref.app.model.MarkupLayer()),
                activeMarkupLayerId = com.pockref.app.model.MarkupDocument.DEFAULT_LAYER_ID,
                selectedMarkupLayerIds = emptySet(),
                markupSourceMetadata = null,
                markupCompatibilityWarning = null,
                watermark = null,
                watermarkSheetOpen = false,
                markupVisible = true,
                markupModeActive = false,
                draftMarkupStroke = null,
                markupSessionBaseStrokes = null,
                markupSessionBaseTexts = null,
                pendingMarkupTextPosition = null,
                pendingMarkupTextValue = "",
                pendingMarkupTextFontSize = 80f,
                editingMarkupTextId = null,
                selectedImageId = null,
                selectedImageIds = emptySet(),
                selectedGroupIds = emptySet(),
                posterizeControlsVisible = false,
                posterizeLevels = null,
                posterizeTargetImageIds = emptySet(),
                lockRetainedHdImageId = null,
                canUndo = false,
                canRedo = false,
                canvasScale = 1f,
                canvasOffset = Offset.Zero,
                fittedImageId = null,
                cropImageId = null,
            )
        }
        mainVm.coreCoordinator.reset()
    }

    fun clearSaveAsTrigger() {
        mainVm._uiState.update { it.copy(triggerSaveAsFromDialog = false) }
    }

    fun requestSaveScene() {
        val state = mainVm._uiState.value
        if (state.isBusy || state.isSaving || state.showBatchOptimizeConfirm || state.pendingSaveSceneLaunch) return
        if (mainVm.currentSceneUri != null) {
            saveSceneDirect()
            return
        }
        val defaultName = state.sceneName
            .ifBlank { "Untitled" }
            .let { if (it.endsWith(".pur")) it else "$it.pur" }
        mainVm._uiState.update {
            it.copy(
                showSaveSceneNameDialog = true,
                pendingSaveSceneName = defaultName,
                pendingSaveSceneLaunch = false,
            )
        }
    }

    fun confirmSaveSceneName(name: String) {
        val finalName = name.trim().ifBlank { "Untitled" }
            .let { if (it.endsWith(".pur")) it else "$it.pur" }
        mainVm._uiState.update {
            it.copy(
                showSaveSceneNameDialog = false,
                pendingSaveSceneName = finalName,
                pendingSaveSceneLaunch = true,
            )
        }
    }

    fun dismissSaveSceneNameDialog() {
        sceneToOpenAfterConfirmation = null
        mainVm._uiState.update {
            it.copy(
                showSaveSceneNameDialog = false,
                pendingSaveSceneLaunch = false,
                pendingCloseAfterSave = false,
            )
        }
    }

    fun consumePendingSaveSceneLaunch() {
        mainVm._uiState.update { it.copy(pendingSaveSceneLaunch = false) }
    }

    fun updateCanvasViewport(width: Float, height: Float, originInWindow: Offset? = null) {
        val safeWidth = width.coerceAtLeast(0f)
        val safeHeight = height.coerceAtLeast(0f)
        mainVm._uiState.update { state ->
            val current = state.canvasViewportSize
            val origin = originInWindow ?: state.canvasOriginInWindow
            if (current.width == safeWidth && current.height == safeHeight && state.canvasOriginInWindow == origin) {
                state
            } else {
                state.copy(canvasViewportSize = Size2D(safeWidth, safeHeight), canvasOriginInWindow = origin)
            }
        }
    }

    fun setSceneName(value: String) {
        mainVm._uiState.update { it.copy(sceneName = value) }
    }

    private fun PockRefScene.toLegacyPngScene() = copy(
        images = images.map { image ->
            val imgBytes = mainVm.resolveImageBytes(image)
            val pngBytes = if (image.mimeType == "image/png") {
                imgBytes
            } else {
                val bitmap = BitmapFactory.decodeByteArray(imgBytes, 0, imgBytes.size)
                    ?: error("Unable to decode ${image.name}")
                ByteArrayOutputStream().use { buffer ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer)
                    bitmap.recycle()
                    buffer.toByteArray()
                }
            }
            image.copy(
                imageBytes = pngBytes, mimeType = "image/png", imageByteOffset = -1, imageByteLength = 0,
                sourcePath = null, sourceOffset = 0L, sourceLength = 0L, sourceHash = null,
            )
        }
    )

    /**
     * Export the entire canvas as a single PNG image with transparent
     * background. Computes the bounding box of all images, creates a
     * bitmap of that size, and renders every image at its canvas
     * position with full transform support (scale, rotation, flips).
     */
    /**
     * Export the entire canvas as a single PNG image with the
     * user-chosen background mode. See
     * [com.pockref.app.model.ExportCanvasBackgroundMode] for the
     * two modes (TRANSPARENT / CANVAS_BACKGROUND). Forced to PNG
     * regardless of mode because JPEG would either ignore the
     * transparent alpha (most encoders fill opaque) or contradict
     * the user's CANVAS_BACKGROUND pick (some encoders don't honor
     * the alpha even when source has one).
     *
     * V_NOW (2026-06-16 user spec "导出画布新增背景选项"):
     * [backgroundMode] is plumbed through from the canvas-export
     * dialog via [com.pockref.app.ui.PockRefAction.ConfirmExportCanvas].
     * When CANVAS_BACKGROUND is selected, we fill the canvas
     * bitmap with [PockRefUiState.backgroundColor] (the same
     * colour the user sees on the screen via
     * [com.pockref.app.ui.PureRefApp]'s `Modifier.background(state.backgroundColor)`)
     * before Pass 2 starts drawing images. The fill is a single
     * [android.graphics.Canvas.drawColor] call — `O(W*H)` for
     * the export canvas, which is negligible relative to the
     * existing two-pass decode work.
     */
    fun exportCanvas(
        uri: Uri,
        backgroundMode: com.pockref.app.model.ExportCanvasBackgroundMode,
        imageIds: Set<String>? = null,
    ) {
        val state = mainVm._uiState.value
        val selectionOnly = imageIds != null
        val images = if (imageIds == null) {
            state.images
        } else {
            state.images
                .filter { it.id in imageIds }
                .sortedBy { it.zIndex }
        }
        val markupStrokes = if (!selectionOnly && state.markupVisible) {
            state.markupStrokes.filter { it.isRenderable }
        } else {
            emptyList()
        }
        val markupTexts = if (!selectionOnly && state.markupVisible) {
            state.markupTexts.filter { it.text.isNotBlank() }
        } else {
            emptyList()
        }
        val watermark = state.watermark?.takeIf { it.enabled && it.imageBytes.isNotEmpty() }
        val watermarkOnly = images.isEmpty() && markupStrokes.isEmpty() && markupTexts.isEmpty() && watermark != null
        if (images.isEmpty() && markupStrokes.isEmpty() && markupTexts.isEmpty() && watermark == null) {
            if (selectionOnly) {
                mainVm.reportError("没有可导出的选中图片")
            }
            return
        }

        mainVm.viewModelScope.launch {
            mainVm.setBusy(true)
            try {
                withContext(Dispatchers.IO) {
                    // V_NOW (2026-06-08 user feedback "13MB 文件导出后
                    // 只有 791KB 且图片不完整"): the previous
                    // implementation called BitmapFactory.decodeByteArray
                    // on every image in a first pass WITHOUT
                    // inSampleSize, then held all decoded bitmaps in
                    // a list while creating an 8192px-target canvas.
                    // For a 13MB .pur with 10+ high-res references
                    // (each 4K ~64MB ARGB_8888 after decode) plus a
                    // 8192² ARGB_8888 canvas (~256MB), the total
                    // exceeded the Android heap and decode threw
                    // OutOfMemoryError — but the per-image try/catch
                    // in the render pass silently swallowed it, so
                    // the user saw a partial export.
                    //
                    // The fix is a two-pass design:
                    //   Pass 1 — inJustDecodeBounds only (no pixel
                    //            allocation), compute the bounding
                    //            box in canvas space.
                    //   Pass 2 — stream-decode each image with
                    //            inSampleSize tuned to its
                    //            target render size, draw it, then
                    //            immediately recycle the bitmap so
                    //            at most one source bitmap is live
                    //            at any moment. The export canvas
                    //            is also capped at 4096px (down
                    //            from 8192) so the canvas itself
                    //            stays under ~64MB ARGB_8888.

                    // -----------------------------------------------------------------
                    // Pass 1: probe sizes, compute bounding box. No pixel decode.
                    // -----------------------------------------------------------------
                    data class ProbeInfo(
                        val image: SceneImage,
                        val byteSize: Int,
                        val intrinsicW: Int,
                        val intrinsicH: Int,
                    )

                    val probes = mutableListOf<ProbeInfo>()
                    var minX = Float.MAX_VALUE
                    var minY = Float.MAX_VALUE
                    var maxX = -Float.MAX_VALUE
                    var maxY = -Float.MAX_VALUE
                    fun includeExportBounds(x: Float, y: Float) {
                        if (!x.isFinite() || !y.isFinite()) return
                        if (x < minX) minX = x
                        if (y < minY) minY = y
                        if (x > maxX) maxX = x
                        if (y > maxY) maxY = y
                    }

                    for (image in images) {
                        val bytes = mainVm.resolveImageBytes(image)
                        val bounds = BitmapFactory.Options().apply {
                            inJustDecodeBounds = true
                        }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                            if (selectionOnly) {
                                error("无法解码选中的图片: ${image.name}")
                            }
                            continue
                        }
                        probes += ProbeInfo(
                            image = image,
                            byteSize = bytes.size,
                            intrinsicW = bounds.outWidth,
                            intrinsicH = bounds.outHeight,
                        )

                        // V_NOW (2026-06-09 bug fix "导出画布图片
                        // 尺寸不对 + 不是原始分辨率"):
                        // Pass 1's bbox math runs in **DISPLAY
                        // coordinates** (= on-screen layout
                        // positions and sizes). A uniform
                        // exportDensity factor (computed after
                        // this loop) scales the entire canvas
                        // up to accommodate intrinsic resolution
                        // rendering. This ensures layout
                        // positions match the screen exactly
                        // (no per-image coordinate conversion)
                        // while each image is rendered at its
                        // original photo resolution.
                        //
                        // Previous approaches and why they failed:
                        // 1. Display coords only: canvas =
                        //    screen layout size, but images
                        //    rendered at displaySize resolution
                        //    → "分辨率被压缩"
                        // 2. Intrinsic coords: images at
                        //    original resolution, but
                        //    center.x / displayScaleX uses a
                        //    PER-IMAGE scale factor for position
                        //    conversion. When images have
                        //    different displayScales, relative
                        //    positions are distorted →
                        //    "图片尺寸不对 / 布局错乱"
                        //
                        // The correct approach: display coords
                        // for ALL positions (center, bbox) +
                        // uniform exportDensity that scales the
                        // ENTIRE canvas up. This is like
                        // rendering a webpage at 2×/3× for a
                        // Retina display — the LOGICAL layout
                        // is identical to the screen, but the
                        // PIXEL dimensions are larger.
                        //
                        // exportDensity = max(intrinsicWidth_i
                        //   / displaySize.width_i) across all
                        // images. This ensures the most-
                        // scaled-down image gets its full
                        // intrinsic resolution. Other images
                        // are rendered at
                        //   displaySize × exportDensity
                        // which is ≥ their intrinsicWidth,
                        // so they also get full resolution.
                        val w = image.displaySize.width * image.scale
                        val h = image.displaySize.height * image.scale
                        val cx = image.center.x
                        val cy = image.center.y
                        val corners = floatArrayOf(
                            -w / 2f, -h / 2f,
                             w / 2f, -h / 2f,
                             w / 2f,  h / 2f,
                            -w / 2f,  h / 2f,
                        )
                        // Apply rotation
                        val rad = Math.toRadians(image.rotationDegrees.toDouble()).toFloat()
                        val cos = kotlin.math.cos(rad)
                        val sin = kotlin.math.sin(rad)
                        for (i in 0 until 4) {
                            val x = corners[i * 2]
                            val y = corners[i * 2 + 1]
                            val rx = x * cos - y * sin + cx
                            val ry = x * sin + y * cos + cy
                            if (rx < minX) minX = rx
                            if (ry < minY) minY = ry
                            if (rx > maxX) maxX = rx
                            if (ry > maxY) maxY = ry
                        }
                    }

                    markupStrokes.forEach { stroke ->
                        expandMarkupStrokeBounds(stroke, ::includeExportBounds)
                    }
                    markupTexts.forEach { item ->
                        expandMarkupTextBounds(item, ::includeExportBounds)
                    }

                    if (minX == Float.MAX_VALUE || minY == Float.MAX_VALUE ||
                        maxX == -Float.MAX_VALUE || maxY == -Float.MAX_VALUE
                    ) {
                        if (watermarkOnly) {
                            minX = 0f
                            minY = 0f
                            maxX = state.canvasViewportSize.width.coerceAtLeast(1f)
                            maxY = state.canvasViewportSize.height.coerceAtLeast(1f)
                        } else {
                            Log.w("ExportCanvas", "no images decoded; aborting")
                            return@withContext
                        }
                    }

                    // V_NOW (2026-06-08 user feedback "导出的画布图片
                    // 显示不全"): add a 4px safety padding (was 1px)
                    // so images that sit flush against the bbox edge
                    // are not clipped when the canvas integer-size
                    // round-down happens below. 1px is mathematically
                    // enough but leaves zero room for any rounding
                    // error in the rotation math; 4px is a robust
                    // margin that still looks tight.
                    val padding = 4f
                    minX -= padding
                    minY -= padding
                    maxX += padding
                    maxY += padding

                    // V_NOW (2026-06-08 user feedback "第 10 张图
                    // 缺失 / 显示不全"): use roundToInt() instead of
                    // toInt(). The previous floor-truncation could
                    // lose up to 1 row of pixels for the bottommost
                    // (or rightmost) image — i.e. the user saw the
                    // last image half-cut because the canvas was
                    // sized 1px shorter than the bbox.
                    val canvasWidth = (maxX - minX).roundToInt().coerceAtLeast(1)
                    val canvasHeight = (maxY - minY).roundToInt().coerceAtLeast(1)

                    // V_NOW (2026-06-09 bug fix "导出画布图片
                    // 尺寸不对 + 不是原始分辨率"):
                    // Compute a UNIFORM exportDensity that scales
                    // the display-coordinate canvas up so each
                    // image can be rendered at its original photo
                    // resolution. exportDensity = max ratio of
                    // intrinsic-to-display across all images.
                    // This is like a Retina/HiDPI scale factor —
                    // the LOGICAL layout (in points) matches the
                    // screen exactly, but the PIXEL dimensions
                    // are larger to accommodate full-resolution
                    // rendering.
                    var exportDensity = 1f
                    for (probe in probes) {
                        val img = probe.image
                        if (img.displaySize.width > 0f && img.displaySize.height > 0f) {
                            val ratioX = img.intrinsicWidth.toFloat() / img.displaySize.width
                            val ratioY = img.intrinsicHeight.toFloat() / img.displaySize.height
                            exportDensity = maxOf(exportDensity, ratioX, ratioY)
                        }
                    }

                    // V_NOW (2026-06-08 user feedback "导出图片
                    // 清晰度不足"): raise the canvas cap from 4096
                    // to 8192 so the export keeps close to the
                    // source resolution for typical reference
                    // boards. 8192² ARGB_8888 = 256MB, but the
                    // two-pass stream-decode design below keeps
                    // peak heap at ~1 source bitmap + the canvas
                    // (~128MB worst case) — fits the standard
                    // 256MB Android heap. The cap only kicks in
                    // when the scene's actual bbox exceeds 8192,
                    // in which case we scale down uniformly.
                    // V_NOW (2026-06-09 user spec "导出画布选项 —
                    // 无尺寸上限"): the cap is now user-toggleable
                    // via the canvas-export dialog. `null` =
                    // unlimited — canvas sizes to actual bbox
                    // regardless of size (can OOM on small-heap
                    // devices; the dialog warns before letting
                    // the user pick this). Default8192 preserves
                    // the pre-feature behaviour for callers that
                    // don't set [PockRefUiState.exportCanvasMaxDim].
                    // Selected-image canvas export is always PNG/lossless,
                    // but it must remain within a device-safe pixel budget.
                    // Full-resolution source files are still available through
                    // the separate "逐张导出原始图像" mode.
                    val runtime = Runtime.getRuntime()
                    val selectedCanvasSafeDim = if (selectionOnly) {
                        selectedCanvasSafeMaxDim(
                            maxMemoryBytes = runtime.maxMemory(),
                            usedHeapBytes = runtime.totalMemory() - runtime.freeMemory(),
                        )
                    } else {
                        0
                    }
                    val maxDim = if (selectionOnly) {
                        val requestedMaxDim = state.exportCanvasMaxDim
                        selectedCanvasSafeDim.also { safeDim ->
                            Log.i(
                                "ExportCanvas",
                                "selected canvas maxDim=$safeDim requested=$requestedMaxDim",
                            )
                        }.let { safeDim ->
                            requestedMaxDim?.let { minOf(it, safeDim) } ?: safeDim
                        }
                    } else {
                        state.exportCanvasMaxDim
                    }
                    val selectedSourceTargetDim = if (selectionOnly) {
                        selectedCanvasSourceTargetDim(
                            maxMemoryBytes = runtime.maxMemory(),
                            usedHeapBytes = runtime.totalMemory() - runtime.freeMemory(),
                        )
                    } else {
                        0
                    }
                    // V_NOW (2026-06-09): scale accounts for
                    // exportDensity. The canvas pixel dimensions
                    // = displayBbox × exportDensity × scale.
                    // exportDensity scales the canvas up from
                    // display coords to accommodate intrinsic
                    // resolution; scale optionally shrinks it
                    // back down if maxDim is exceeded.
                    val scale = when {
                        maxDim == null -> 1f
                        canvasWidth * exportDensity > maxDim || canvasHeight * exportDensity > maxDim ->
                        maxDim.toFloat() / maxOf(canvasWidth * exportDensity, canvasHeight * exportDensity)
                        else -> 1f
                    }

                    // V_NOW (2026-06-08 user feedback "导出图不清
                    // 晰 / 没有原图画质"): the previous cap
                    // let a single image with intrinsic > 8192
                    // get decoded at full intrinsic (e.g. 8000²
                    // ARGB_8888 = 256MB), which OOM'd on phones
                    // with a 256MB heap. Cap per-image target at
                    // 4096 — visually identical to the original
                    // for desktop / reference-board viewing, and
                    // keeps the per-image source bitmap at ≤64MB
                    // so we stay safely under the heap (canvas
                    // 64MB + source 64MB = 128MB peak).
                    val maxImageDim = if (selectionOnly) {
                        selectedSourceTargetDim
                    } else if (maxDim == null) {
                        Int.MAX_VALUE
                    } else {
                        4096
                    }

                    // V_NOW (2026-06-09): canvas pixel size =
                    // display bbox × exportDensity × scale.
                    // exportDensity scales the canvas up from
                    // display coords to accommodate intrinsic
                    // resolution; scale optionally shrinks it
                    // back down if maxDim is exceeded.
                    val outputWidth = (canvasWidth * exportDensity * scale).toInt().coerceAtLeast(1)
                    val outputHeight = (canvasHeight * exportDensity * scale).toInt().coerceAtLeast(1)
                    val bitmap = try {
                        createBitmap(
                            outputWidth,
                            outputHeight,
                            Bitmap.Config.ARGB_8888,
                        )
                    } catch (_: OutOfMemoryError) {
                        val message = if (selectionOnly) {
                            "选中画布仍超出设备内存,请减少选中图片或改用逐张导出原始图像"
                        } else {
                            "导出画布内存不足"
                        }
                        error(message)
                    }
                    val canvas = android.graphics.Canvas(bitmap)
                    try {

                    // V_NOW (2026-06-16 user spec "导出画布新增背景选项"):
                    // if the user picked [ExportCanvasBackgroundMode.CANVAS_BACKGROUND]
                    // in the canvas-export dialog, pre-fill the bitmap with the
                    // current canvas background colour. The fill goes BEFORE Pass 2
                    // so the laid-out images draw on top of the colour, matching
                    // the on-screen rendering (where the background is the Box's
                    // Modifier.background and the images are children drawn after).
                    // [TRANSPARENT] mode skips the fill — the bitmap keeps its
                    // default ARGB_8888 alpha=0 (transparent) state.
                    if (backgroundMode == com.pockref.app.model.ExportCanvasBackgroundMode.CANVAS_BACKGROUND) {
                        canvas.drawColor(state.backgroundColor.toArgb())
                    }

                    // -----------------------------------------------------------------
                    // Pass 2: stream-decode with inSampleSize, draw, recycle.
                    // -----------------------------------------------------------------
                    for (probe in probes) {
                        val image = probe.image
                        // Large source images are rendered from bounded source
                        // regions. This keeps their original pixels available
                        // without allocating one huge ARGB_8888 bitmap.
                        val useSourceTiles = selectionOnly &&
                            maxOf(probe.intrinsicW, probe.intrinsicH) > maxImageDim &&
                            !image.mimeType.equals("image/gif", ignoreCase = true)
                        if (useSourceTiles) {
                            val renderedByTiles = try {
                                renderImageTilesToCanvas(
                                    canvas = canvas,
                                    image = image,
                                    intrinsicWidth = probe.intrinsicW,
                                    intrinsicHeight = probe.intrinsicH,
                                    minX = minX,
                                    minY = minY,
                                    scale = scale,
                                    exportDensity = exportDensity,
                                )
                            } catch (t: Throwable) {
                                if (t is kotlinx.coroutines.CancellationException) throw t
                                Log.e(
                                    "ExportCanvas",
                                    "tile decode failed for ${image.name}: ${t.message}",
                                )
                                throw t
                            }
                            if (renderedByTiles) continue
                        }

                        val targetW = ceil(probe.intrinsicW.toDouble() * scale)
                            .toInt().coerceAtLeast(1)
                        val targetH = ceil(probe.intrinsicH.toDouble() * scale)
                            .toInt().coerceAtLeast(1)
                        val cappedTargetW = targetW.coerceAtMost(maxImageDim)
                        val cappedTargetH = targetH.coerceAtMost(maxImageDim)
                        val sampleSize = if (selectionOnly) {
                            calculateMemorySafeSampleSize(
                                probe.intrinsicW,
                                probe.intrinsicH,
                                targetW,
                                targetH,
                            )
                        } else {
                            calculateSampleSize(
                                probe.intrinsicW, probe.intrinsicH, cappedTargetW, cappedTargetH,
                            )
                        }

                        // Re-read bytes only for the bounded full-source path.
                        val bytes = mainVm.resolveImageBytes(image)

                        val decodeOpts = BitmapFactory.Options().apply {
                            inSampleSize = sampleSize
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        val source = try {
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                        } catch (_: OutOfMemoryError) {
                            Log.e(
                                "ExportCanvas",
                                "OOM decoding id=${image.id} name=${image.name} " +
                                    "intrinsic=${probe.intrinsicW}x${probe.intrinsicH} " +
                                    "sampleSize=$sampleSize",
                            )
                            if (selectionOnly) {
                                error("选中画布导出内存不足: ${image.name}")
                            }
                            null
                        }
                        if (source == null) {
                            if (selectionOnly) {
                                error("无法解码选中的图片: ${image.name}")
                            }
                            continue
                        }

                        try {
                            // drawBitmap with filter=true performs the final
                            // bilinear resize directly into the output canvas;
                            // avoiding a second Bitmap removes the largest
                            // transient allocation in this export path.
                            renderImageToCanvas(
                                canvas = canvas,
                                image = image,
                                source = source,
                                minX = minX,
                                minY = minY,
                                scale = scale,
                                exportDensity = exportDensity,
                            )
                        } catch (t: Throwable) {
                            if (t is kotlinx.coroutines.CancellationException) throw t
                            if (selectionOnly) throw t
                            Log.e(
                                "ExportCanvas",
                                "skip img id=${image.id} name=${image.name}: " +
                                    "${t.javaClass.simpleName}: ${t.message}",
                                t,
                            )
                        } finally {
                            if (!source.isRecycled) source.recycle()
                        }
                    }

                    val markupSave = canvas.save()
                    try {
                        val factor = scale * exportDensity
                        canvas.scale(factor, factor)
                        canvas.translate(-minX, -minY)
                        SharedMarkupRenderer.draw(canvas, markupStrokes, markupTexts)
                    } finally { canvas.restoreToCount(markupSave) }

                    if (watermark != null) {
                        val watermarkBitmap = WatermarkRenderer.decode(
                            watermark.imageBytes,
                            maxDimension = 4096,
                        )
                        if (watermarkBitmap != null) {
                            try {
                                WatermarkRenderer.draw(
                                    canvas = canvas,
                                    bitmap = watermarkBitmap,
                                    watermark = watermark,
                                    bounds = android.graphics.RectF(
                                        0f,
                                        0f,
                                        outputWidth.toFloat(),
                                        outputHeight.toFloat(),
                                    ),
                                )
                            } finally {
                                if (!watermarkBitmap.isRecycled) watermarkBitmap.recycle()
                            }
                        }
                    }

                    // Write PNG to URI
                    val resolver = mainVm.contentResolver
                    resolver.openOutputStream(uri)?.use { stream ->
                        val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                        if (!ok) error("画布编码失败")
                    } ?: error("无法打开目标 URI 的输出流")

                    } finally {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Throwable) {
                mainVm.reportError("导出画布失败: ${error.message ?: error.javaClass.simpleName}", error)
            } finally {
                mainVm.setBusy(false)
            }
        }
    }

    /**
     * Render a single [image] into [canvas] as part of
     * [exportCanvas]. Extracted from the export loop so the
     * caller can `try { ... } catch (Throwable) { skip }`
     * per image — a single misconfigured image (NaN matrix
     * from a bad `image.scale` / `displaySize`, etc.) used
     * to abort the whole export, leaving the rest of the
     * scene unrendered. See [exportCanvas] for context.
     *
     * Post* in Android is right-multiplication, so the post*
     * code order here is the REVERSE of the source-space
     * order. The desired source-space order is
     * `T_c → S(scale) → S(flip) → R(rot) → T` (= center,
     * scale, flip, rotate, translate) to match the
     * on-screen pipeline in [drawSceneImage]. See
     * [exportCanvas] for the full rationale.
     */
    private fun createExportImagePaint(image: SceneImage): android.graphics.Paint {
        return android.graphics.Paint().apply {
            isAntiAlias = true
            isFilterBitmap = true
            val matrix = buildColorMatrix(image.colorAdjust)
            if (matrix != null) {
                colorFilter = android.graphics.ColorMatrixColorFilter(
                    android.graphics.ColorMatrix(matrix),
                )
            }
        }
    }

    /**
     * Render a large source image by decoding only the source regions needed
     * for each tile. The destination canvas can still be high resolution, but
     * no full-size source bitmap is ever created.
     */
    private fun renderImageTilesToCanvas(
        canvas: android.graphics.Canvas,
        image: SceneImage,
        intrinsicWidth: Int,
        intrinsicHeight: Int,
        minX: Float,
        minY: Float,
        scale: Float,
        exportDensity: Float,
    ): Boolean {
        if (intrinsicWidth <= 0 || intrinsicHeight <= 0) return false

        val crop = image.cropRect
        val cropLeft = floor((crop?.left ?: 0f).coerceIn(0f, 1f) * intrinsicWidth)
            .toInt().coerceIn(0, intrinsicWidth - 1)
        val cropTop = floor((crop?.top ?: 0f).coerceIn(0f, 1f) * intrinsicHeight)
            .toInt().coerceIn(0, intrinsicHeight - 1)
        val cropRight = ceil((crop?.right ?: 1f).coerceIn(0f, 1f) * intrinsicWidth)
            .toInt().coerceIn(cropLeft + 1, intrinsicWidth)
        val cropBottom = ceil((crop?.bottom ?: 1f).coerceIn(0f, 1f) * intrinsicHeight)
            .toInt().coerceIn(cropTop + 1, intrinsicHeight)
        val cropWidth = (cropRight - cropLeft).toFloat()
        val cropHeight = (cropBottom - cropTop).toFloat()
        val factor = exportDensity * scale
        val canvasCenterX = (image.center.x - minX) * factor
        val canvasCenterY = (image.center.y - minY) * factor
        val dstW = image.displaySize.width * image.scale * factor
        val dstH = image.displaySize.height * image.scale * factor
        if (!dstW.isFinite() || !dstH.isFinite() || dstW <= 0f || dstH <= 0f) return false

        val paint = createExportImagePaint(image)
        val overlap = 2
        val firstColumn = cropLeft / ImageTilePlanner.TILE_EDGE_PX
        val lastColumn = (cropRight - 1) / ImageTilePlanner.TILE_EDGE_PX
        val firstRow = cropTop / ImageTilePlanner.TILE_EDGE_PX
        val lastRow = (cropBottom - 1) / ImageTilePlanner.TILE_EDGE_PX

        // Verify the decoder supports this source before drawing anything. A
        // mid-export failure must not leave already-painted tiles on the canvas
        // and then fall back to a second full-image draw.
        val firstLeft = maxOf(cropLeft, firstColumn * ImageTilePlanner.TILE_EDGE_PX)
        val firstTop = maxOf(cropTop, firstRow * ImageTilePlanner.TILE_EDGE_PX)
        val firstRight = minOf(
            cropRight,
            (firstColumn + 1) * ImageTilePlanner.TILE_EDGE_PX,
        )
        val firstBottom = minOf(
            cropBottom,
            (firstRow + 1) * ImageTilePlanner.TILE_EDGE_PX,
        )
        val firstRequest = ImageTileRequest(
            key = ImageTileKey(image.id, firstColumn, firstRow),
            sourceLeft = firstLeft,
            sourceTop = firstTop,
            sourceWidth = firstRight - firstLeft,
            sourceHeight = firstBottom - firstTop,
        )
        val probeTile = mainVm.imageDecoder.decodeTile(image, firstRequest, overlap)
            ?: return false
        if (!probeTile.isRecycled) probeTile.recycle()

        canvas.withSave {
            canvas.translate(canvasCenterX, canvasCenterY)
            canvas.rotate(image.rotationDegrees)
            canvas.scale(
                if (image.flipX) -1f else 1f,
                if (image.flipY) -1f else 1f,
            )
            for (row in firstRow..lastRow) {
                for (column in firstColumn..lastColumn) {
                    val tileLeft = maxOf(cropLeft, column * ImageTilePlanner.TILE_EDGE_PX)
                    val tileTop = maxOf(cropTop, row * ImageTilePlanner.TILE_EDGE_PX)
                    val tileRight = minOf(
                        cropRight,
                        (column + 1) * ImageTilePlanner.TILE_EDGE_PX,
                    )
                    val tileBottom = minOf(
                        cropBottom,
                        (row + 1) * ImageTilePlanner.TILE_EDGE_PX,
                    )
                    if (tileRight <= tileLeft || tileBottom <= tileTop) continue

                    val request = ImageTileRequest(
                        key = ImageTileKey(image.id, column, row),
                        sourceLeft = tileLeft,
                        sourceTop = tileTop,
                        sourceWidth = tileRight - tileLeft,
                        sourceHeight = tileBottom - tileTop,
                    )
                    // Decode with a small source overlap, draw the complete
                    // expanded region, then clip it to this tile's interior.
                    // Clipping after sampling is important: cropping the source
                    // rect first would make bilinear filtering clamp at every
                    // 1024px tile edge and recreate the visible grid.
                    val decodedLeft = (tileLeft - overlap).coerceAtLeast(0)
                    val decodedTop = (tileTop - overlap).coerceAtLeast(0)
                    val decodedRight = (tileRight + overlap).coerceAtMost(intrinsicWidth)
                    val decodedBottom = (tileBottom + overlap).coerceAtMost(intrinsicHeight)
                    val tile = mainVm.imageDecoder.decodeTile(image, request, overlap)
                        ?: error("无法解码选中的图片: ${image.name}")
                    try {
                        val left = -dstW / 2f + (tileLeft - cropLeft) / cropWidth * dstW
                        val top = -dstH / 2f + (tileTop - cropTop) / cropHeight * dstH
                        val right = -dstW / 2f + (tileRight - cropLeft) / cropWidth * dstW
                        val bottom = -dstH / 2f + (tileBottom - cropTop) / cropHeight * dstH
                        val expandedLeft = -dstW / 2f +
                            (decodedLeft - cropLeft) / cropWidth * dstW
                        val expandedTop = -dstH / 2f +
                            (decodedTop - cropTop) / cropHeight * dstH
                        val expandedRight = -dstW / 2f +
                            (decodedRight - cropLeft) / cropWidth * dstW
                        val expandedBottom = -dstH / 2f +
                            (decodedBottom - cropTop) / cropHeight * dstH
                        canvas.withSave {
                            canvas.clipRect(left, top, right, bottom)
                            canvas.drawBitmap(
                                tile,
                                android.graphics.Rect(0, 0, tile.width, tile.height),
                                android.graphics.RectF(
                                    expandedLeft,
                                    expandedTop,
                                    expandedRight,
                                    expandedBottom,
                                ),
                                paint,
                            )
                        }
                    } finally {
                        if (!tile.isRecycled) tile.recycle()
                    }
                }
            }
        }
        return true
    }

    private fun renderImageToCanvas(
        canvas: android.graphics.Canvas,
        image: SceneImage,
        source: android.graphics.Bitmap,
        minX: Float,
        minY: Float,
        scale: Float,
        exportDensity: Float,
    ) {
        val paint = createExportImagePaint(image)

        // V_NOW (2026-06-09 bug fix "导出画布图片尺寸不对 +
        // 不是原始分辨率"):
        // The export pipeline uses display coordinates for layout
        // positions and a uniform exportDensity to scale the canvas
        // up to accommodate intrinsic resolution rendering.
        //
        // [minX/minY] are in display coordinates (Pass 1 uses
        // image.center.x directly, no per-image displayScaleX
        // conversion). [exportDensity] is a UNIFORM factor
        // (= max intrinsicWidth/displaySize.width across all
        // images) that scales the entire canvas up from display
        // coords to pixel coords, like a Retina/HiDPI factor.
        //
        // [dstW/dstH] = displaySize × image.scale × exportDensity.
        // For the image with the highest intrinsic/display ratio,
        // dstW = intrinsicWidth × image.scale — full original
        // resolution. For other images, dstW ≥ intrinsicWidth
        // (the source is at intrinsic resolution, so any extra
        // upscale beyond intrinsicWidth just bilinearly expands
        // without adding detail, but doesn't lose any either).
        val canvasCenterX = (image.center.x - minX) * exportDensity * scale
        val canvasCenterY = (image.center.y - minY) * exportDensity * scale
        val dstW = image.displaySize.width * image.scale * exportDensity * scale
        val dstH = image.displaySize.height * image.scale * exportDensity * scale
        // Apply non-destructive crop: only draw the cropped
        // region of the source bitmap, not the full image.
        val crop = image.cropRect
        val srcRect = if (crop != null) {
            val cx = (crop.left * source.width).toInt().coerceIn(0, source.width - 1)
            val cy = (crop.top * source.height).toInt().coerceIn(0, source.height - 1)
            val cw = ((crop.right - crop.left) * source.width).toInt().coerceIn(1, source.width - cx)
            val ch = ((crop.bottom - crop.top) * source.height).toInt().coerceIn(1, source.height - cy)
            android.graphics.Rect(cx, cy, cx + cw, cy + ch)
        } else {
            android.graphics.Rect(0, 0, source.width, source.height)
        }
        val dstRect = android.graphics.RectF(
            -dstW / 2f, -dstH / 2f, dstW / 2f, dstH / 2f,
        )

        canvas.withSave {
            canvas.translate(canvasCenterX, canvasCenterY)
            canvas.rotate(image.rotationDegrees)
            canvas.scale(
                if (image.flipX) -1f else 1f,
                if (image.flipY) -1f else 1f,
            )
            canvas.drawBitmap(source, srcRect, dstRect, paint)
        }
    }

    private fun expandMarkupStrokeBounds(
        stroke: CanvasMarkupStroke,
        include: (Float, Float) -> Unit,
    ) {
        val padding = (stroke.lineWidth / 2f).coerceAtLeast(1f)
        markupPolylines(stroke).flatten().forEach { point ->
            include(point.x - padding, point.y - padding)
            include(point.x + padding, point.y + padding)
        }
    }

    private fun expandMarkupTextBounds(
        item: CanvasMarkupText,
        include: (Float, Float) -> Unit,
    ) {
        markupTextScreenBounds(item, Offset.Zero, Offset.Zero, 1f)?.let {
            include(it.left,it.top); include(it.right,it.bottom)
        }
    }

    private fun renderMarkupStrokeToCanvas(
        canvas: android.graphics.Canvas,
        stroke: CanvasMarkupStroke,
        minX: Float,
        minY: Float,
        scale: Float,
        exportDensity: Float,
    ) {
        val save = canvas.save()
        try {
            val factor = scale * exportDensity
            canvas.scale(factor,factor); canvas.translate(-minX,-minY)
            SharedMarkupRenderer.drawStroke(canvas,stroke)
        } finally { canvas.restoreToCount(save) }
    }

    private fun renderMarkupTextToCanvas(
        canvas: android.graphics.Canvas,
        item: CanvasMarkupText,
        minX: Float,
        minY: Float,
        scale: Float,
        exportDensity: Float,
    ) {
        val save = canvas.save()
        try {
            val factor = scale * exportDensity
            canvas.scale(factor,factor); canvas.translate(-minX,-minY)
            SharedMarkupRenderer.drawText(canvas,item)
        } finally { canvas.restoreToCount(save) }
    }

}

/** Owns the one committed optimization undo directory and any in-flight replacement. */
internal class OptimizationBackupLifecycle(private val cacheDir: File) {
    internal class PendingBackup internal constructor(internal val directory: File)

    internal data class BackupSnapshot(
        val bytes: ByteArray,
        val mimeType: String?,
    )

    internal data class CommitResult(
        val accepted: Boolean,
        val currentDirectory: File?,
    )

    private val lock = Any()
    private var pendingBackup: PendingBackup? = null
    private var committedDirectory: File? = null

    fun begin(preserveCommitted: Boolean = false): PendingBackup = synchronized(lock) {
        pendingBackup?.directory?.deleteRecursively()
        pendingBackup = null

        val directory = File(cacheDir, "$DIRECTORY_PREFIX${UUID.randomUUID()}")
        if (!directory.mkdirs()) {
            throw IOException("Could not create optimization backup directory")
        }
        if (preserveCommitted) {
            try {
                committedDirectory?.listFiles()?.forEach { existingBackup ->
                    existingBackup.copyTo(File(directory, existingBackup.name))
                }
            } catch (error: Exception) {
                directory.deleteRecursively()
                throw IOException("Could not stage the current optimization backup", error)
            }
        }
        PendingBackup(directory).also { pendingBackup = it }
    }

    fun writeOriginal(
        backup: PendingBackup,
        imageId: String,
        bytes: ByteArray,
        mimeType: String,
    ): Boolean = synchronized(lock) {
        if (pendingBackup !== backup || bytes.isEmpty()) return@synchronized false

        val backupKey = imageBackupKey(imageId)
        val dataFile = File(backup.directory, "$backupKey.dat")
        val mimeFile = File(backup.directory, "$backupKey.mime")
        if (dataFile.isFile && mimeFile.isFile) return@synchronized true

        var complete = false
        try {
            dataFile.delete()
            mimeFile.delete()
            writeAtomically(dataFile, bytes)
            writeAtomically(mimeFile, mimeType.toByteArray(Charsets.UTF_8))
            complete = true
            true
        } finally {
            if (!complete) {
                dataFile.delete()
                mimeFile.delete()
            }
        }
    }

    fun commit(backup: PendingBackup): CommitResult = synchronized(lock) {
        if (pendingBackup !== backup) return@synchronized CommitResult(false, committedDirectory)

        pendingBackup = null
        val containsBackup = backup.directory.listFiles()?.any { file ->
            file.isFile && file.name.endsWith(".dat")
        } == true
        if (!containsBackup) {
            backup.directory.deleteRecursively()
            return@synchronized CommitResult(true, committedDirectory)
        }

        val previousDirectory = committedDirectory
        committedDirectory = backup.directory
        if (previousDirectory != null && previousDirectory != backup.directory) {
            previousDirectory.deleteRecursively()
        }
        CommitResult(true, committedDirectory)
    }

    fun discard(backup: PendingBackup) {
        synchronized(lock) {
            if (pendingBackup !== backup) return
            pendingBackup = null
            backup.directory.deleteRecursively()
        }
    }

    fun currentDirectory(): File? = synchronized(lock) { committedDirectory }

    fun readOriginal(directory: File, imageId: String): BackupSnapshot? = synchronized(lock) {
        val backupKey = imageBackupKey(imageId)
        val dataFile = File(directory, "$backupKey.dat")
        if (!dataFile.isFile) return@synchronized null
        val mimeFile = File(directory, "$backupKey.mime")
        BackupSnapshot(
            bytes = dataFile.readBytes(),
            mimeType = mimeFile.takeIf(File::isFile)?.readText(Charsets.UTF_8),
        )
    }

    fun consume(directory: File): Boolean = synchronized(lock) {
        if (committedDirectory != directory) return@synchronized false
        val removed = !directory.exists() || directory.deleteRecursively()
        if (removed) committedDirectory = null
        removed
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("Backup has no parent directory")
        val temporary = File.createTempFile("backup-", ".tmp", parent)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Could not finish writing optimization backup")
            }
        } finally {
            temporary.delete()
        }
    }

    private fun imageBackupKey(imageId: String): String = MessageDigest.getInstance("SHA-256")
        .digest(imageId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val DIRECTORY_PREFIX = "optimize_backup_"
    }
}

internal data class ImportedSceneMerge(
    val images: List<SceneImage>,
    val groups: List<com.pockref.app.model.SceneGroup>,
    val editingGroupId: String?,
)

/**
 * Adds imported images to the active group without leaving a split layer
 * block. This mirrors the iOS import path: valid group editing inserts the
 * new members beside the existing members and normalizes z-order; a locked
 * or stale editor is closed instead of granting the import group access.
 */
internal fun com.pockref.app.model.PockRefUiState.mergeImportedImages(
    imported: List<SceneImage>,
): ImportedSceneMerge {
    val combinedImages = images + imported
    val editingId = editingGroupId ?: return ImportedSceneMerge(
        images = combinedImages,
        groups = groups,
        editingGroupId = null,
    )
    val groupIndex = groups.indexOfFirst { it.id == editingId }
    if (groupIndex < 0 || groups[groupIndex].positionLocked) {
        return ImportedSceneMerge(
            images = combinedImages,
            groups = groups,
            editingGroupId = null,
        )
    }

    val importedIds = imported.mapTo(linkedSetOf()) { it.id }
    val originalMembers = groups[groupIndex].imageIds
        .filter { id -> images.any { it.id == id } }
        .toSet()
    val orderedExisting = images.sortedBy { it.zIndex }
    val insertionIndex = orderedExisting.indexOfLast { it.id in originalMembers }
        .let { if (it >= 0) it + 1 else orderedExisting.size }
    val ordered = orderedExisting.toMutableList().apply {
        addAll(insertionIndex.coerceIn(0, size), imported.sortedBy { it.zIndex })
    }
    val zById = ordered.mapIndexed { index, image -> image.id to index }.toMap()
    val normalizedImages = combinedImages.map { image ->
        image.copy(zIndex = zById[image.id] ?: image.zIndex)
    }
    val groupMembers = ordered
        .filter { it.id in originalMembers || it.id in importedIds }
        .map { it.id }
    val updatedGroups = groups.mapIndexed { index, group ->
        if (index == groupIndex) group.copy(imageIds = groupMembers) else group
    }
    return ImportedSceneMerge(
        images = normalizedImages,
        groups = updatedGroups,
        editingGroupId = editingId,
    )
}

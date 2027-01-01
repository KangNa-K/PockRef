package com.pockref.app.core

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.system.Os
import android.util.Log
import androidx.compose.ui.geometry.Rect
import com.pockref.app.data.ImageSourceReader
import com.pockref.app.data.PurV2SceneWriter
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import com.pockref.core.NativePatch
import com.pockref.core.NativeRect
import com.pockref.core.NativeSnapshot
import com.pockref.core.NativeTile
import com.pockref.core.RustSceneSession
import com.pockref.core.rotatedFootprint as nativeRotatedFootprint
import com.pockref.core.visibleTiles as nativeVisibleTiles
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** One serialized editing session. Import and file methods are called from Dispatchers.IO. */
class CoreRuntime(
    application: Application,
    private val resolveBytes: (SceneImage) -> ByteArray,
    private val onDiagnostic: ((String, Throwable?) -> Unit)? = null,
) : Closeable {
    private val sources = CoreSourceStore(application)
    private val mapper = SceneJsonMapper(sources, resolveBytes)
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workDirectory = File(application.cacheDir, "core_work")
    private var session: RustSceneSession? = null
    private var current: PockRefScene? = null
    private var latest: PockRefScene? = null
    private var preparedScenes: Pair<PockRefScene, PockRefScene>? = null
    private var onSourcesCompacted: (() -> Unit)? = null
    private var preparing = false
    private var prepareAgain = false
    private var closed = false
    private var revision: ULong = 0uL
    private var undoAvailable = false
    private var redoAvailable = false
    private var gestureOpen = false

    val canUndo: Boolean get() = synchronized(lock) { undoAvailable }
    val canRedo: Boolean get() = synchronized(lock) { redoAvailable }

    fun recordDiagnostic(message: String, error: Throwable? = null) = diagnostic(message, error)

    /** Listener runs on the IO worker. Publish consumePreparedSources(currentScene) on Main. */
    fun setSourceCompactionListener(listener: (() -> Unit)?) {
        synchronized(lock) { onSourcesCompacted = listener }
    }

    /** Rebase source fields onto the caller's current models, preserving newer editing changes. */
    fun consumePreparedSources(scene: PockRefScene): PockRefScene = synchronized(lock) {
        val prepared = preparedScenes ?: return@synchronized scene
        adoptPreparedSources(scene, prepared).also { preparedScenes = null }
    }

    internal fun retainModelSource(source: CoreSourceRef): CoreSourceRef = sources.importRegion(source)

    fun compactImage(image: SceneImage): SceneImage = compactImage(image, ::retainModelSource)

    private fun compactImage(
        image: SceneImage,
        retainSource: (CoreSourceRef) -> CoreSourceRef,
    ): SceneImage {
        val preview = sources.externalize(image, resolveBytes)
        val model = preview.model3D ?: return preview
        val source = retainSource(model.source)
        return if (source == model.source) preview else preview.copy(model3D = model.copy(source = source))
    }

    fun compactSources(scene: PockRefScene): PockRefScene {
        val modelSources = mutableMapOf<CoreSourceRef, CoreSourceRef>()
        val images = scene.images.map { image ->
            compactImage(image) { source -> modelSources.getOrPut(source) { retainModelSource(source) } }
        }
        scene.watermark?.let { sources.put(it.imageBytes) }
        return if (images.indices.all { images[it] === scene.images[it] }) scene else scene.copy(images = images).also {
            SceneJsonMapper.transferExtensions(scene, it)
        }
    }

    fun afterAction(
        before: PockRefScene,
        after: PockRefScene,
        gestureActive: Boolean,
        gestureCommands: List<JSONObject>? = null,
    ): PockRefScene = synchronized(lock) {
        val prepared = preparedScenes
        preparedScenes = null
        val compactBefore = prepared?.let { adoptPreparedSources(before, it) } ?: before
        val compactAfter = prepared?.let { adoptPreparedSources(after, it) } ?: after
        applyAction(compactBefore, compactAfter, gestureActive, gestureCommands)
    }

    private fun applyAction(
        before: PockRefScene,
        after: PockRefScene,
        gestureActive: Boolean,
        gestureCommands: List<JSONObject>?,
    ): PockRefScene {
        return synchronized(lock) {
            if (closed) return@synchronized after
            latest = after
            if (!gestureActive) finishGesture()
            if (sameSceneReferences(before, after) && current?.let { sameSceneReferences(it, before) } == true) {
                current = after
                return@synchronized after
            }
            if (!sourcesReady(after, before.takeIf { session != null })) {
                prepareInBackground()
                return@synchronized after
            }
            try {
                if (session == null && !sourcesReady(before, null)) {
                    Log.i("PockRefCore", "Seeding native baseline after file-source preparation")
                    ensureSession(after)
                    return@synchronized after
                }
                val active = ensureSession(before)
                if (current?.let { semanticSceneEquals(it, before) } != true) {
                    // Explicit recovery for scene replacement or an editor operation handled in Kotlin.
                    acceptSnapshot(active.synchronize(mapper.toJson(before)))
                }
                val commands = gestureCommands?.map(JSONObject::toString)
                    ?: diff(before, after)?.let { listOf(it.toString()) }
                if (commands.isNullOrEmpty()) {
                    current = after
                    return@synchronized after
                }
                if (gestureActive && !gestureOpen) startGesture(active, before)
                val patch = if (gestureActive) active.applyGestureBatch(commands)
                    else active.apply(checkNotNull(commands.singleOrNull()))
                val result = acceptPatch(before, patch)
                if (!matchesExpected(result, after, patch)) {
                    diagnostic("Rust native scene digest discrepancy after action")
                    acceptSnapshot(active.synchronize(mapper.toJson(after)))
                    current = after
                    return@synchronized after
                }
                mapper.remember(after)
                val accepted = result
                current = accepted
                latest = accepted
                accepted
            } catch (error: Exception) {
                recoverAfterFailure("afterAction", after, error)
                after
            } catch (error: LinkageError) {
                recoverAfterFailure("load native runtime", after, error)
                after
            }
        }
    }

    /** null explicitly asks the caller to run its Kotlin editing fallback. */
    fun execute(scene: PockRefScene, command: JSONObject, expected: PockRefScene? = null): PockRefScene? {
        return synchronized(lock) {
            if (closed || !sourcesReady(scene, current)) return@synchronized null
            latest = scene
            try {
                finishGesture()
                val active = ensureSession(scene)
                if (current?.let { sameSceneReferences(it, scene) } != true) {
                    acceptSnapshot(active.synchronize(mapper.toJson(scene)))
                }
                val result = acceptPatch(scene, active.apply(command.toString()))
                val accepted = result
                accepted.also { current = it; latest = it }
            } catch (error: Exception) {
                recoverAfterFailure("execute", scene, error)
                null
            } catch (error: LinkageError) {
                recoverAfterFailure("load native runtime", scene, error)
                null
            }
        }
    }

    fun undo(scene: PockRefScene): PockRefScene? = execute(scene, JSONObject().put("type", "undo"))
    fun redo(scene: PockRefScene): PockRefScene? = execute(scene, JSONObject().put("type", "redo"))

    fun moveHistory(before: PockRefScene, expected: PockRefScene, redo: Boolean): PockRefScene {
        return synchronized(lock) {
            if (closed) return@synchronized expected
            latest = expected
            finishGesture()
            try {
                val active = session
                val available = if (redo) redoAvailable else undoAvailable
                if (active == null || !available) return@synchronized recoverHistory(expected, "Native history unavailable, synchronizing Kotlin history result")
                val baseline = current
                if (baseline == null || !sameSceneReferences(baseline, before)) {
                    return@synchronized recoverHistory(expected, "Native history baseline discrepancy, synchronizing Kotlin history result")
                }
                val patch = active.apply(JSONObject().put("type", if (redo) "redo" else "undo").toString())
                val result = acceptPatch(before, patch)
                if (!matchesExpected(result, expected, patch)) {
                    return@synchronized recoverHistory(expected, "Native history result discrepancy, synchronizing Kotlin history result")
                }
                mapper.remember(expected)
                val accepted = result
                current = accepted
                latest = accepted
                accepted
            } catch (error: Exception) {
                recoverHistory(expected, "Native history failed, synchronizing Kotlin history result", error)
            } catch (error: LinkageError) {
                recoverHistory(expected, "Native history unavailable, retaining Kotlin history result", error)
            }
        }
    }

    fun beginGesture(scene: PockRefScene) {
        synchronized(lock) {
            if (closed || gestureOpen || !sourcesReady(scene, current)) return
            try { startGesture(ensureSession(scene), scene) }
            catch (error: Exception) { recoverAfterFailure("beginGesture", scene, error) }
            catch (error: LinkageError) { recoverAfterFailure("beginGesture", scene, error) }
        }
    }

    fun endGesture() {
        synchronized(lock) { finishGesture() }
    }

    /** Explicit scene load/new-board boundary. Normal accepted actions retain native history. */
    fun reset(scene: PockRefScene) {
        synchronized(lock) {
            if (closed) return
            latest = scene
            releaseSession()
            current = null
            preparedScenes = null
            mapper.beginScene(scene)
            if (!sourcesReady(scene, null)) {
                prepareInBackground()
                return
            }
            try { ensureSession(scene) }
            catch (error: Exception) { recoverAfterFailure("reset", scene, error) }
            catch (error: LinkageError) { recoverAfterFailure("reset", scene, error) }
        }
    }

    /** The Kotlin parser remains an explicit fallback. File sessions never replace the editor. */
    fun readScene(path: String, kotlinScene: PockRefScene): PockRefScene {
        return try {
            val scene = readNative(path)
            // The fallback reader also verifies the embedded model table. Avoid
            // accepting a native snapshot that dropped an editable attachment.
            check(scene.images.count { it.model3D != null } == kotlinScene.images.count { it.model3D != null })
            scene
        } catch (error: Exception) {
            diagnostic("RUST native read failed, using Kotlin scene", error)
            kotlinScene
        } catch (error: LinkageError) {
            diagnostic("RUST native library unavailable, using Kotlin scene", error)
            kotlinScene
        }
    }

    /** Call on IO. Each save owns a temporary native session with an immutable scene seed. */
    fun writeScene(scene: PockRefScene, output: File, format: String, fallback: (File) -> Unit) {
        var temporary: File? = null
        try {
            temporary = temporaryOutput(output)
            saveNative(scene, temporary, format)
            Os.rename(temporary.absolutePath, output.absolutePath)
        } catch (error: Exception) {
            diagnostic("RUST native save failed, invoking Kotlin fallback", error)
            fallback(output)
        } catch (error: LinkageError) {
            diagnostic("RUST native library unavailable, invoking Kotlin save fallback", error)
            fallback(output)
        } finally { temporary?.delete() }
    }

    fun rotatedFootprint(width: Float, height: Float, rotationDegrees: Float, fallback: () -> Size2D): Size2D {
        return try {
            val native = nativeRotatedFootprint(width, height, rotationDegrees).let { Size2D(it.width, it.height) }
            native
        } catch (error: Exception) { diagnostic("Native geometry failed, invoking Kotlin fallback", error); fallback() }
        catch (error: LinkageError) { diagnostic("Native geometry unavailable, invoking Kotlin fallback", error); fallback() }
    }

    fun decodeLevel(targetSide: Int, maximumLevel: Int, fallback: () -> Int): Int {
        if (maximumLevel < 0) return fallback()
        return try {
            val actual = com.pockref.core.planDecodeLevel(targetSide.coerceAtLeast(0).toUInt(), maximumLevel.toUInt()).toInt()
            actual
        } catch (error: Exception) { diagnostic("Native decode ladder failed, invoking Kotlin policy", error); fallback() }
        catch (error: LinkageError) { diagnostic("Native decode ladder unavailable, invoking Kotlin policy", error); fallback() }
    }

    fun visibleTiles(image: SceneImage, viewport: Rect, fallback: () -> List<NativeTile>): List<NativeTile> {
        return try {
            if (sources.preparedSource(image) == null) return fallback()
            val json = synchronized(lock) { mapper.imageToJson(image) }
            val native = nativeVisibleTiles(json, NativeRect(viewport.left, viewport.top, viewport.right, viewport.bottom))
            native
        } catch (error: Exception) { diagnostic("Native tiles failed, invoking Kotlin fallback", error); fallback() }
        catch (error: LinkageError) { diagnostic("Native tiles unavailable, invoking Kotlin fallback", error); fallback() }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            releaseSession()
            current = null
            latest = null
            preparedScenes = null
            onSourcesCompacted = null
        }
        scope.cancel()
    }

    private fun ensureSession(scene: PockRefScene): RustSceneSession {
        session?.let { return it }
        return RustSceneSession(mapper.toJson(scene)).also {
            session = it
            acceptSnapshot(it.snapshot(), scene)
            current = scene
        }
    }

    private fun acceptSnapshot(snapshot: NativeSnapshot, existing: PockRefScene? = current): PockRefScene {
        val scene = mapper.fromJson(snapshot.sceneJson, existing)
        revision = snapshot.revision
        undoAvailable = snapshot.canUndo
        redoAvailable = snapshot.canRedo
        gestureOpen = false
        current = scene
        return scene
    }

    private fun acceptPatch(scene: PockRefScene, patch: NativePatch): PockRefScene {
        if (patch.previousRevision != revision || patch.revision < patch.previousRevision) {
            diagnostic("Native revision mismatch at $revision, patch ${patch.previousRevision} -> ${patch.revision}, recovering snapshot")
            return acceptSnapshot(checkNotNull(session).snapshot())
        }
        val result = mapper.applyPatch(scene, patch)
        revision = patch.revision
        undoAvailable = patch.canUndo
        redoAvailable = patch.canRedo
        return result
    }

    private fun diff(before: PockRefScene, after: PockRefScene): JSONObject? {
        val commands = JSONArray()
        if (before.images !== after.images) {
            val old = before.images.associateBy { it.id }
            val ids = after.images.map { it.id }.toSet()
            val removed = old.keys.filter { it !in ids }
            if (removed.isNotEmpty()) commands.put(JSONObject().put("type", "removeImages").put("ids", JSONArray(removed)))
            val changed = JSONArray()
            after.images.forEach { if (old[it.id] !== it && old[it.id] != it) changed.put(mapper.imageObject(it)) }
            if (changed.length() > 0) commands.put(JSONObject().put("type", "upsertImages").put("images", changed))
            // JSON image order is persisted independently of rendering zIndex.
            if (before.images.map { it.id } != after.images.map { it.id }) {
                commands.put(JSONObject().put("type", "reorderImages").put("ids", JSONArray(after.images.map { it.id })))
            }
        }
        if (before.groups !== after.groups && before.groups != after.groups) {
            commands.put(JSONObject().put("type", "setGroups").put("groups", mapper.groupsArray(after)))
        }
        if (!sameMarkupReferences(before, after)) {
            val markup = mapper.markupObject(after)
            val command = JSONObject().put("type", "setMarkup")
            for (key in listOf("markupStrokes", "markupTexts", "markupLayers", "activeMarkupLayerId")) command.put(key, markup.get(key))
            commands.put(command)
        }
        if (!sameMetadata(before, after)) {
            val metadata = mapper.metadataObject(after)
            commands.put(JSONObject().put("type", "setMetadata").put("metadata", metadata))
        }
        return if (commands.length() == 0) null else JSONObject().put("type", "batch").put("commands", commands)
    }

    private fun matchesExpected(actual: PockRefScene, expected: PockRefScene, patch: NativePatch): Boolean {
        if (actual.images.map { it.id } != expected.images.map { it.id }) return false
        val actualImages = actual.images.associateBy { it.id }
        val expectedImages = expected.images.associateBy { it.id }
        val changed = CoreJson.arrayFrom(patch.imagesJson)
        val changedIds = (0 until changed.length()).mapTo(mutableSetOf()) {
            changed.getJSONObject(it).getString("id")
        }
        // Semantic commands can be rejected by a lock policy. Verify expected
        // changes as well as returned records so an empty patch cannot hide one.
        expected.images.forEach { image ->
            val actualImage = actualImages[image.id]
            if (actualImage !== image && actualImage != image) changedIds.add(image.id)
        }
        for (id in changedIds) {
            val a = actualImages[id] ?: return false
            val b = expectedImages[id] ?: return false
            if (!CoreJson.nearEqual(mapper.imageObject(a), mapper.imageObject(b))) return false
        }
        if (actual.groups !== expected.groups && actual.groups != expected.groups &&
            !CoreJson.nearEqual(mapper.groupsArray(actual), mapper.groupsArray(expected))) return false
        if (!sameMetadata(actual, expected) &&
            !CoreJson.nearEqual(mapper.metadataObject(actual), mapper.metadataObject(expected))
        ) return false
        return sameMarkupReferences(actual, expected) ||
            CoreJson.nearEqual(mapper.markupObject(actual), mapper.markupObject(expected))
    }

    private fun sourcesReady(scene: PockRefScene, before: PockRefScene?): Boolean {
        if (scene.images !== before?.images && scene.images.any {
                sources.preparedSource(it)?.let(sources::owns) != true ||
                    it.model3D?.source?.let { source -> !sources.owns(source) } == true
            }) return false
        return scene.watermark?.let { sources.preparedSource(it.imageBytes) != null } ?: true
    }

    private fun prepareInBackground() {
        if (preparing) {
            prepareAgain = true
            return
        }
        preparing = true
        scope.launch {
            try {
                val scene = synchronized(lock) { latest } ?: return@launch
                val prepared = compactSources(scene)
                val listener = synchronized(lock) {
                    if (closed) return@synchronized null
                    val compacted = scene to prepared
                    preparedScenes = compacted
                    val target = latest?.let { adoptPreparedSources(it, compacted) }
                    if (!closed && target != null && sourcesReady(target, null)) {
                        val active = session
                        if (active == null) ensureSession(target)
                        else if (current?.let { sameSceneReferences(it, target) } != true) acceptSnapshot(active.synchronize(mapper.toJson(target)))
                        current = target
                        latest = target
                    }
                    onSourcesCompacted
                }
                listener?.invoke()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                diagnostic("Native source preparation failed, Kotlin scene retained", error)
            } catch (error: LinkageError) { diagnostic("Native source preparation could not load runtime", error) }
            finally {
                synchronized(lock) {
                    preparing = false
                    val retry = prepareAgain && !closed && latest?.let { !sourcesReady(it, null) } == true
                    prepareAgain = false
                    if (retry) prepareInBackground()
                }
            }
        }
    }

    private fun recoverAfterFailure(operation: String, scene: PockRefScene, error: Throwable) {
        diagnostic("Rust $operation failed, retaining Kotlin scene and resetting native session", error)
        releaseSession()
        current = null
        latest = scene
    }

    private fun releaseSession() {
        val old = session
        session = null
        undoAvailable = false
        redoAvailable = false
        gestureOpen = false
        revision = 0uL
        try { old?.closeSession() }
        catch (error: Exception) { diagnostic("Native session close failed", error) }
        // UniFFI AutoCloseable releases the native Arc in addition to closing the engine.
        finally {
            try { old?.close() }
            catch (error: Exception) { diagnostic("Native session resource release failed", error) }
        }
    }

    private fun readNative(path: String): PockRefScene {
        val directory = File(workDirectory, UUID.randomUUID().toString())
        check(directory.mkdirs()) { "Cannot create native scene work directory" }
        var reader: RustSceneSession? = null
        return try {
            val active = RustSceneSession("{}")
            reader = active
            val document = CoreJson.objectFrom(active.openSceneIn(path, directory.absolutePath).sceneJson)
            document.remove("sourceFiles")
            compactSources(SceneJsonMapper(sources, resolveBytes).fromJson(document.toString()))
        } finally {
            try { try { reader?.closeSession() } finally { reader?.close() } }
            finally { directory.deleteRecursively() }
        }
    }

    private fun saveNative(scene: PockRefScene, file: File, format: String) {
        val thumbnailFile = if (format == "pureRefV2") {
            check(workDirectory.isDirectory || workDirectory.mkdirs()) { "Cannot create native scene work directory" }
            File.createTempFile("native-v2-thumbnail-", ".jpg", workDirectory)
        } else null
        var writer: RustSceneSession? = null
        try {
            if (thumbnailFile != null) {
                val thumbnail = PurV2SceneWriter(workDirectory) { image ->
                    val source = sources.sourceFor(image, resolveBytes = resolveBytes)
                    // Supply a small lossless preview to the existing JPEG helper.
                    // Each decode pass opens only the image's bounded file region.
                    fun decode(options: BitmapFactory.Options): Bitmap? = ImageSourceReader.open(
                        File(source.path), source.offset.toLong(), source.length.toLong(),
                    ).buffered().use { BitmapFactory.decodeStream(it, null, options) }

                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    decode(bounds)
                    check(bounds.outWidth > 0 && bounds.outHeight > 0) { "Invalid thumbnail image bounds" }
                    val sample = generateSequence(1) { it * 2 }
                        .takeWhile { maxOf(bounds.outWidth, bounds.outHeight) / it > 96 }
                        .lastOrNull() ?: 1
                    val bitmap = checkNotNull(decode(BitmapFactory.Options().apply { inSampleSize = sample }))
                    try {
                        ByteArrayOutputStream().use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                            output.toByteArray()
                        }
                    } finally { bitmap.recycle() }
                }.thumbnailData(scene.images.sortedBy { it.zIndex })
                require(thumbnail.size in 4..1024 * 1024 &&
                    thumbnail[0] == 0xff.toByte() && thumbnail[1] == 0xd8.toByte() &&
                    thumbnail[2] == 0xff.toByte() &&
                    thumbnail[thumbnail.lastIndex - 1] == 0xff.toByte() &&
                    thumbnail.last() == 0xd9.toByte()) { "Invalid native V2 JPEG thumbnail" }
                thumbnailFile.writeBytes(thumbnail)
            }
            writer = RustSceneSession(sceneJsonForExport(scene, thumbnailFile))
            writer.save(file.absolutePath, format)
        } finally {
            try { try { writer?.closeSession() } finally { writer?.close() } }
            finally { thumbnailFile?.delete() }
        }
    }

    private fun sceneJsonForExport(scene: PockRefScene, thumbnailFile: File? = null): String = synchronized(lock) {
        val json = if (current?.let { sameSceneReferences(it, scene) } == true) mapper.toJson(scene)
        else SceneJsonMapper(sources, resolveBytes).toJson(scene)
        if (thumbnailFile == null) json else CoreJson.objectFrom(json)
            .put("nativeV2ThumbnailSource", JSONObject()
                .put("path", thumbnailFile.absolutePath)
                .put("offset", 0L)
                .put("length", thumbnailFile.length()))
            .toString()
    }

    private fun semanticSceneEquals(first: PockRefScene, second: PockRefScene): Boolean {
        val a = CoreJson.objectFrom(mapper.toJson(first))
        val b = CoreJson.objectFrom(mapper.toJson(second))
        return CoreJson.nearEqual(a, b)
    }

    private fun recoverHistory(expected: PockRefScene, message: String, error: Throwable? = null): PockRefScene {
        diagnostic(message, error)
        if (!sourcesReady(expected, null)) {
            releaseSession()
            current = null
            prepareInBackground()
            return expected
        }
        try {
            val active = session
            if (active == null) ensureSession(expected) else acceptSnapshot(active.synchronize(mapper.toJson(expected)))
            current = expected
            mapper.remember(expected)
        } catch (recoveryError: Exception) { recoverAfterFailure("history recovery", expected, recoveryError) }
        catch (recoveryError: LinkageError) { recoverAfterFailure("history recovery", expected, recoveryError) }
        return expected
    }

    private fun temporaryOutput(output: File): File = File.createTempFile(".core-", ".pur", output.absoluteFile.parentFile)

    private fun diagnostic(message: String, error: Throwable? = null) {
        Log.e("PockRefCore", message, error)
        try { onDiagnostic?.invoke(message, error) }
        catch (callbackError: Exception) { Log.e("PockRefCore", "Diagnostic callback failed", callbackError) }
    }

    private fun sameSceneReferences(a: PockRefScene, b: PockRefScene): Boolean = a === b ||
        sameElements(a.images, b.images) && sameElements(a.groups, b.groups) && sameMarkupReferences(a, b) && sameMetadata(a, b)

    private fun sameMarkupReferences(a: PockRefScene, b: PockRefScene): Boolean =
        sameElements(a.markupStrokes, b.markupStrokes) && sameElements(a.markupTexts, b.markupTexts) && sameElements(a.markupLayers, b.markupLayers) &&
            a.activeMarkupLayerId == b.activeMarkupLayerId

    private fun sameMetadata(a: PockRefScene, b: PockRefScene): Boolean = a.version == b.version && a.name == b.name &&
        a.backgroundColor == b.backgroundColor && a.backgroundColorIsPersisted == b.backgroundColorIsPersisted &&
        a.requiresGroupFlattening == b.requiresGroupFlattening && a.defaultSpacing == b.defaultSpacing && a.defaultAlignment == b.defaultAlignment &&
        a.markupSourceMetadata == b.markupSourceMetadata && a.markupCompatibilityWarning == b.markupCompatibilityWarning && a.watermark == b.watermark

    private fun adoptPreparedSources(scene: PockRefScene, prepared: Pair<PockRefScene, PockRefScene>): PockRefScene {
        val originals = prepared.first.images.associateBy { it.id }
        val compacted = prepared.second.images.associateBy { it.id }
        var changed = false
        val images = scene.images.map { image ->
            val original = originals[image.id]
            val source = compacted[image.id]
            if (original != null && source != null && source !== original && sameImageSource(image, original)) {
                changed = true
                val model = image.model3D?.let { current ->
                    source.model3D?.takeIf { current.source == original.model3D?.source }
                        ?.let { current.copy(source = it.source) } ?: current
                }
                image.copy(imageBytes = source.imageBytes, imageByteOffset = source.imageByteOffset,
                    imageByteLength = source.imageByteLength, sourcePath = source.sourcePath,
                    sourceOffset = source.sourceOffset, sourceLength = source.sourceLength, sourceHash = source.sourceHash,
                    model3D = model)
            } else image
        }
        return if (changed) scene.copy(images = images).also { SceneJsonMapper.transferExtensions(scene, it) } else scene
    }

    private fun sameImageSource(a: SceneImage, b: SceneImage): Boolean = a.imageBytes === b.imageBytes &&
        a.imageByteOffset == b.imageByteOffset && a.imageByteLength == b.imageByteLength &&
        a.sourcePath == b.sourcePath && a.sourceOffset == b.sourceOffset && a.sourceLength == b.sourceLength && a.sourceHash == b.sourceHash

    private fun <T> sameElements(a: List<T>, b: List<T>): Boolean = a === b ||
        a.size == b.size && a.indices.all { a[it] === b[it] || a[it] == b[it] }

    private fun startGesture(active: RustSceneSession, scene: PockRefScene) {
        acceptPatch(scene, active.apply(JSONObject().put("type", "beginGesture").toString()))
        gestureOpen = true
    }

    private fun finishGesture() {
        if (!gestureOpen) return
        val scene = current ?: return
        try {
            session?.let { acceptPatch(scene, it.apply(JSONObject().put("type", "endGesture").toString())) }
            gestureOpen = false
        } catch (error: Exception) { recoverAfterFailure("endGesture", scene, error) }
        catch (error: LinkageError) { recoverAfterFailure("endGesture", scene, error) }
    }

}

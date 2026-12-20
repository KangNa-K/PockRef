package com.pockref.app.core

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.model.CanvasMarkupStroke
import com.pockref.app.model.CanvasMarkupText
import com.pockref.app.model.CanvasWatermark
import com.pockref.app.model.ColorAdjust
import com.pockref.app.model.CropRect
import com.pockref.app.model.ImageAlignment
import com.pockref.app.model.MarkupLayer
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import com.pockref.app.model.WatermarkMode
import com.pockref.core.NativePatch
import com.pockref.core.RustSceneSession
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SceneJsonMapperTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "core-mapper-test-${UUID.randomUUID()}").apply { mkdirs() }
    private val store = CoreSourceStore(File(directory, "sources"))

    @After fun cleanUp() { directory.deleteRecursively() }

    @Test fun allSceneFieldsRoundTripWithoutInlineImageBytes() {
        val mapper = SceneJsonMapper(store)
        val scene = coreSampleScene()
        val json = mapper.toJson(scene)
        val document = CoreJson.objectFrom(json)
        val image = document.getJSONArray("images").getJSONObject(0)
        assertFalse(image.has("imageBytes"))
        assertFalse(image.has("imageByteOffset"))
        assertFalse(document.getJSONObject("watermark").has("imageBytes"))
        assertTrue(document.getLong("backgroundColor") >= 0)
        assertEquals(scene.backgroundColor.value.toString(), document.getString("backgroundColorValue"))
        val restored = mapper.fromJson(json)
        assertEquals(scene.backgroundColor.value, restored.backgroundColor.value)
        assertEquals(scene.groups, restored.groups)
        assertEquals(scene.markupStrokes, restored.markupStrokes)
        assertEquals(scene.markupTexts, restored.markupTexts)
        assertEquals(scene.markupLayers, restored.markupLayers)
        assertEquals(scene.markupSourceMetadata, restored.markupSourceMetadata)
        assertEquals(scene.defaultAlignment, restored.defaultAlignment)
        assertArrayEquals(scene.watermark!!.imageBytes, restored.watermark!!.imageBytes)
        val source = restored.images.single()
        assertTrue(source.imageBytes.isEmpty())
        assertArrayEquals(scene.images.single().imageBytes, store.read(source.ref()))
        assertTrue(CoreJson.equal(document, CoreJson.objectFrom(mapper.toJson(restored))))
    }

    @Test fun unknownNestedFieldsSurviveMapperHandoffAndKnownEdits() {
        val mapper = SceneJsonMapper(store)
        val document = CoreJson.objectFrom(mapper.toJson(coreSampleScene()))
        document.put("futureScene", JSONObject().put("value", "retained"))
        val image = document.getJSONArray("images").getJSONObject(0)
        image.put("futureImage", 23)
        image.getJSONObject("source").put("futureSource", "yes")
        image.getJSONObject("center").put("futureCoordinate", true)
        document.getJSONArray("markupStrokes").getJSONObject(0).put("futureStroke", "retained")
        val hydrated = mapper.fromJson(document.toString())
        val output = CoreJson.objectFrom(SceneJsonMapper(store).toJson(hydrated))
        assertTrue(CoreJson.equal(document, output))
        val edited = hydrated.copy(images = listOf(hydrated.images.single().copy(center = Offset(44f, 88f))))
        val changed = CoreJson.objectFrom(mapper.toJson(edited))
        assertEquals(23, changed.getJSONArray("images").getJSONObject(0).getInt("futureImage"))
        assertTrue(changed.getJSONArray("images").getJSONObject(0).getJSONObject("center").getBoolean("futureCoordinate"))
    }

    @Test fun incrementalCollectionPatchesRetainExtensionsAndProjectRemovalOrderUndoAndMetadataKeys() {
        val mapper = SceneJsonMapper(store)
        val base = coreSampleScene().copy(
            groups = listOf(
                SceneGroup("group-one", "One", listOf("core-image")),
                SceneGroup("group-two", "Two", listOf("core-image")),
            ),
            markupLayers = listOf(
                MarkupLayer("layer-one", "One"), MarkupLayer("layer-two", "Two"), MarkupLayer("layer-three", "Three"),
            ),
            markupStrokes = listOf(
                CanvasMarkupStroke("stroke-one", Color.Red, 4f, listOf(Offset(0f, 0f), Offset(1f, 1f)), layerId = "layer-one"),
                CanvasMarkupStroke("stroke-two", Color.Blue, 4f, listOf(Offset(2f, 2f), Offset(3f, 3f)), layerId = "layer-two"),
            ),
            markupTexts = listOf(
                CanvasMarkupText(id = "text-one", text = "One", position = Offset.Zero, layerId = "layer-one"),
                CanvasMarkupText(id = "text-two", text = "Two", position = Offset.Zero, layerId = "layer-two"),
            ),
            activeMarkupLayerId = "layer-one",
        )
        val document = CoreJson.objectFrom(mapper.toJson(base))
        document.getJSONArray("groups").getJSONObject(0).put("futureGroup", JSONObject().put("keep", true))
        document.getJSONArray("markupStrokes").getJSONObject(0).put("futureStroke", "keep")
        val initial = mapper.fromJson(document.toString())
        val initialJson = mapper.toJson(initial)
        val session = RustSceneSession(initialJson)
        try {
            val changedGroup = JSONObject().put("id", "group-one").put("name", "Renamed")
                .put("imageIds", org.json.JSONArray(listOf("core-image")))
            val changedStroke = CoreJson.objectFrom(initialJson).getJSONArray("markupStrokes").getJSONObject(0)
                .let(CoreJson::copy).put("lineWidth", 9f)
            val reversedLayers = CoreJson.objectFrom(initialJson).getJSONArray("markupLayers")
            val layers = JSONArray().put(reversedLayers.getJSONObject(2)).put(reversedLayers.getJSONObject(0))
            val texts = JSONArray().put(CoreJson.objectFrom(initialJson).getJSONArray("markupTexts").getJSONObject(0))
            val command = JSONObject().put("type", "batch").put("commands", org.json.JSONArray()
                .put(JSONObject().put("type", "setGroups").put("groups", org.json.JSONArray().put(changedGroup)))
                .put(JSONObject().put("type", "setMarkup").put("markupStrokes", org.json.JSONArray()
                    .put(changedStroke)).put("markupTexts", texts).put("markupLayers", layers)
                    .put("activeMarkupLayerId", "layer-three"))
                .put(JSONObject().put("type", "setMetadata").put("metadata", JSONObject()
                    .put("name", "Changed scene").put("futureSceneSetting", JSONObject().put("enabled", true)))))
            val patch = session.apply(command.toString())
            val groupDelta = CoreJson.objectFrom(patch.groupsJson!!)
            assertEquals(1, groupDelta.getJSONArray("upsert").length())
            assertEquals("group-one", groupDelta.getJSONArray("upsert").getJSONObject(0).getString("id"))
            assertTrue(groupDelta.getJSONArray("upsert").getJSONObject(0).getJSONObject("futureGroup").getBoolean("keep"))
            assertEquals(listOf("group-two"), strings(groupDelta.getJSONArray("removedIds")))
            assertEquals(listOf("group-one"), strings(groupDelta.getJSONArray("order")))
            val markupDelta = CoreJson.objectFrom(patch.markupJson!!)
            assertEquals(1, markupDelta.getJSONObject("markupStrokes").getJSONArray("upsert").length())
            assertEquals("stroke-one", markupDelta.getJSONObject("markupStrokes").getJSONArray("upsert").getJSONObject(0).getString("id"))
            assertEquals("keep", markupDelta.getJSONObject("markupStrokes").getJSONArray("upsert").getJSONObject(0).getString("futureStroke"))
            assertEquals(listOf("stroke-two"), strings(markupDelta.getJSONObject("markupStrokes").getJSONArray("removedIds")))
            assertEquals(listOf("text-two"), strings(markupDelta.getJSONObject("markupTexts").getJSONArray("removedIds")))
            assertEquals(0, markupDelta.getJSONObject("markupLayers").getJSONArray("upsert").length())
            assertEquals(listOf("layer-two"), strings(markupDelta.getJSONObject("markupLayers").getJSONArray("removedIds")))
            assertEquals(listOf("layer-three", "layer-one"), strings(markupDelta.getJSONObject("markupLayers").getJSONArray("order")))
            assertEquals("layer-three", markupDelta.getString("activeMarkupLayerId"))
            val metadataDelta = CoreJson.objectFrom(patch.metadataJson!!)
            assertEquals(setOf("name", "futureSceneSetting"), metadataDelta.getJSONObject("upsert").keys().asSequence().toSet())

            var projected = mapper.applyPatch(initial, patch)
            assertEquals(listOf("group-one"), projected.groups.map { it.id })
            assertEquals("Renamed", projected.groups.single().name)
            assertEquals(listOf("layer-three", "layer-one"), projected.markupLayers.map { it.id })
            assertEquals("layer-three", projected.activeMarkupLayerId)
            assertEquals(listOf("stroke-one"), projected.markupStrokes.map { it.id })
            assertEquals(listOf("text-one"), projected.markupTexts.map { it.id })
            assertSame(initial.markupTexts.first(), projected.markupTexts.single())
            assertSame(initial.markupLayers[2], projected.markupLayers.first())
            assertEquals(9f, projected.markupStrokes.first().lineWidth)
            assertEquals("keep", CoreJson.objectFrom(mapper.toJson(projected))
                .getJSONArray("markupStrokes").getJSONObject(0).getString("futureStroke"))

            val undo = session.apply("{\"type\":\"undo\"}")
            projected = mapper.applyPatch(projected, undo)
            assertEquals(listOf("group-one", "group-two"), projected.groups.map { it.id })
            assertEquals(listOf("layer-one", "layer-two", "layer-three"), projected.markupLayers.map { it.id })
            assertEquals("layer-one", projected.activeMarkupLayerId)
            assertEquals(4f, projected.markupStrokes.first().lineWidth)
            val retainedAfterUndo = CoreJson.objectFrom(mapper.toJson(projected))
            assertEquals("One", retainedAfterUndo.getJSONArray("groups").getJSONObject(0).getString("name"))
            assertFalse(retainedAfterUndo.has("futureSceneSetting"))
            assertTrue(retainedAfterUndo.getJSONArray("groups").getJSONObject(0).getJSONObject("futureGroup").getBoolean("keep"))
            val redo = session.apply("{\"type\":\"redo\"}")
            projected = mapper.applyPatch(projected, redo)
            assertEquals(listOf("group-one"), projected.groups.map { it.id })
            assertEquals("Changed scene", projected.name)
            assertTrue(CoreJson.objectFrom(mapper.toJson(projected)).has("futureSceneSetting"))
        } finally { try { session.closeSession() } finally { session.close() } }
    }

    private fun patch(
        images: JSONArray = JSONArray(),
        groups: JSONObject? = null,
        markup: JSONObject? = null,
        metadata: JSONObject? = null,
        imageOrder: List<String>? = null,
    ): NativePatch = NativePatch(
        previousRevision = 0uL, revision = 1uL, imagesJson = images.toString(),
        removedImageIds = emptyList(), imageOrder = imageOrder, groupsJson = groups?.toString(),
        markupJson = markup?.toString(), metadataJson = metadata?.toString(),
        canUndo = true, canRedo = false,
    )

    private fun delta(record: JSONObject): JSONObject = JSONObject()
        .put("upsert", JSONArray().put(record)).put("removedIds", JSONArray())

    @Test fun malformedDeltasLeaveSceneAndRetainedJsonAtomic() {
        val mapper = SceneJsonMapper(store)
        val initial = mapper.fromJson(mapper.toJson(coreSampleScene()))
        val before = CoreJson.objectFrom(mapper.toJson(initial))
        val group = before.getJSONArray("groups").getJSONObject(0)
        val changedImage = CoreJson.copy(before.getJSONArray("images").getJSONObject(0)).put("name", "staged")
        val invalidGroups = listOf(
            delta(group).put("upsert", JSONArray().put(group).put(group)),
            delta(group).put("removedIds", JSONArray().put(group.getString("id"))),
            delta(group).put("order", JSONArray()),
            delta(group).put("order", JSONArray().put("missing")),
            delta(group).put("order", JSONArray().put(group.getString("id")).put(group.getString("id"))),
        )
        val invalidPatches = invalidGroups.map { patch(images = JSONArray().put(changedImage), groups = it) } + listOf(
            patch(images = JSONArray().put(changedImage), markup = JSONObject().put("markupTexts", JSONArray())),
            patch(images = JSONArray().put(changedImage).put(changedImage)),
            patch(images = JSONArray().put(CoreJson.copy(changedImage).put("id", ""))),
            patch(images = JSONArray().put(changedImage), imageOrder = emptyList()),
            patch(images = JSONArray().put(changedImage), imageOrder = listOf("missing")),
            patch(images = JSONArray().put(changedImage), imageOrder = listOf("core-image", "core-image")),
            patch(groups = delta(CoreJson.copy(group).put("name", "staged")), metadata = JSONObject()
                .put("upsert", JSONObject().put("future", true)).put("removedKeys", JSONArray().put("future"))),
        )
        invalidPatches.forEachIndexed { index, invalid ->
            val failure = runCatching { mapper.applyPatch(initial, invalid) }.exceptionOrNull()
            assertNotNull("Malformed patch $index must fail", failure)
            // A copy has no retained-document association and exposes leaked mapper state.
            val after = CoreJson.objectFrom(mapper.toJson(initial.copy()))
            assertTrue("Malformed patch $index leaked retained data", CoreJson.equal(before, after))
            assertEquals(initial.images.single().name, before.getJSONArray("images").getJSONObject(0).getString("name"))
        }
    }

    @Test fun scalarAndMetadataPatchesPreserveCollectionsAndDistinguishNullFromRemoval() {
        val mapper = SceneJsonMapper(store)
        val document = CoreJson.objectFrom(mapper.toJson(coreSampleScene().copy(
            markupLayers = listOf(MarkupLayer("layer-2", "Two"), MarkupLayer("layer-3", "Three")),
        )))
            .put("futureRemoved", JSONObject().put("old", true))
            .put("futureObject", JSONObject().put("old", true).put("keep", false))
        val initial = mapper.fromJson(document.toString())
        val scalar = mapper.applyPatch(initial, patch(markup = JSONObject().put("activeMarkupLayerId", "layer-3")))
        assertEquals("layer-3", scalar.activeMarkupLayerId)
        assertSame(initial.images, scalar.images)
        assertSame(initial.groups, scalar.groups)
        assertSame(initial.markupStrokes, scalar.markupStrokes)
        assertSame(initial.markupTexts, scalar.markupTexts)
        assertSame(initial.markupLayers, scalar.markupLayers)
        val updated = mapper.applyPatch(scalar, patch(metadata = JSONObject()
            .put("upsert", JSONObject().put("name", "Sparse").put("futureNull", JSONObject.NULL)
                .put("markupSourceMetadata", JSONObject.NULL)
                .put("futureObject", JSONObject().put("new", true)))
            .put("removedKeys", JSONArray().put("futureRemoved"))))
        assertEquals("Sparse", updated.name)
        assertNull(updated.markupSourceMetadata)
        assertSame(scalar.images, updated.images)
        assertSame(scalar.groups, updated.groups)
        assertSame(scalar.markupStrokes, updated.markupStrokes)
        assertSame(scalar.markupTexts, updated.markupTexts)
        assertSame(scalar.markupLayers, updated.markupLayers)
        assertEquals("layer-3", updated.activeMarkupLayerId)
        val output = CoreJson.objectFrom(mapper.toJson(updated))
        assertFalse(output.has("futureRemoved"))
        assertTrue(output.has("futureNull"))
        assertTrue(output.isNull("futureNull"))
        assertEquals(setOf("new"), output.getJSONObject("futureObject").keys().asSequence().toSet())
        val removed = mapper.applyPatch(updated, patch(metadata = JSONObject()
            .put("upsert", JSONObject()).put("removedKeys", JSONArray().put("futureNull"))))
        assertFalse(CoreJson.objectFrom(mapper.toJson(removed)).has("futureNull"))
        assertSame(removed, mapper.applyPatch(removed, patch()))
    }

    @Test fun fullRecordUpsertsUndoUnknownFieldsIncludingNestedExtensions() {
        val mapper = SceneJsonMapper(store)
        val original = CoreJson.objectFrom(mapper.toJson(coreSampleScene()))
        val initial = mapper.fromJson(original.toString())
        var projected = initial
        val keys = listOf("images", "groups", "markupStrokes", "markupTexts", "markupLayers")
        fun recordPatch(key: String, record: JSONObject): NativePatch = when (key) {
            "images" -> patch(images = JSONArray().put(record))
            "groups" -> patch(groups = delta(record))
            else -> patch(markup = JSONObject().put(key, delta(record)))
        }
        keys.forEach { key ->
            val record = CoreJson.copy(original.getJSONArray(key).getJSONObject(0))
                .put("futureRecord", JSONObject().put("introduced", true))
            if (key == "images") record.getJSONObject("center").put("futureCoordinate", true)
            projected = mapper.applyPatch(projected, recordPatch(key, record))
        }
        val changed = CoreJson.objectFrom(mapper.toJson(projected))
        keys.forEach { key -> assertTrue(changed.getJSONArray(key).getJSONObject(0).has("futureRecord")) }
        assertTrue(changed.getJSONArray("images").getJSONObject(0).getJSONObject("center").has("futureCoordinate"))
        keys.reversed().forEach { key ->
            projected = mapper.applyPatch(projected, recordPatch(key, original.getJSONArray(key).getJSONObject(0)))
        }
        val undone = CoreJson.objectFrom(mapper.toJson(projected))
        assertTrue(CoreJson.equal(original, undone))
        assertTrue(CoreJson.equal(original, CoreJson.objectFrom(SceneJsonMapper(store).toJson(projected))))
    }

    @Test fun unsignedOffsetsRoundTripWithoutDoubleRounding() {
        val mapper = SceneJsonMapper(store)
        val scene = PockRefScene(images = listOf(coreSampleImage().copy(
            imageBytes = ByteArray(0), sourcePath = "/unread-by-mapper.bin", sourceOffset = -2L,
            sourceLength = 1L, sourceHash = "future",
        )))
        val json = mapper.toJson(scene)
        assertTrue(json.contains("18446744073709551614"))
        assertEquals(-2L, mapper.fromJson(json).images.single().sourceOffset)
        assertTrue(mapper.toJson(mapper.fromJson(json)).contains("18446744073709551614"))
    }

    @Test fun explicitSceneBoundaryPreservesItsExtensionsAndClearsPreviousDocument() {
        val mapper = SceneJsonMapper(store)
        val document = CoreJson.objectFrom(mapper.toJson(PockRefScene()))
            .put("futureScene", "first scene")
        val original = mapper.fromJson(document.toString())
        val projection = original.copy(name = "UI projection")
        SceneJsonMapper.transferExtensions(original, projection)
        mapper.beginScene(projection)
        assertEquals("first scene", CoreJson.objectFrom(mapper.toJson(projection)).getString("futureScene"))
        val newScene = PockRefScene(name = "New board")
        mapper.beginScene(newScene)
        assertFalse(CoreJson.objectFrom(mapper.toJson(newScene)).has("futureScene"))
    }

    @Test fun argbWinsWhenPackedColorIsStaleAfterNativeColorEdit() {
        val mapper = SceneJsonMapper(store)
        val json = CoreJson.objectFrom(mapper.toJson(PockRefScene(backgroundColor = Color.Red)))
        json.put("backgroundColor", 0xff0000ffL)
        assertEquals(Color.Blue, mapper.fromJson(json.toString()).backgroundColor)
    }

    @Test fun snapshotHydrationReusesPreparedWatermarkBytes() {
        val mapper = SceneJsonMapper(store)
        val scene = coreSampleScene()
        val json = mapper.toJson(scene)
        val source = CoreJson.objectFrom(json).getJSONObject("watermark").getJSONObject("source")
        assertTrue(File(source.getString("path")).delete())
        val hydrated = mapper.fromJson(json, scene)
        assertSame(scene.watermark!!.imageBytes, hydrated.watermark!!.imageBytes)
    }

    @Test fun equalContentAndConcurrentWritersShareOneAtomicBlob() {
        val bytes = ByteArray(128 * 1024) { (it % 251).toByte() }
        val executor = Executors.newFixedThreadPool(4)
        try {
            val jobs = (0 until 12).map { executor.submit<CoreSourceRef> { CoreSourceStore(File(directory, "sources")).put(bytes.copyOf()) } }
            val refs = jobs.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, refs.map { it.path }.distinct().size)
            assertArrayEquals(bytes, store.read(refs.first()))
            assertEquals(1, File(directory, "sources").listFiles()!!.size)
        } finally { executor.shutdownNow() }
    }

    @Test fun boundedRegionBecomesImmutableAcrossOverwriteAndDeletion() {
        val file = File(directory, "scene.pur").apply { writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        val source = CoreSourceRef(file.absolutePath, 1uL, 3uL)
        val owned = store.importRegion(source)
        file.writeBytes(byteArrayOf(9, 8, 7, 6, 5))
        val replacement = store.importRegion(source)
        assertNotEquals(owned.path, replacement.path)
        file.delete()
        assertArrayEquals(byteArrayOf(2, 3, 4), store.read(owned))
        assertArrayEquals(byteArrayOf(8, 7, 6), store.read(replacement))
    }

    @Test fun sparseSourceBeyondIntRangeImportsOnlyDeclaredRegion() {
        val file = File(directory, "large-source.bin")
        val offset = Int.MAX_VALUE.toLong() + 17
        RandomAccessFile(file, "rw").use { it.seek(offset); it.write(byteArrayOf(9, 4, 7)) }
        val owned = store.importRegion(CoreSourceRef(file.absolutePath, offset.toULong(), 3uL))
        assertArrayEquals(byteArrayOf(9, 4, 7), store.read(owned))
        assertEquals(3L, File(owned.path).length())
    }

    @Test fun legacyLazyBytesCanResolveOnceBeforeParserCloses() {
        var calls = 0
        val lazy = coreSampleImage().copy(imageBytes = ByteArray(0), imageByteOffset = 4, imageByteLength = 3)
        val compact = store.externalize(lazy, { calls++; byteArrayOf(4, 5, 6) })
        assertEquals(1, calls)
        assertSame(compact, store.externalize(compact, { error("Parser should remain unused") }))
        assertArrayEquals(byteArrayOf(4, 5, 6), store.read(compact.ref()))
    }

    @Test fun unavailableTruncatedAndUnsignedOverflowSourcesFailExplicitly() {
        expectIo { store.read(CoreSourceRef(File(directory, "missing").path, length = 1uL)) }
        val file = File(directory, "short.bin").apply { writeBytes(byteArrayOf(1, 2)) }
        expectIo { store.read(CoreSourceRef(file.path, 1uL, 2uL)) }
        expectIo { store.read(CoreSourceRef(file.path, ULong.MAX_VALUE, 1uL)) }
        expectIo { store.externalize(coreSampleImage().copy(imageBytes = ByteArray(0)), { null }) }
    }

    @Test fun previousProcessCacheCleanupRetainsCurrentSourcesAndUnrelatedFiles() {
        val root = File(directory, "process-sources").apply { mkdirs() }
        val old = File(root, "process-00000000-0000-0000-0000-000000000000").apply { mkdirs() }
        File(old, "old-blob").writeText("temporary cache")
        val current = File(root, "process-11111111-1111-1111-1111-111111111111").apply { mkdirs() }
        val active = File(current, "active-blob").apply { writeText("active history source") }
        val legacyBlob = File(root, "a".repeat(64)).apply { writeText("old content-addressed blob") }
        val original = File(directory, "user-original.pur").apply { writeText("user original") }
        val unrelated = File(root, "keep.txt").apply { writeText("unrelated") }
        CoreSourceStore.cleanupPreviousProcessSources(root, current)
        assertFalse(old.exists())
        assertFalse(legacyBlob.exists())
        assertEquals("active history source", active.readText())
        assertEquals("user original", original.readText())
        assertTrue(unrelated.exists())
    }

    private fun expectIo(action: () -> Unit) {
        try { action(); fail("Expected IOException") } catch (_: IOException) { }
    }

    private fun strings(values: JSONArray): List<String> = (0 until values.length()).map(values::getString)
}

internal fun SceneImage.ref(): CoreSourceRef = CoreSourceRef(sourcePath!!, sourceOffset.toULong(), sourceLength.toULong(), sourceHash)

internal fun coreSampleImage(id: String = "core-image"): SceneImage = SceneImage(
    id = id, name = "$id.png", mimeType = "image/png", imageBytes = byteArrayOf(1, 2, 3, 4),
    intrinsicWidth = 3200, intrinsicHeight = 2400, center = Offset(-120.5f, 99.25f), displaySize = Size2D(320f, 240f),
    colorAdjust = ColorAdjust(0.2f, -0.1f, 0.4f), posterizeLevels = 8, rotationDegrees = 27.5f,
    scale = 1.25f, flipX = true, flipY = true, zIndex = 13, initialCenter = Offset(12f, 34f),
    initialDisplaySize = Size2D(160f, 120f), locked = true, cropRect = CropRect(0.1f, 0.2f, 0.8f, 0.9f),
    showsOriginalResolution = true,
)

internal fun coreSampleScene(): PockRefScene = PockRefScene(
    version = 4, name = "原生场景", backgroundColor = Color(0.31f, 0.62f, 0.43f, 0.81f, ColorSpaces.DisplayP3),
    backgroundColorIsPersisted = true, images = listOf(coreSampleImage()),
    groups = listOf(SceneGroup("core-group", "分组", listOf("core-image"), Color(0xffaabbcc), 0.35f, false, true)),
    requiresGroupFlattening = true,
    markupStrokes = listOf(CanvasMarkupStroke("core-stroke", Color(0xffbb1144), 6f, listOf(Offset(1f, 2f), Offset(3f, 4f)),
        "highlighter", 0.7f, 12f, true, 6, "{\"unknownStyle\":17}", "layer-2")),
    markupTexts = listOf(CanvasMarkupText("core-text", "保留文字", Offset(20f, 40f), Color(0xff1122cc), 48f, 17f,
        0.6f, true, 9, Size2D(140f, 80f), "{\"futureText\":true}", 7f, "layer-2")),
    markupSourceMetadata = "{\"paperKitMarkup\":{\"future\":true}}", markupCompatibilityWarning = "保留未知标记",
    watermark = CanvasWatermark(byteArrayOf(7, 8, 9), "image/webp", "印记.webp", false, WatermarkMode.FULL_SCREEN, 0.4f, 0.8f, 13f, 28f, 38f, false),
    markupLayers = listOf(MarkupLayer("layer-2", "图层二", false, true, 0.5f, 3)), activeMarkupLayerId = "layer-2",
    defaultSpacing = Size2D(12f, 24f), defaultAlignment = ImageAlignment.BOTTOM_RIGHT,
)

package com.pockref.app.core

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import androidx.compose.ui.geometry.Offset
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.BuildConfig
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import com.pockref.core.RustSceneSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreRuntimeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val application = context.applicationContext as Application
    private val directory = File(context.cacheDir, "core-runtime-test-${UUID.randomUUID()}").apply { mkdirs() }
    private val store = CoreSourceStore(File(directory, "sources"))

    @After fun cleanUp() { directory.deleteRecursively() }

    @Test fun semanticGestureSamplesProjectNativeResultsAndOneHistoryEntry() {
        for (mode in listOf(CoreMode.RUST, CoreMode.SHADOW)) {
            val diagnostics = mutableListOf<String>()
            CoreRuntime(application, { it.imageBytes }, mode, { message, _ -> diagnostics.add(message) }).use { runtime ->
                val initial = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage().copy(locked = false))))
                runtime.reset(initial)
                runtime.beginGesture(initial)
                val increments = listOf(Offset(2f, -1f), Offset(3f, 4f), Offset(-1f, 2f))
                val expected = initial.copy(images = initial.images.map { image ->
                    image.copy(center = increments.fold(image.center) { center, delta -> center + delta })
                })
                val commands = increments.map { delta ->
                    JSONObject().put("type", "transformSelection").put("interactive", true)
                        .put("ids", JSONArray(listOf(initial.images.single().id)))
                        .put("pivot", JSONObject().put("x", 0f).put("y", 0f))
                        .put("dx", delta.x).put("dy", delta.y)
                }
                val actual = runtime.afterAction(initial, expected, true, commands)
                runtime.endGesture()
                assertEquals(expected.images.single().center, actual.images.single().center)
                assertTrue(runtime.canUndo)
                val undone = runtime.moveHistory(actual, initial, false)
                assertEquals(initial.images.single().center, undone.images.single().center)
                assertFalse(runtime.canUndo)
                assertTrue(runtime.canRedo)
                val redone = runtime.moveHistory(undone, expected, true)
                assertEquals(expected.images.single().center, redone.images.single().center)
                assertTrue(diagnostics.joinToString("\n"), diagnostics.isEmpty())
            }
        }
    }

    @Test fun emptySemanticPatchCannotHideExpectedImageChanges() {
        val diagnostics = mutableListOf<String>()
        CoreRuntime(application, { it.imageBytes }, CoreMode.RUST, { message, _ -> diagnostics.add(message) }).use { runtime ->
            val initial = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage().copy(locked = false))))
            runtime.reset(initial)
            runtime.beginGesture(initial)
            val expected = initial.copy(images = initial.images.map { it.copy(center = it.center + Offset(5f, 0f)) })
            val noOp = JSONObject().put("type", "transformSelection")
                .put("ids", JSONArray(listOf(initial.images.single().id)))
                .put("pivot", JSONObject().put("x", 0f).put("y", 0f))
            val recovered = runtime.afterAction(initial, expected, true, listOf(noOp))
            assertEquals(expected.images.single().center, recovered.images.single().center)
            assertTrue(diagnostics.joinToString("\n"), diagnostics.any { it.contains("scene digest discrepancy") })
        }
    }

    @Test fun emptyObjectSeedsSessionAndClosedSessionRejectsSnapshot() {
        val session = RustSceneSession("{}")
        try {
            assertEquals(0uL, session.snapshot().revision)
            session.closeSession()
            session.closeSession()
            try { session.snapshot(); fail("Closed session accepted snapshot") } catch (_: Exception) { }
        } finally { session.close() }
    }

    @Test fun nativePatchLifecycleIncludesMetadataMarkupHistoryAndOrder() {
        val mapper = SceneJsonMapper(store)
        val initial = coreSampleScene().copy(requiresGroupFlattening = false)
        val session = RustSceneSession(mapper.toJson(initial))
        try {
            val updated = initial.copy(name = "Native name", images = listOf(initial.images.single().copy(center = Offset(30f, 60f))))
            val commands = JSONArray()
                .put(JSONObject().put("type", "upsertImages").put("images", JSONArray().put(mapper.imageObject(updated.images.single()))))
                .put(JSONObject().put("type", "setMetadata").put("metadata", JSONObject().put("name", updated.name)))
            val patch = session.apply(JSONObject().put("type", "batch").put("commands", commands).toString())
            assertEquals(0uL, patch.previousRevision)
            assertEquals(1uL, patch.revision)
            assertTrue(patch.canUndo)
            val result = mapper.applyPatch(initial, patch)
            assertEquals(updated.images.single().center, result.images.single().center)
            assertEquals(updated.name, result.name)
            assertTrue(CoreJson.equal(CoreJson.objectFrom(mapper.toJson(result)), CoreJson.objectFrom(session.snapshot().sceneJson)))
            val undone = mapper.applyPatch(result, session.apply("{\"type\":\"undo\"}"))
            assertEquals(initial.images.single().center, undone.images.single().center)
            assertEquals(initial.name, undone.name)
            val redone = mapper.applyPatch(undone, session.apply("{\"type\":\"redo\"}"))
            assertEquals(updated.name, redone.name)
        } finally { try { session.closeSession() } finally { session.close() } }
    }

    @Test fun failedNativeTransactionKeepsRevisionAndScene() {
        val mapper = SceneJsonMapper(store)
        val session = RustSceneSession(mapper.toJson(PockRefScene()))
        try {
            val initial = session.snapshot()
            try {
                session.apply("{\"type\":\"batch\",\"commands\":[{\"type\":\"setMetadata\",\"metadata\":{\"name\":\"partial\"}},{\"type\":\"invalid\"}]}")
                fail("Invalid native batch succeeded")
            } catch (_: Exception) { }
            assertEquals(initial.revision, session.snapshot().revision)
            assertTrue(CoreJson.equal(CoreJson.objectFrom(initial.sceneJson), CoreJson.objectFrom(session.snapshot().sceneJson)))
        } finally { try { session.closeSession() } finally { session.close() } }
    }

    @Test fun copiedListsAndDecodedModelsRetainTwoUndoSteps() {
        val diagnostics = mutableListOf<String>()
        runtime(CoreMode.RUST, diagnostics).use { runtime ->
            val initial = runtime.compactSources(coreSampleScene().copy(requiresGroupFlattening = false))
            val first = runtime.afterAction(initial, moved(initial, 10f), false)
            val clone = first.copy(images = first.images.sortedBy { it.zIndex }, watermark = first.watermark!!.copy())
            val second = runtime.afterAction(clone, moved(clone, 20f), false)
            assertEquals(20f, second.images.single().center.x)
            val firstUndo = runtime.undo(second)!!
            assertEquals(10f, firstUndo.images.single().center.x)
            val secondUndo = runtime.undo(firstUndo)!!
            assertEquals(initial.images.single().center.x, secondUndo.images.single().center.x)
            assertTrue(runtime.canRedo)
            assertTrue(diagnostics.toString(), diagnostics.isEmpty())
        }
    }

    @Test fun gestureFramesFormOneUndoEntryAndFollowingEditIsIndependent() {
        val diagnostics = mutableListOf<String>()
        runtime(CoreMode.RUST, diagnostics).use { runtime ->
            val initial = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage().copy(locked = false))))
            val first = runtime.afterAction(initial, moved(initial, 10f), true)
            val second = runtime.afterAction(first, moved(first, 20f), true)
            runtime.endGesture()
            val third = runtime.afterAction(second, moved(second, 30f), false)
            val undoEdit = runtime.undo(third)!!
            assertEquals(20f, undoEdit.images.single().center.x)
            val undoGesture = runtime.undo(undoEdit)!!
            assertEquals(initial.images.single().center.x, undoGesture.images.single().center.x)
            assertTrue(diagnostics.toString(), diagnostics.isEmpty())
        }
    }

    @Test fun gestureBatchEntryAcceptsSceneDiffCommandsAndJoinsExplicitHistory() {
        val mapper = SceneJsonMapper(store)
        val initial = PockRefScene(images = listOf(coreSampleImage().copy(locked = false)))
        val session = RustSceneSession(mapper.toJson(initial))
        try {
            session.apply("{\"type\":\"beginGesture\"}")
            for (x in listOf(10f, 20f, 30f)) {
                val command = JSONObject().put("type", "batch").put("commands", JSONArray().put(
                    JSONObject().put("type", "upsertImages").put("images", JSONArray().put(mapper.imageObject(moved(initial, x).images.single()))),
                ))
                val patch = session.applyGestureBatch(listOf(command.toString()))
                assertEquals(x, mapper.applyPatch(initial, patch).images.single().center.x)
            }
            session.apply("{\"type\":\"endGesture\"}")
            assertTrue(session.snapshot().canUndo)
            val undo = session.apply("{\"type\":\"undo\"}")
            assertEquals(initial.images.single().center.x, mapper.applyPatch(initial, undo).images.single().center.x)
            assertFalse(undo.canUndo)
        } finally { try { session.closeSession() } finally { session.close() } }
    }

    @Test fun asynchronousCompactionPublishesStableSourcesWithoutOverwritingNewGeometry() {
        val prepared = CountDownLatch(1)
        runtime(CoreMode.RUST).use { runtime ->
            runtime.setSourceCompactionListener { prepared.countDown() }
            val initial = PockRefScene(images = listOf(coreSampleImage()))
            assertSame(initial, runtime.afterAction(initial, initial, false))
            assertTrue(prepared.await(10, TimeUnit.SECONDS))
            val updated = moved(initial, 123f)
            val accepted = runtime.afterAction(initial, updated, false)
            assertTrue(accepted.images.single().imageBytes.isEmpty())
            assertEquals(123f, accepted.images.single().center.x)
            assertArrayEquals(initial.images.single().imageBytes, CoreSourceStore(application).read(accepted.images.single().ref()))
            assertEquals(initial.images.single().center.x, runtime.undo(accepted)!!.images.single().center.x)
        }
    }

    @Test fun compactionListenerCanConsumeCurrentSceneAndRejectChangedImageContent() {
        for (replaceContent in listOf(false, true)) {
            val prepared = CountDownLatch(1)
            runtime(CoreMode.SHADOW).use { runtime ->
                runtime.setSourceCompactionListener { prepared.countDown() }
                val initial = PockRefScene(images = listOf(coreSampleImage()))
                runtime.afterAction(initial, initial, false)
                assertTrue(prepared.await(10, TimeUnit.SECONDS))
                val moved = moved(initial, 789f)
                val latest = if (replaceContent) moved.copy(images = listOf(moved.images.single().copy(imageBytes = byteArrayOf(9, 8, 7)))) else moved
                val accepted = runtime.consumePreparedSources(latest)
                assertEquals(789f, accepted.images.single().center.x)
                if (replaceContent) assertSame(latest, accepted)
                else assertTrue(accepted.images.single().imageBytes.isEmpty())
            }
        }
    }

    @Test fun shadowReturnsKotlinObjectsAndExecutesRealCommands() {
        val diagnostics = mutableListOf<String>()
        runtime(CoreMode.SHADOW, diagnostics).use { runtime ->
            val initial = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage())))
            val after = moved(initial, 42f)
            assertSame(after, runtime.afterAction(initial, after, false))
            assertTrue(runtime.canUndo)
            assertNull(runtime.execute(after, JSONObject().put("type", "undo")))
            assertTrue(diagnostics.toString(), diagnostics.isEmpty())
        }
    }

    @Test fun sceneReplacementDuringCompactionPreparesTheLatestSourcesWithoutAnotherEdit() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondPrepared = CountDownLatch(1)
        val first = PockRefScene(images = listOf(coreSampleImage().copy(id = "pending-first", imageBytes = ByteArray(0))))
        val second = PockRefScene(images = listOf(coreSampleImage().copy(id = "pending-second", imageBytes = ByteArray(0))))
        val diagnostics = mutableListOf<String>()
        val runtime = CoreRuntime(application, { image ->
            if (image.id == "pending-first") {
                firstStarted.countDown()
                check(releaseFirst.await(10, TimeUnit.SECONDS))
            }
            coreSampleImage().imageBytes
        }, CoreMode.RUST) { message, _ -> synchronized(diagnostics) { diagnostics.add(message) } }
        try {
            runtime.setSourceCompactionListener {
                if (runtime.consumePreparedSources(second).images.single().sourcePath != null) secondPrepared.countDown()
            }
            runtime.reset(first)
            assertTrue(firstStarted.await(10, TimeUnit.SECONDS))
            runtime.reset(second)
            releaseFirst.countDown()
            assertTrue("Replacement scene sources were never prepared", secondPrepared.await(10, TimeUnit.SECONDS))
            assertTrue(diagnostics.toString(), diagnostics.isEmpty())
        } finally {
            releaseFirst.countDown()
            runtime.close()
        }
    }

    @Test fun directReorderAndRemovalPatchPreserveImageOrderAndSourceIdentity() {
        runtime(CoreMode.RUST).use { runtime ->
            val initial = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage("a"), coreSampleImage("b"))))
            val reorder = JSONObject().put("type", "reorderImages").put("ids", JSONArray(listOf("b", "a")))
            val reordered = runtime.execute(initial, reorder)!!
            assertEquals(listOf("b", "a"), reordered.images.map { it.id })
            assertEquals(initial.images.first().sourcePath, reordered.images.last().sourcePath)
            val removed = runtime.execute(reordered, JSONObject().put("type", "removeImages").put("ids", JSONArray(listOf("b"))))!!
            assertEquals(listOf("a"), removed.images.map { it.id })
            val restored = runtime.undo(removed)!!
            assertEquals(listOf("b", "a"), restored.images.map { it.id })
        }
    }

    @Test fun resetDropsHistoryAndCloseIsIdempotent() {
        runtime(CoreMode.RUST).use { runtime ->
            val initial = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage())))
            runtime.afterAction(initial, moved(initial, 10f), false)
            assertTrue(runtime.canUndo)
            runtime.reset(PockRefScene())
            assertFalse(runtime.canUndo)
            runtime.close()
            runtime.close()
            assertNull(runtime.execute(initial, JSONObject().put("type", "undo")))
        }
    }

    @Test fun coordinatedHistoryExecutesNativeUndoRedoInBothModes() {
        for (mode in listOf(CoreMode.SHADOW, CoreMode.RUST)) {
            val diagnostics = mutableListOf<String>()
            runtime(mode, diagnostics).use { runtime ->
                val initial = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage())))
                val firstExpected = moved(initial, 10f)
                val first = runtime.afterAction(initial, firstExpected, false)
                val secondExpected = moved(first, 20f)
                val second = runtime.afterAction(first, secondExpected, false)
                val undo = runtime.moveHistory(second.copy(images = second.images.toList()), firstExpected, false)
                assertEquals(10f, undo.images.single().center.x)
                assertTrue(runtime.canUndo)
                assertTrue(runtime.canRedo)
                val redo = runtime.moveHistory(undo, secondExpected, true)
                assertEquals(20f, redo.images.single().center.x)
                assertTrue(diagnostics.toString(), diagnostics.isEmpty())
                if (mode == CoreMode.SHADOW) assertSame(secondExpected, redo)
            }
        }
    }

    @Test fun coordinatedHistoryRecoversExpectedOnUnavailableOrMismatchingHistory() {
        val diagnostics = mutableListOf<String>()
        runtime(CoreMode.RUST, diagnostics).use { runtime ->
            val initial = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage())))
            assertSame(initial, runtime.moveHistory(initial, initial, false))
            val first = runtime.afterAction(initial, moved(initial, 10f), false)
            val expected = moved(initial, 999f)
            assertSame(expected, runtime.moveHistory(first, expected, false))
            assertFalse(runtime.canUndo)
            assertEquals(2, diagnostics.size)
            val second = runtime.afterAction(expected, moved(expected, 1000f), false)
            assertEquals(999f, runtime.undo(second)!!.images.single().center.x)
        }
    }

    @Test fun nativeReadOwnsSourcesBeforeInputIsDeleted() {
        runtime(CoreMode.RUST).use { runtime ->
            val scene = runtime.compactSources(PockRefScene(images = listOf(coreSampleImage())))
            val output = File(directory, "native.pur")
            runtime.writeScene(scene, output, "custom") { error("Native custom save fell back") }
            val read = runtime.readScene(output.path, PockRefScene(name = "fallback"))
            assertEquals(scene.name, read.name)
            output.delete()
            assertArrayEquals(coreSampleImage().imageBytes, CoreSourceStore(application).read(read.images.single().ref()))
        }
    }

    @Test fun nativeV2SavePersistsSourceJpegThumbnailWithoutTransientReference() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val sourceBytes = assets.open("pur-compat/image-1.png").use { it.readBytes() }
        val otherBytes = assets.open("pur-compat/image-2.png").use { it.readBytes() }
        val source = SceneImage(
            id = "thumbnail-source", name = "image-1.png", mimeType = "image/png", imageBytes = sourceBytes,
            intrinsicWidth = 240, intrinsicHeight = 160, center = Offset.Zero,
            displaySize = Size2D(240f, 160f), zIndex = 0,
        )
        // Input list order deliberately differs from the persisted z order.
        val other = source.copy(id = "other-image", name = "image-2.png", imageBytes = otherBytes, zIndex = 10)
        val diagnostics = mutableListOf<String>()
        val output = File(directory, "native-v2-thumbnail.pur")
        runtime(CoreMode.RUST, diagnostics).use { runtime ->
            val scene = runtime.compactSources(PockRefScene(images = listOf(other, source)))
            assertTrue(scene.images.all { it.imageBytes.isEmpty() && it.sourcePath != null })
            runtime.writeScene(scene, output, "pureRefV2") { error("Native V2 thumbnail save fell back") }
            assertTrue(diagnostics.toString(), diagnostics.isEmpty())
        }

        val container = output.readBytes()
        assertTrue(container.size > 108)
        val header = ByteBuffer.wrap(container).order(ByteOrder.BIG_ENDIAN)
        val thumbnailLength = header.getInt(104)
        assertTrue("Invalid header thumbnail length", thumbnailLength in 4..1024 * 1024)
        val prefixSize = 108 + thumbnailLength
        assertTrue(prefixSize < container.size)
        assertEquals((container.size - prefixSize).toLong(), header.getLong(14))
        val thumbnailBytes = container.copyOfRange(108, prefixSize)
        assertEquals(0xff, thumbnailBytes[0].toInt() and 0xff)
        assertEquals(0xd8, thumbnailBytes[1].toInt() and 0xff)
        assertEquals(0xff, thumbnailBytes[thumbnailBytes.lastIndex - 1].toInt() and 0xff)
        assertEquals(0xd9, thumbnailBytes.last().toInt() and 0xff)
        val options = BitmapFactory.Options()
        val thumbnail = checkNotNull(BitmapFactory.decodeByteArray(thumbnailBytes, 0, thumbnailBytes.size, options))
        try {
            assertEquals("image/jpeg", options.outMimeType)
            assertEquals(96, thumbnail.width)
            assertEquals(64, thumbnail.height)
            val original = checkNotNull(BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size))
            try {
                // Sample the card background away from lettering and its border.
                for ((u, v) in listOf(0.2f to 0.2f, 0.8f to 0.2f, 0.2f to 0.8f, 0.8f to 0.8f)) {
                    val expected = original.getPixel((original.width * u).toInt(), (original.height * v).toInt())
                    val actual = thumbnail.getPixel((thumbnail.width * u).toInt(), (thumbnail.height * v).toInt())
                    for ((channel, expectedValue, actualValue) in listOf(
                        Triple("red", AndroidColor.red(expected), AndroidColor.red(actual)),
                        Triple("green", AndroidColor.green(expected), AndroidColor.green(actual)),
                        Triple("blue", AndroidColor.blue(expected), AndroidColor.blue(actual)),
                    )) {
                        assertEquals("Source preview $channel at ($u,$v)", expectedValue.toDouble(), actualValue.toDouble(), 24.0)
                    }
                }
            } finally { original.recycle() }
        } finally { thumbnail.recycle() }

        // Undo the same SQLite rotation used by the desktop compatibility tests.
        val signature = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        val sqliteOffset = (prefixSize..container.size - signature.size).first { start ->
            signature.indices.all { container[start + it] == signature[it] }
        }
        val databaseFile = File(directory, "native-v2-thumbnail.sqlite")
        databaseFile.writeBytes(container.copyOfRange(sqliteOffset, container.size) + container.copyOfRange(prefixSize, sqliteOffset))
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
            database.rawQuery("SELECT thumbnail FROM metadata", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertArrayEquals(thumbnailBytes, cursor.getBlob(0))
            }
            database.rawQuery("SELECT json FROM pockref_metadata", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                val metadata = JSONObject(cursor.getBlob(0).toString(Charsets.UTF_8))
                assertTrue("Native private snapshot is missing", metadata.has("pockrefRustScene"))
                assertFalse("Transient thumbnail reference was persisted", metadata.toString().contains("\"nativeV2ThumbnailSource\""))
            }
        }
    }

    @Test fun failedReadAndSaveUseExplicitLegacyFallback() {
        val diagnostics = mutableListOf<String>()
        runtime(CoreMode.RUST, diagnostics).use { runtime ->
            val fallback = PockRefScene(name = "Kotlin fallback")
            assertSame(fallback, runtime.readScene(File(directory, "missing.pur").path, fallback))
            val output = File(directory, "fallback.pur")
            runtime.writeScene(fallback, output, "unsupported") { it.writeText("legacy bytes") }
            assertEquals("legacy bytes", output.readText())
            assertEquals(2, diagnostics.size)
        }
    }

    @Test fun shadowReadCapturesBeforeCallerDeletesInput() {
        val discrepancy = CountDownLatch(1)
        val runtime = CoreRuntime(application, ::inlineBytes, CoreMode.SHADOW) { _, _ -> discrepancy.countDown() }
        try {
            val output = File(directory, "shadow.pur")
            this.runtime(CoreMode.RUST).use { writer ->
                writer.writeScene(PockRefScene(name = "Native scene"), output, "custom") { error("Native save failed") }
            }
            val kotlin = PockRefScene(name = "Expected discrepancy")
            assertSame(kotlin, runtime.readScene(output.path, kotlin))
            output.delete()
            assertTrue(discrepancy.await(10, TimeUnit.SECONDS))
        } finally { runtime.close() }
    }

    @Test fun kotlinModeAndExplicitOverrideWorkInSameApk() {
        runtime(CoreMode.KOTLIN).use { runtime ->
            val initial = PockRefScene()
            val after = initial.copy(name = "Kotlin")
            assertSame(after, runtime.afterAction(initial, after, false))
            assertNull(runtime.execute(after, JSONObject().put("type", "undo")))
            assertEquals(Size2D(7f, 9f), runtime.rotatedFootprint(2f, 3f, 90f) { Size2D(7f, 9f) })
        }
        runtime(CoreMode.RUST).use { runtime ->
            assertEquals(CoreMode.RUST, runtime.mode)
            val result = runtime.rotatedFootprint(2f, 3f, 90f) { error("Native geometry fell back") }
            assertEquals(3f, result.width, 0.0001f)
            assertEquals(2f, result.height, 0.0001f)
        }
    }

    @Test fun debugPreferenceOverrideHonorsExplicitConstructorMode() {
        val preferences = application.getSharedPreferences("pockref_core", Application.MODE_PRIVATE)
        val previous = preferences.getString("internal_mode", null)
        try {
            assertTrue(preferences.edit().putString("internal_mode", "SHADOW").commit())
            CoreRuntime(application, ::inlineBytes).use { runtime ->
                assertEquals(if (BuildConfig.DEBUG) CoreMode.SHADOW else CoreMode.configured(), runtime.mode)
            }
            runtime(CoreMode.RUST).use { runtime -> assertEquals(CoreMode.RUST, runtime.mode) }
        } finally {
            val edit = preferences.edit()
            if (previous == null) edit.remove("internal_mode") else edit.putString("internal_mode", previous)
            assertTrue(edit.commit())
        }
    }

    private fun runtime(mode: CoreMode, diagnostics: MutableList<String> = mutableListOf()): CoreRuntime =
        CoreRuntime(application, ::inlineBytes, mode) { message, _ -> synchronized(diagnostics) { diagnostics.add(message) } }

    private fun inlineBytes(image: SceneImage): ByteArray = image.imageBytes.takeIf { it.isNotEmpty() }
        ?: CoreSourceStore(application).read(image.ref())

    private fun moved(scene: PockRefScene, x: Float): PockRefScene = scene.copy(
        images = scene.images.map { it.copy(center = Offset(x, it.center.y)) },
    )
}

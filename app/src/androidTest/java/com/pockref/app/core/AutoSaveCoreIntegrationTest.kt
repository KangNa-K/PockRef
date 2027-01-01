package com.pockref.app.core

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.data.AutoSaveHash
import com.pockref.app.data.AutoSaveManager
import com.pockref.app.data.ImageSourceReader
import com.pockref.app.data.PurSceneCodec
import com.pockref.app.model.ImageAlignment
import com.pockref.app.model.Model3D
import com.pockref.app.model.Model3DView
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the real autosave hooks without using the user's storage or preferences. */
@RunWith(AndroidJUnit4::class)
class AutoSaveCoreIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val directory = File(instrumentation.targetContext.cacheDir, "core-autosave-${UUID.randomUUID()}")
        .apply { check(mkdirs()) }
    private val application = TemporaryApplication(instrumentation.targetContext, directory)
    private val codec = PurSceneCodec().also { it.initCacheDir(application.cacheDir) }
    private val diagnostics = mutableListOf<String>()
    private val writeFormats = mutableListOf<String>()
    private val readFiles = mutableListOf<File>()
    private val extractedSources = linkedSetOf<File>()
    private var failingFormat: String? = null
    private var nativeWrites = 0
    private val runtime = CoreRuntime(application, ::resolveBytes) { message, error ->
        diagnostics.add("$message ${error?.message.orEmpty()}")
    }
    private val manager = AutoSaveManager(
        application,
        codec,
        coreWriter = { scene, file, format ->
            assertTrue("Write escaped temporary storage", file.canonicalFile.startsWith(directory.canonicalFile))
            writeFormats.add(format)
            if (format == failingFormat) {
                file.writeText("incomplete autosave encoding")
                throw IOException("Injected $format encoding failure")
            }
            runtime.writeScene(scene, file, format) { error("Unexpected Kotlin save fallback for $format") }
            nativeWrites++
        },
        coreReader = { file, kotlinScene ->
            retainExtractedSources(kotlinScene)
            readFiles.add(file)
            val nativeScene = runtime.readScene(file.absolutePath, kotlinScene)
            assertNotSame("Unexpected Kotlin read fallback", kotlinScene, nativeScene)
            runtime.compactSources(nativeScene).also(::assertOwnedSources)
        },
    )

    @After
    fun cleanUp() {
        try {
            runtime.close()
        } finally {
            try {
                codec.release()
            } finally {
                try {
                    application.deletePreferences()
                } finally {
                    val extractedRemoved = extractedSources.map { !it.exists() || it.delete() }.all { it }
                    val directoryRemoved = directory.deleteRecursively()
                    assertTrue("Parser sources were retained after the test", extractedRemoved)
                    assertTrue("Temporary autosave storage was retained after the test", directoryRemoved)
                }
            }
        }
    }

    @Test
    fun customBackupUsesNativeHooksAndUnchangedSceneIsSkipped() = runBlocking(Dispatchers.IO) {
        val scene = scene()
        val result = manager.autoSave(scene, null, application.contentResolver)
        assertTrue(result.backupSaved)
        assertFalse(result.originalSaved)
        assertEquals(listOf("custom"), writeFormats)
        assertEquals(1, nativeWrites)
        val backup = manager.listBackups().single().file
        assertCustomHeader(backup)

        val unchanged = manager.autoSave(scene, null, application.contentResolver)
        assertFalse(unchanged.backupSaved)
        assertFalse(unchanged.originalSaved)
        assertEquals(1, nativeWrites)

        val restored = checkNotNull(manager.loadLatestValidBackup())
        assertEquals(backup, restored.entry.file)
        assertEquals(listOf(backup), readFiles)
        assertScene(scene, restored.scene)
        assertTrue(backup.delete())
        assertArrayEquals(resolveBytes(scene.images.single()), resolveBytes(restored.scene.images.single()))
        assertNativeSucceeded()
        assertNoStagingFiles()
    }

    @Test
    fun nativeAutosaveWritesV2OriginalAndCustomRecoveryBackup() = runBlocking(Dispatchers.IO) {
        val scene = scene()
        val original = File(application.filesDir, "original.pur").apply { writeText("previous destination") }
        val result = manager.autoSave(scene, Uri.fromFile(original), application.contentResolver)
        assertTrue(result.backupSaved)
        assertTrue(result.originalSaved)
        assertEquals(listOf("custom", "pureRefV2"), writeFormats)
        assertEquals(2, nativeWrites)
        assertV2Header(original)
        assertCustomHeader(manager.listBackups().single().file)

        // The independent Kotlin reader must also accept the actual URI destination.
        val loaded = codec.readFromFile(original)
        retainExtractedSources(loaded)
        assertScene(scene, loaded)
        val durable = runtime.compactSources(loaded)
        assertOwnedSources(durable)
        codec.release()
        assertTrue(original.delete())
        extractedSources.forEach { assertTrue(!it.exists() || it.delete()) }
        assertScene(scene, durable)
        assertNativeSucceeded()
        assertNoStagingFiles()
    }

    @Test
    fun failedBackupEncodingPreservesPreviousBackupAndAutosaveState() = runBlocking(Dispatchers.IO) {
        val scene = scene()
        assertTrue(manager.autoSave(scene, null, application.contentResolver).backupSaved)
        val backup = manager.listBackups().single().file
        val previousBytes = backup.readBytes()
        val previousTimestamp = manager.lastSaveTimestamp
        val updated = changed(scene)
        failingFormat = "custom"

        val failed = manager.autoSave(updated, null, application.contentResolver)
        assertFalse(failed.backupSaved)
        assertFalse(failed.originalSaved)
        assertArrayEquals(previousBytes, backup.readBytes())
        assertEquals(previousTimestamp, manager.lastSaveTimestamp)
        assertEquals(1, nativeWrites)
        assertScene(scene, checkNotNull(manager.loadLatestValidBackup()).scene)
        assertNoStagingFiles()

        failingFormat = null
        val retried = manager.autoSave(updated, null, application.contentResolver)
        assertTrue(retried.backupSaved)
        assertFalse(retried.originalSaved)
        assertEquals(listOf("custom", "custom", "custom"), writeFormats)
        assertEquals(2, nativeWrites)
        assertScene(updated, checkNotNull(manager.loadLatestValidBackup()).scene)
        assertNativeSucceeded()
        assertNoStagingFiles()
    }

    @Test
    fun failedV2EncodingPreservesOriginalAndRetriesUnchangedScene() = runBlocking(Dispatchers.IO) {
        val scene = scene()
        val original = File(application.filesDir, "original.pur")
        val uri = Uri.fromFile(original)
        assertTrue(manager.autoSave(scene, uri, application.contentResolver).originalSaved)
        val previousBytes = original.readBytes()
        val updated = changed(scene)
        failingFormat = "pureRefV2"

        val failed = manager.autoSave(updated, uri, application.contentResolver)
        assertTrue(failed.backupSaved)
        assertFalse(failed.originalSaved)
        assertArrayEquals(previousBytes, original.readBytes())
        assertScene(updated, checkNotNull(manager.loadLatestValidBackup()).scene)
        assertNoStagingFiles()

        failingFormat = null
        val retried = manager.autoSave(updated, uri, application.contentResolver)
        assertTrue(retried.backupSaved)
        assertTrue(retried.originalSaved)
        assertEquals(listOf("custom", "pureRefV2", "custom", "pureRefV2", "custom", "pureRefV2"), writeFormats)
        assertEquals(5, nativeWrites)
        assertV2Header(original)
        val loaded = codec.readFromFile(original)
        retainExtractedSources(loaded)
        assertScene(updated, loaded)
        assertNativeSucceeded()
        assertNoStagingFiles()
    }

    @Test
    fun failedCheckpointReplacementRetainsAndRecoversKotlinCheckpointAfterUpgrade() = runBlocking(Dispatchers.IO) {
        val oldScene = scene()
        val kotlinManager = AutoSaveManager(application, codec)
        kotlinManager.writeUpdateCheckpoint(oldScene)
        assertTrue(kotlinManager.hasPendingUpdateCheckpoint())
        assertFalse(kotlinManager.hasUpdateRecovery())

        val preferences = application.getSharedPreferences("pockref_autosave", Context.MODE_PRIVATE)
        val recordedVersion = preferences.getLong("update_from_version", Long.MIN_VALUE)
        assertTrue("Checkpoint version marker was not stored", recordedVersion != Long.MIN_VALUE)
        val previousVersion = recordedVersion - 1L
        // Simulate the persisted marker from the APK immediately before this installed version.
        assertTrue(preferences.edit().putLong("update_from_version", previousVersion).commit())
        val checkpoint = File(application.filesDir, "update_checkpoint.pur")
        assertCustomHeader(checkpoint)
        val previousBytes = checkpoint.readBytes()
        failingFormat = "custom"
        try {
            manager.writeUpdateCheckpoint(changed(oldScene))
            fail("A failed checkpoint replacement was accepted")
        } catch (expected: IOException) {
            assertEquals("Injected custom encoding failure", expected.message)
        }

        assertArrayEquals(previousBytes, checkpoint.readBytes())
        assertEquals(listOf("custom"), writeFormats)
        assertEquals(0, nativeWrites)
        assertEquals(previousVersion, preferences.getLong("update_from_version", Long.MIN_VALUE))
        assertTrue(manager.hasUpdateRecovery())
        val restored = checkNotNull(manager.readUpdateCheckpoint())
        assertEquals(listOf(checkpoint), readFiles)
        assertScene(oldScene, restored)
        manager.consumeUpdateCheckpoint()
        assertFalse(manager.hasPendingUpdateCheckpoint())
        assertFalse(manager.hasUpdateRecovery())
        assertNull(manager.readUpdateCheckpoint())
        assertTrue(checkpoint.isFile)
        manager.clearUpdateCheckpoint()
        assertFalse(checkpoint.exists())
        assertScene(oldScene, restored)
        assertNativeSucceeded()
        assertNoStagingFiles()
    }

    @Test
    fun glbCodecsCrossReadV2AndV8AfterOriginalIsDeleted() = runBlocking(Dispatchers.IO) {
        val glb = glbBytes()
        val source = File(directory, "two-views.glb").apply { writeBytes(glb) }
        val scene = glbScene(source)
        val saved = listOf("custom", "pureRefV2").flatMap { format ->
            val fromKotlin = File(directory, "kotlin-$format.pur")
            val fromRust = File(directory, "rust-$format.pur")
            fromKotlin.outputStream().use { output ->
                if (format == "custom") codec.write(scene, output)
                else codec.writePureRefCompatible(scene, output, application.cacheDir)
            }
            runtime.writeScene(scene, fromRust, format) { error("Unexpected Kotlin save fallback") }
            listOf(fromKotlin, fromRust)
        }
        assertTrue(source.delete())
        for (file in saved) {
            val kotlinScene = codec.readFromFile(file)
            retainExtractedSources(kotlinScene)
            try {
                val rustScene = runtime.readScene(file.absolutePath, kotlinScene)
                assertNotSame("Rust could not read ${file.name}", kotlinScene, rustScene)
                assertGlbScene(scene, kotlinScene, glb)
                assertGlbScene(scene, rustScene, glb)
            } finally {
                codec.releaseSceneSources(kotlinScene)
            }
        }
        assertNativeSucceeded()
    }

    @Test
    fun glbKotlinRecoveryRetainsModelWhenTheBackupIsReplaced() = runBlocking(Dispatchers.IO) {
        val glb = glbBytes()
        val source = File(directory, "attachment.glb").apply { writeBytes(glb) }
        val scene = glbScene(source)
        val kotlinManager = AutoSaveManager(application, codec)
        assertTrue(kotlinManager.autoSave(scene, null, application.contentResolver).backupSaved)
        assertFalse(kotlinManager.autoSave(scene, null, application.contentResolver).backupSaved)
        assertTrue(source.delete())
        val restored = checkNotNull(kotlinManager.loadLatestValidBackup()).scene
        assertGlbScene(scene, restored, glb)

        val updated = restored.copy(images = restored.images.map { image ->
            val model = checkNotNull(image.model3D)
            image.copy(model3D = model.copy(view = model.view.copy(yaw = 75f)))
        })
        assertTrue(kotlinManager.autoSave(updated, null, application.contentResolver).backupSaved)
        val updatedRecovery = checkNotNull(kotlinManager.loadLatestValidBackup()).scene
        kotlinManager.writeUpdateCheckpoint(updatedRecovery)
        val preferences = application.getSharedPreferences("pockref_autosave", Context.MODE_PRIVATE)
        val installed = preferences.getLong("update_from_version", Long.MIN_VALUE)
        assertTrue(installed > Long.MIN_VALUE)
        assertTrue(preferences.edit().putLong("update_from_version", installed - 1).commit())
        val checkpointRecovery = checkNotNull(kotlinManager.readUpdateCheckpoint())
        kotlinManager.clearRecoveryBackups()
        assertGlbScene(scene, restored, glb)
        assertGlbScene(updated, updatedRecovery, glb)
        assertGlbScene(updated, checkpointRecovery, glb)
    }

    @Test
    fun glbAutosaveHashesDescriptorsAndVerifiesBytesWhenWriting() = runBlocking(Dispatchers.IO) {
        val glb = glbBytes()
        val file = File(directory, "hash-check.glb").apply { writeBytes(glb) }
        val unhashed = glbScene(file)
        val source = checkNotNull(unhashed.images.first().model3D).source
        val stored = CoreSourceStore(application).importSource(source)
        val hashed = unhashed.copy(images = unhashed.images.map { image ->
            image.copy(model3D = checkNotNull(image.model3D).copy(source = stored))
        })
        val originalHash = AutoSaveHash.compute(codec, hashed)
        assertEquals(originalHash, AutoSaveHash.compute(codec, unhashed))

        val kotlinManager = AutoSaveManager(application, codec)
        val resolver = application.contentResolver
        assertTrue(kotlinManager.autoSave(hashed, null, resolver).backupSaved)
        val backup = kotlinManager.listBackups().single().file
        val originalBackup = backup.readBytes()

        val missing = stored.copy(path = File(directory, "missing.glb").absolutePath)
        val mixed = unhashed.copy(images = unhashed.images.mapIndexed { index, image ->
            if (index == 0) image.copy(model3D = checkNotNull(image.model3D).copy(source = missing))
            else image
        })
        assertEquals(originalHash, AutoSaveHash.compute(codec, mixed))
        assertFalse(kotlinManager.autoSave(mixed, null, resolver).backupSaved)

        glb[glb.lastIndex] = 1
        file.writeBytes(glb)
        assertNotEquals(originalHash, AutoSaveHash.compute(codec, unhashed))

        val corrupt = stored.copy(path = file.absolutePath)
        val changedView = hashed.copy(images = hashed.images.mapIndexed { index, image ->
            val model = checkNotNull(image.model3D)
            val view = if (index == 1) model.view.copy(yaw = 75f) else model.view
            image.copy(model3D = model.copy(source = corrupt, view = view))
        })
        assertNotEquals(originalHash, AutoSaveHash.compute(codec, changedView))
        assertFalse(kotlinManager.autoSave(changedView, null, resolver).backupSaved)
        assertArrayEquals(originalBackup, backup.readBytes())
    }

    private fun glbScene(source: File): PockRefScene {
        val base = scene()
        val model = Model3D(CoreSourceRef(source.absolutePath, length = source.length().toULong()))
        val first = base.images.single().copy(model3D = model)
        val second = first.copy(
            id = "second-model",
            name = "second-view",
            zIndex = 1,
            model3D = model.copy(view = Model3DView(yaw = -90f, whiteModel = true)),
        )
        return base.copy(images = listOf(first, second))
    }

    private fun glbBytes(): ByteArray {
        val jsonText = """{"asset":{"version":"2.0"},"buffers":[{"byteLength":300000}]}"""
        val json = jsonText.padEnd((jsonText.length + 3) and -4).encodeToByteArray()
        val binaryLength = 300_000
        val fileLength = 28 + json.size + binaryLength
        return ByteBuffer.allocate(fileLength).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x46546c67).putInt(2).putInt(fileLength)
            .putInt(json.size).putInt(0x4e4f534a).put(json)
            .putInt(binaryLength).putInt(0x004e4942)
            .array()
    }

    private fun assertGlbScene(expected: PockRefScene, actual: PockRefScene, glb: ByteArray) {
        val models = actual.images.map { checkNotNull(it.model3D) }
        assertEquals(expected.images.map { it.model3D?.view }, models.map { it.view })
        assertEquals(models[0].source, models[1].source)
        assertArrayEquals(glb, CoreSourceStore(application).read(models[0].source))
        assertArrayEquals(resolveBytes(expected.images[0]), resolveBytes(actual.images[0]))
    }

    private fun scene(): PockRefScene {
        val bytes = instrumentation.context.assets.open("pur-compat/image-1.png").use { it.readBytes() }
        return runtime.compactSources(
            PockRefScene(
                version = 4,
                name = "Core autosave",
                backgroundColor = Color(0xff203040),
                backgroundColorIsPersisted = true,
                images = listOf(
                    SceneImage(
                        id = "autosave-image",
                        name = "autosave-card.png",
                        mimeType = "image/png",
                        imageBytes = bytes,
                        intrinsicWidth = 240,
                        intrinsicHeight = 160,
                        center = Offset(-32.5f, 48.25f),
                        displaySize = Size2D(180f, 120f),
                        scale = 1.25f,
                        showsOriginalResolution = true,
                    ),
                ),
                groups = listOf(
                    SceneGroup(
                        id = "autosave-group",
                        name = "Saved group",
                        imageIds = listOf("autosave-image"),
                    ),
                ),
                defaultSpacing = Size2D(12f, 18f),
                defaultAlignment = ImageAlignment.BOTTOM_RIGHT,
            ),
        )
    }

    private fun changed(scene: PockRefScene): PockRefScene = scene.copy(
        backgroundColor = Color(0xff415263),
        images = scene.images.map { it.copy(center = Offset(156.75f, -61.5f)) },
    )

    private fun assertScene(expected: PockRefScene, actual: PockRefScene) {
        assertEquals(expected.name, actual.name)
        assertEquals(expected.backgroundColor, actual.backgroundColor)
        assertEquals(expected.backgroundColorIsPersisted, actual.backgroundColorIsPersisted)
        assertEquals(expected.defaultSpacing, actual.defaultSpacing)
        assertEquals(expected.defaultAlignment, actual.defaultAlignment)
        assertEquals(expected.images.size, actual.images.size)
        val image = expected.images.single()
        val loaded = actual.images.single()
        assertEquals(image.name, loaded.name)
        assertEquals(image.mimeType, loaded.mimeType)
        assertEquals(image.intrinsicWidth, loaded.intrinsicWidth)
        assertEquals(image.intrinsicHeight, loaded.intrinsicHeight)
        assertEquals(image.center.x, loaded.center.x, 0.001f)
        assertEquals(image.center.y, loaded.center.y, 0.001f)
        assertEquals(image.displaySize.width * image.scale, loaded.displaySize.width * loaded.scale, 0.001f)
        assertEquals(image.displaySize.height * image.scale, loaded.displaySize.height * loaded.scale, 0.001f)
        assertEquals(image.showsOriginalResolution, loaded.showsOriginalResolution)
        assertArrayEquals(resolveBytes(image), resolveBytes(loaded))
        val group = expected.groups.single()
        val loadedGroup = actual.groups.single()
        assertEquals(group.name, loadedGroup.name)
        assertEquals(listOf(loaded.id), loadedGroup.imageIds)
        assertEquals(group.movesAsUnit, loadedGroup.movesAsUnit)
        assertEquals(group.positionLocked, loadedGroup.positionLocked)
    }

    private fun resolveBytes(image: SceneImage): ByteArray = checkNotNull(ImageSourceReader.read(image))

    private fun assertOwnedSources(scene: PockRefScene) {
        val ownedDirectory = File(application.filesDir, "core_sources").canonicalFile
        scene.images.forEach { image ->
            assertTrue("Restored image retained inline bytes", image.imageBytes.isEmpty())
            val source = File(checkNotNull(image.sourcePath)).canonicalFile
            assertTrue("Restored source escaped isolated content storage", source.startsWith(ownedDirectory))
            assertTrue("Restored source file is missing", source.isFile)
            assertEquals(0L, image.sourceOffset)
            assertEquals(source.length(), image.sourceLength)
            assertTrue("Restored source hash is missing", !image.sourceHash.isNullOrBlank())
        }
    }

    private fun retainExtractedSources(scene: PockRefScene) {
        scene.images.mapNotNull { it.sourcePath }.map(::File)
            .filterTo(extractedSources) { it.name.startsWith("pockref_source_") }
    }

    private fun assertCustomHeader(file: File) {
        val header = ByteArray(4)
        DataInputStream(file.inputStream()).use { it.readFully(header) }
        assertArrayEquals("PRFA".toByteArray(Charsets.US_ASCII), header)
    }

    private fun assertV2Header(file: File) {
        DataInputStream(file.inputStream()).use { input ->
            val length = input.readInt()
            assertTrue("Invalid UTF-16 version length", length in 2..100 && length % 2 == 0)
            val version = ByteArray(length).also { input.readFully(it) }.toString(Charsets.UTF_16BE)
            assertTrue("Original destination is not a V2 scene", version.startsWith("2."))
        }
    }

    private fun assertNativeSucceeded() = assertTrue(diagnostics.joinToString("\n"), diagnostics.isEmpty())

    private fun assertNoStagingFiles() {
        val backups = File(application.filesDir, "auto_save").listFiles().orEmpty()
        assertFalse("Autosave temporary file survived", backups.any { it.name.endsWith(".tmp") })
        assertFalse("Checkpoint temporary file survived", File(application.filesDir, "update_checkpoint.tmp").exists())
        val destinationStaging = File(application.filesDir, "scene_writes").listFiles().orEmpty()
        assertTrue("Destination staging survived", destinationStaging.isEmpty())
        val cacheFiles = application.cacheDir.listFiles().orEmpty()
        assertFalse("Core autosave staging survived", cacheFiles.any { it.name.startsWith("core-autosave-") })
        assertFalse("Native output staging survived", directory.walkTopDown().any { it.name.startsWith(".core-") })
    }

    private class TemporaryApplication(context: Context, private val directory: File) : Application() {
        private val preferenceNames = linkedSetOf<String>()

        init { attachBaseContext(context) }

        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(directory, "files").apply { check(isDirectory || mkdirs()) }
        override fun getCacheDir(): File = File(directory, "cache").apply { check(isDirectory || mkdirs()) }

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolatedName = "${directory.name}_$name"
            preferenceNames.add(isolatedName)
            return baseContext.getSharedPreferences(isolatedName, mode)
        }

        fun deletePreferences() {
            preferenceNames.forEach { name ->
                val preferences = baseContext.getSharedPreferences(name, Context.MODE_PRIVATE)
                assertTrue("Unable to clear isolated preferences", preferences.edit().clear().commit())
                assertTrue("Unable to delete isolated preferences", baseContext.deleteSharedPreferences(name))
            }
        }
    }
}

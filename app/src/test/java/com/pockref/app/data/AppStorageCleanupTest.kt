package com.pockref.app.data

import com.pockref.app.AppStorageCleanup
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppStorageCleanupTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun removesStaleAppCachesAndPreviousProcessSourcesOnly() {
        val cache = File(temporary.root, "cache").apply { mkdirs() }
        val files = File(temporary.root, "files").apply { mkdirs() }
        val oldSource = File(cache, "pockref_source_old.bin").apply { writeBytes(byteArrayOf(1)) }
        val oldInput = File(cache, "pockref_input_old.tmp").apply { writeBytes(byteArrayOf(2)) }
        val oldV2Images = File(cache, "pockref_v2_images_old.bin").apply { writeBytes(byteArrayOf(3)) }
        val oldV2Database = File(cache, "pockref_v2_old.sqlite").apply { writeBytes(byteArrayOf(4)) }
        val oldSceneCopy = File(cache, "pockref_scene_old.pur").apply { writeBytes(byteArrayOf(5)) }
        val interruptedAutoSave = File(cache, "core-autosave-old.pur").apply { writeBytes(byteArrayOf(12)) }
        val oldOptimization = File(cache, "optimize_backup_123").apply {
            mkdirs()
            File(this, "original.dat").writeBytes(byteArrayOf(6))
        }
        val interruptedCoreWork = File(cache, "core_work/old-session").apply { mkdirs() }
        val currentThumbnail = File(cache, "image_decode_cache").apply {
            mkdirs()
            File(this, "thumb.webp").writeBytes(byteArrayOf(7))
        }
        val unrelatedCacheFile = File(cache, "keep.txt").apply { writeText("keep") }

        val oldSources = File(files, "core_sources/process-12345678-1234-1234-1234-123456789abc")
            .apply { mkdirs() }
        File(oldSources, "a".repeat(64)).writeBytes(byteArrayOf(8))
        val legacyBlob = File(files, "core_sources").apply { mkdirs() }
        File(legacyBlob, "b".repeat(64)).writeBytes(byteArrayOf(9))
        val unrelatedData = File(legacyBlob, "keep.txt").apply { writeText("keep") }
        val recoveryDirectory = File(files, "auto_save").apply { mkdirs() }
        val recoveryBackup = File(recoveryDirectory, "scene-1.pur").apply { writeBytes(byteArrayOf(10)) }
        val interruptedAutoSaveFile = File(recoveryDirectory, "scene-1.pur.tmp").apply { writeBytes(byteArrayOf(13)) }
        val updateCheckpoint = File(files, "update_checkpoint.pur").apply { writeBytes(byteArrayOf(11)) }
        val interruptedUpdateCheckpoint = File(files, "update_checkpoint.tmp").apply { writeBytes(byteArrayOf(14)) }
        val sceneWrites = File(files, "scene_writes").apply { mkdirs() }
        val interruptedSceneWrite = File(sceneWrites, "pockref_save_old.pur").apply { writeBytes(byteArrayOf(15)) }
        val interruptedCoreWrite = File(sceneWrites, ".core-old.pur").apply { writeBytes(byteArrayOf(16)) }
        val unrelatedSceneWrite = File(sceneWrites, "keep.txt").apply { writeText("keep") }

        AppStorageCleanup.cleanup(cache, files)

        listOf(
            oldSource, oldInput, oldV2Images, oldV2Database, oldSceneCopy, interruptedAutoSave,
            oldOptimization, interruptedCoreWork, interruptedAutoSaveFile, interruptedUpdateCheckpoint,
            interruptedSceneWrite, interruptedCoreWrite,
        )
            .forEach { assertFalse("Stale cache remained: ${it.name}", it.exists()) }
        assertTrue(currentThumbnail.isDirectory)
        assertTrue(File(currentThumbnail, "thumb.webp").isFile)
        assertTrue(unrelatedCacheFile.isFile)
        assertFalse(oldSources.exists())
        assertFalse(File(legacyBlob, "b".repeat(64)).exists())
        assertTrue(unrelatedData.isFile)
        assertTrue(recoveryBackup.isFile)
        assertTrue(updateCheckpoint.isFile)
        assertTrue(unrelatedSceneWrite.isFile)
    }
}

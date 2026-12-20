package com.pockref.app

import android.app.Application
import java.io.File

class PockRefApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppStorageCleanup.cleanup(cacheDir, filesDir)
    }
}

internal object AppStorageCleanup {
    private val staleCacheFilePrefixes = listOf(
        "pockref_source_",
        "pockref_input_",
        "pockref_v2_images_",
        "pockref_v2_",
        "pockref_cover_",
        "pockref_scene_",
        "core-save-",
        "core-autosave-",
    )

    private val sourceDirectoryPattern = Regex("process-[0-9a-fA-F-]{36}")
    private val sourceBlobPattern = Regex("[a-f0-9]{64}")

    fun cleanup(cacheDir: File, filesDir: File) {
        cacheDir.listFiles().orEmpty().forEach { file ->
            val staleCacheFile = staleCacheFilePrefixes.any(file.name::startsWith) &&
                file.isFile
            val staleOptimizationBackup = file.name.startsWith("optimize_backup_") && file.isDirectory
            val interruptedCoreWork = file.name == "core_work" && file.isDirectory
            if (staleCacheFile || staleOptimizationBackup || interruptedCoreWork) {
                file.deleteRecursively()
            }
        }

        File(filesDir, "core_sources").listFiles().orEmpty().forEach { file ->
            if (sourceDirectoryPattern.matches(file.name) || sourceBlobPattern.matches(file.name) ||
                file.name.startsWith("source-") && file.name.endsWith(".tmp")
            ) {
                file.deleteRecursively()
            }
        }

        File(filesDir, "scene_writes").listFiles().orEmpty().forEach { file ->
            val interruptedSceneWrite = file.isFile && file.name.endsWith(".pur") &&
                (file.name.startsWith("pockref_save_") || file.name.startsWith(".core-"))
            if (interruptedSceneWrite) file.delete()
        }

        File(filesDir, "auto_save").listFiles().orEmpty().forEach { file ->
            if (file.isFile && file.name.endsWith(".tmp")) file.delete()
        }
        File(filesDir, "update_checkpoint.tmp").delete()
    }
}

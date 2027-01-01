package com.pockref.app.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.system.Os
import android.util.Log
import androidx.core.content.edit
import com.pockref.app.core.CoreSourceRef
import com.pockref.app.core.CoreSourceStore
import com.pockref.app.model.PockRefScene
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

class AutoSaveManager internal constructor(
    context: Context,
    private val codec: PurSceneCodec,
    private val sceneFileWriter: SceneFileWriter = SceneFileWriter(File(context.filesDir, "scene_writes")),
    private val coreWriter: ((PockRefScene, File, String) -> Unit)? = null,
    private val coreReader: ((File, PockRefScene) -> PockRefScene)? = null,
) {

    private val appContext = context.applicationContext
    private val recoverySources by lazy { CoreSourceStore(appContext) }
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("pockref_autosave", Context.MODE_PRIVATE)

    private val autoSaveDir = File(appContext.filesDir, "auto_save").also { it.mkdirs() }
    private val updateCheckpoint = File(appContext.filesDir, "update_checkpoint.pur")

    private fun installedVersion(): Long {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        @Suppress("DEPRECATION")
        return if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    fun hasUpdateRecovery(): Boolean =
        updateCheckpoint.isFile && prefs.getLong("update_from_version", Long.MAX_VALUE) < installedVersion()

    fun hasPendingUpdateCheckpoint(): Boolean =
        updateCheckpoint.isFile && prefs.contains("update_from_version")

    suspend fun writeUpdateCheckpoint(scene: PockRefScene) = withContext(Dispatchers.IO) {
        val temp = File(appContext.filesDir, "update_checkpoint.tmp")
        try {
            encodeScene(scene, temp, "custom")
            // Read back before committing; a failed checkpoint must block installation.
            val validator = PurSceneCodec().also { it.initCacheDir(appContext.cacheDir) }
            var validatedScene: PockRefScene? = null
            try {
                validatedScene = validator.readFromFile(temp)
            } finally {
                validatedScene?.let(validator::releaseSceneSources)
                validator.imageLazyLoader.release()
                validator.imageDecoder.release()
            }
            Os.rename(temp.absolutePath, updateCheckpoint.absolutePath)
            // KTX edit(commit = true) drops commit()'s result, which must block installation.
            @SuppressLint("UseKtx")
            val markerSaved = prefs.edit().putLong("update_from_version", installedVersion()).commit()
            check(markerSaved) {
                "无法保存更新恢复标记"
            }
        } finally {
            temp.delete()
        }
    }

    suspend fun readUpdateCheckpoint(): PockRefScene? = withContext(Dispatchers.IO) {
        if (hasUpdateRecovery()) readScene(updateCheckpoint) else null
    }

    fun clearUpdateCheckpoint() {
        updateCheckpoint.delete()
        consumeUpdateCheckpoint()
    }

    fun consumeUpdateCheckpoint() {
        prefs.edit { remove("update_from_version") }
    }

    // V_NOW: backed by [AppPreferences.autoSaveIntervalMs] so the
    // value is user-configurable via the new SettingsPanel slider.
    // Reading on every access (rather than caching + invalidating
    // on a callback) keeps the implementation simple — the
    // auto-save coroutine reads intervalMs once per cycle (~5 min
    // default), so a single SharedPreferences read per cycle is
    // negligible, and we get "always fresh" semantics for free:
    // the next cycle after the user moves the slider picks up the
    // new value without needing a coroutine restart or a
    // listener.
    val intervalMs: Long
        get() = appPrefs.autoSaveIntervalMs

    /**
     * V_NOW: master switch read on every cycle. The
     * coroutine early-returns from [shouldAutoSave]
     * when this is `false`, so the loop still ticks at
     * the configured interval (no coroutine restart,
     * the `delay()` continues to schedule the next
     * wakeup) but no file I/O happens. Reading directly
     * from the pref (same pattern as [intervalMs]) keeps
     * the "user toggles the switch → next cycle honors
     * it" semantics without any cross-coroutine
     * signalling.
     */
    val autoSaveEnabled: Boolean
        get() = appPrefs.autoSaveEnabled

    private val appPrefs = AppPreferences(appContext)

    val lastSaveTimestamp: Long
        get() = prefs.getLong(KEY_LAST_SAVE_TS, 0L)

    fun shouldAutoSave(currentTimestamp: Long): Boolean {
        // V_NOW: master switch. When the user has
        // disabled auto-save via Settings → 通用 →
        // 自动保存, the next `delay(intervalMs)` wakeup
        // sees this false and returns without touching
        // the disk. The check is the FIRST thing in the
        // function (before the `intervalMs` short-circuit)
        // so an empty canvas with the switch off is still
        // cheap (one boolean read + return) — we never
        // want the auto-save loop to do work the user
        // has explicitly turned off, even no-op work.
        if (!autoSaveEnabled) {
            Log.d(TAG, "shouldAutoSave: disabled by master switch")
            return false
        }
        val elapsed = currentTimestamp - lastSaveTimestamp
        if (elapsed < intervalMs) {
            Log.d(TAG, "shouldAutoSave: interval not reached (elapsed=${elapsed}ms < interval=${intervalMs}ms)")
            return false
        }
        Log.d(TAG, "shouldAutoSave: all checks passed (elapsed=${elapsed}ms >= interval=${intervalMs}ms)")
        return true
        // V_NOW (follow-up after "1 min never fires" bug):
        // the previous version of this function also
        // gated on a `hasContentChanged: Boolean` flag
        // passed in by the ViewModel's loop. The flag was
        // derived from a separate in-memory
        // [lastAutoSaveSnapshotHash] field that the
        // ViewModel reset on every `notifyContentChanged()`
        // call. The bug: rotation-snap engagement
        // (PureRefViewModelTransform.kt:1126),
        // [applyHistoryEntry] (line 1360), and
        // [applyDiff] (line 1379) all mutate
        // [uiState.images] directly via
        // [uiState.update] WITHOUT calling
        // [notifyContentChanged], so the in-memory hash
        // never reset and `hasContentChanged` was
        // permanently `false` after the first save. The
        // result: every subsequent `delay(intervalMs)`
        // tick saw `shouldAutoSave` return `false` and
        // the auto-save loop never wrote a backup again,
        // regardless of what the user did.
        //
        // The fix removes the redundant outer check —
        // [autoSave] itself computes a SHA-256 hash of
        // the scene and compares to the persisted
        // [KEY_LAST_CONTENT_HASH]; if the content hasn't
        // changed, [autoSave] returns `false` after one
        // cheap hash compare and never touches the disk.
        // Moving the hash comparison to the single
        // authoritative place (the durable
        // [KEY_LAST_CONTENT_HASH] in the auto-save
        // [SharedPreferences], not a transient in-memory
        // [lastAutoSaveSnapshotHash]) means the "did the
        // scene change" decision is correct REGARDLESS
        // of which [uiState.update] site mutated
        // [uiState.images] — the only requirement is that
        // the next tick reads the live [uiState.value],
        // which the loop already does.
    }

    suspend fun autoSave(
        scene: PockRefScene,
        currentSceneUri: Uri?,
        contentResolver: android.content.ContentResolver,
    ): AutoSaveResult = withContext(Dispatchers.IO) {
        try {
            val sceneHash = computeSceneHash(scene)
            val lastHash = prefs.getString(KEY_LAST_CONTENT_HASH, null)
            val destination = currentSceneUri?.toString()
            val backupFile = File(autoSaveDir, backupFileName(scene.name, destination))
            Log.d(TAG, "autoSave: sceneHash=$sceneHash, lastHash=$lastHash, uri=$currentSceneUri")
            if (shouldSkipAutoSave(sceneHash, lastHash, destination, prefs.getString(KEY_LAST_DESTINATION, null), backupFile.isFile)) {
                Log.d(TAG, "autoSave: hash unchanged, skipping")
                return@withContext AutoSaveResult()
            }

            writeBackup(scene, backupFile)
            Log.d(TAG, "autoSave: backup written to ${backupFile.absolutePath}")

            var originalSaved = false
            if (currentSceneUri != null) {
                try {
                    sceneFileWriter.write(
                        encode = { writeCompatible(scene, it) },
                        openDestination = { contentResolver.openOutputStream(currentSceneUri, "wt") },
                    )
                    originalSaved = true
                    Log.d(TAG, "autoSave: wrote to original URI $currentSceneUri")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (ioError: Throwable) {
                    Log.w(TAG, "Failed to auto-save to original URI, backup preserved", ioError)
                }
            } else {
                Log.d(TAG, "autoSave: no currentSceneUri, backup-only save")
            }

            prefs.edit {
                putLong(KEY_LAST_SAVE_TS, System.currentTimeMillis())
                // A backup alone does not mean the original was saved. Retry the
                // original on the next cycle even when the scene has not changed.
                if (currentSceneUri == null || originalSaved) {
                    putString(KEY_LAST_CONTENT_HASH, sceneHash)
                    putString(KEY_LAST_DESTINATION, destination)
                } else {
                    remove(KEY_LAST_CONTENT_HASH)
                    remove(KEY_LAST_DESTINATION)
                }
            }

            cleanupOldBackups()

            AutoSaveResult(backupSaved = true, originalSaved = originalSaved)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Auto-save failed", e)
            AutoSaveResult()
        }
    }

    private fun writeBackup(scene: PockRefScene, backupFile: File) {
        val tempFile = File(autoSaveDir, "${backupFile.name}.tmp")

        try {
            encodeScene(scene, tempFile, "custom")
            Os.rename(tempFile.absolutePath, backupFile.absolutePath)
        } finally {
            tempFile.delete()
        }
    }

    private fun cleanupOldBackups() {
        val sevenDaysMs = 7L * 24 * 60 * 60 * 1000
        val cutoff = System.currentTimeMillis() - sevenDaysMs
        autoSaveDir.listFiles()?.filter { file ->
            file.name.endsWith(".auto_backup.pur") && file.lastModified() < cutoff
        }?.forEach { file ->
            if (file.delete()) {
            }
        }
    }

    private fun encodeScene(scene: PockRefScene, file: File, format: String) {
        val writer = coreWriter
        if (writer != null) {
            writer(scene, file, format)
            FileOutputStream(file, true).use { it.fd.sync() }
        } else {
            FileOutputStream(file).use { output ->
                if (format == "pureRefV2") codec.writePureRefCompatible(scene, output, appContext.cacheDir)
                else codec.write(scene, output)
                output.fd.sync()
            }
        }
    }

    private fun writeCompatible(scene: PockRefScene, output: OutputStream) {
        if (coreWriter == null) {
            codec.writePureRefCompatible(scene, output, appContext.cacheDir)
            return
        }
        val temporary = File.createTempFile("core-autosave-", ".pur", appContext.cacheDir)
        try {
            encodeScene(scene, temporary, "pureRefV2")
            temporary.inputStream().use { it.copyTo(output) }
        } finally {
            temporary.delete()
        }
    }

    private fun readScene(file: File): PockRefScene {
        val scene = codec.readFromFile(file)
        var compactedScene: PockRefScene? = null
        return try {
            val recovered = coreReader?.invoke(file, scene) ?: scene
            // A later autosave can replace this file while the recovered scene is open.
            // Native compaction usually handles this, including the static preview.
            val backingPath = file.canonicalPath
            val stable = if (recovered.images.any { it.model3D != null }) {
                val retainedModels = mutableMapOf<CoreSourceRef, CoreSourceRef>()
                recovered.copy(images = recovered.images.map { image ->
                    val preview = if (image.sourcePath?.let { File(it).canonicalPath } == backingPath) {
                        recoverySources.externalize(image)
                    } else {
                        image
                    }
                    val model = preview.model3D
                    if (model != null && File(model.source.path).canonicalPath == backingPath) {
                        val retained = retainedModels.getOrPut(model.source) {
                            recoverySources.importSource(model.source).also { source ->
                                check(model.source.hash == null || source.hash == model.source.hash) {
                                    "恢复的 GLB 资源校验失败"
                                }
                            }
                        }
                        preview.copy(model3D = model.copy(source = retained))
                    } else {
                        preview
                    }
                })
            } else {
                recovered
            }
            stable.also { compactedScene = it }
        } finally {
            codec.releaseSceneSources(scene, compactedScene)
        }
    }

    private fun computeSceneHash(scene: PockRefScene): String = AutoSaveHash.compute(codec, scene)

    fun clearAutoSaveState() {
        prefs.edit {
            remove(KEY_LAST_SAVE_TS)
            remove(KEY_LAST_CONTENT_HASH)
            remove(KEY_LAST_DESTINATION)
        }
    }

    fun listBackups(): List<BackupEntry> {
        return autoSaveDir.listFiles()
            ?.filter { it.name.endsWith(".auto_backup.pur") }
            ?.map { file ->
                BackupEntry(
                    file = file,
                    name = backupDisplayName(file.name),
                    timestamp = file.lastModified(),
                    size = file.length(),
                )
            }
            ?.sortedByDescending { it.timestamp }
            ?: emptyList()
    }

    internal fun loadLatestValidBackup(): RestoredBackup? = loadLatestValidBackup(
        candidates = listBackups(),
        reader = ::readScene,
    )

    fun clearRecoveryBackups() {
        clearUpdateCheckpoint()
        autoSaveDir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".auto_backup.pur") || file.name.endsWith(".auto_backup.pur.tmp")) {
                file.delete()
            }
        }
        clearAutoSaveState()
    }

    data class BackupEntry(
        val file: File,
        val name: String,
        val timestamp: Long,
        val size: Long,
    )

    data class AutoSaveResult(
        val backupSaved: Boolean = false,
        val originalSaved: Boolean = false,
    )

    companion object {
        private const val TAG = "AutoSaveManager"
        private const val KEY_LAST_SAVE_TS = "last_auto_save_timestamp"
        private const val KEY_LAST_CONTENT_HASH = "last_content_hash"
        private const val KEY_LAST_DESTINATION = "last_destination"
        const val DEFAULT_INTERVAL_MS = 5L * 60 * 1000

        /**
         * Discrete interval choices in minutes. The settings slider and
         * reducer both use this table as their single source of truth.
         */
        val INTERVAL_STOPS_MINUTES: IntArray = intArrayOf(
            1, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60,
        )
    }
}

internal fun backupFileName(sceneName: String, destination: String?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val identity = if (destination == null) "name:$sceneName" else "uri:$destination"
    val hash = digest.digest(identity.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    val prefix = sceneName.take(32).trimEnd { it.isHighSurrogate() }
        .map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }
        .joinToString("").ifBlank { "Untitled" }
    return "$prefix.$hash.auto_backup.pur"
}

internal fun backupDisplayName(fileName: String): String =
    fileName.removeSuffix(".auto_backup.pur")
        .replace(Regex("\\.[0-9a-f]{64}$"), "")

internal fun shouldSkipAutoSave(
    sceneHash: String,
    lastHash: String?,
    destination: String?,
    lastDestination: String?,
    backupExists: Boolean,
): Boolean = backupExists && sceneHash == lastHash && destination == lastDestination

internal data class RestoredBackup(
    val entry: AutoSaveManager.BackupEntry,
    val scene: PockRefScene,
)

internal fun loadLatestValidBackup(
    candidates: List<AutoSaveManager.BackupEntry>,
    reader: (File) -> PockRefScene,
): RestoredBackup? = candidates.firstNotNullOfOrNull { entry ->
    runCatching { RestoredBackup(entry, reader(entry.file)) }.getOrNull()
}

internal object AutoSaveHash {
    fun compute(codec: PurSceneCodec, scene: PockRefScene): String {
        val md = MessageDigest.getInstance("SHA-256")
        val sink = object : OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        }
        DigestOutputStream(sink, md).use { output ->
            codec.writeForAutoSaveHash(scene, output)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

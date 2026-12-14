package com.pockref.app.ui

import android.Manifest.permission
import android.content.ContentResolver
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore.Images
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val GalleryLimit = 32
private val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(4)
private val imageCollection = Images.Media.EXTERNAL_CONTENT_URI

private suspend fun recentIds(resolver: ContentResolver) = withContext(Dispatchers.IO) {
    // DATE_ADDED has second precision. Break ties consistently for batch downloads.
    resolver.query(
        imageCollection, arrayOf(Images.Media._ID), null, null,
        "${Images.Media.DATE_ADDED} DESC, ${Images.Media._ID} DESC",
    )?.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                ensureActive()
                add(cursor.getLong(0))
            }
        }
    }
}

@Suppress("DEPRECATION")
private suspend fun thumbnail(resolver: ContentResolver, id: Long) = withContext(thumbnailDispatcher) {
    try {
        if (Build.VERSION.SDK_INT >= 29) {
            resolver.loadThumbnail(ContentUris.withAppendedId(imageCollection, id), Size(320, 320), null)
        } else {
            Images.Thumbnails.getThumbnail(resolver, id, Images.Thumbnails.MINI_KIND, null)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

@Composable
internal fun RecentImagesDialog(
    onDismiss: () -> Unit,
    onImport: (List<Uri>) -> Unit,
    onSystemPicker: () -> Unit,
) {
    val context = LocalContext.current
    val permissions = remember {
        when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(permission.READ_MEDIA_IMAGES)
            else -> arrayOf(permission.READ_EXTERNAL_STORAGE)
        }
    }
    var revision by remember { mutableIntStateOf(0) }
    val request = rememberLauncherForActivityResult(RequestMultiplePermissions()) { revision++ }
    LifecycleResumeEffect(Unit) {
        revision++
        onPauseOrDispose { }
    }
    val access = remember(revision) {
        permissions.indexOfFirst { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
    var selected by rememberSaveable { mutableStateOf(listOf<Long>()) }
    var photos by remember(revision) { mutableStateOf<List<Long>?>(null) }
    var failed by remember(revision) { mutableStateOf(false) }
    LaunchedEffect(revision) {
        if (access < 0) {
            selected = emptyList()
            return@LaunchedEffect
        }
        val ids = try {
            recentIds(context.contentResolver)
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            null
        }
        failed = ids == null
        if (selected.isNotEmpty()) selected = selected.filter { it in ids.orEmpty() }
        photos = ids
    }
    Dialog(onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(12.dp).widthIn(max = 960.dp).fillMaxWidth().fillMaxHeight(.92f),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Text("最近添加", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onSystemPicker) { Text("系统相册") }
                }
                if (access == 1) {
                    TextButton(onClick = { request.launch(permissions) }) { Text("仅显示已授权图片 · 选择更多") }
                }
                val ids = photos
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    when {
                        access < 0 -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("允许访问照片后，可按添加时间查看本机图片。")
                            Button(onClick = { request.launch(permissions) }) { Text("允许访问照片") }
                            TextButton(onClick = onSystemPicker) { Text("直接使用系统相册") }
                        }
                        failed -> Text("读取失败，请使用系统相册")
                        ids == null -> CircularProgressIndicator()
                        ids.isEmpty() -> Text("暂无可访问的图片")
                        else -> LazyVerticalGrid(
                            columns = GridCells.Adaptive(96.dp),
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(ids, key = { it }) { id ->
                                val position = selected.indexOf(id)
                                GalleryCell(id, position, selected.size < GalleryLimit) {
                                    selected = if (position >= 0) selected - id else selected + id
                                }
                            }
                        }
                    }
                }
                if (access >= 0) {
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("已选 ${selected.size} / $GalleryLimit", Modifier.weight(1f))
                        Button(enabled = selected.isNotEmpty() && ids != null, onClick = {
                            onImport(selected.map { ContentUris.withAppendedId(imageCollection, it) })
                        }) { Text("导入") }
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryCell(id: Long, position: Int, canAdd: Boolean, toggle: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val preview by produceState<Bitmap?>(null, id) { value = thumbnail(resolver, id) }
    val colors = MaterialTheme.colorScheme
    val checked = position >= 0
    Box(
        Modifier.aspectRatio(1f).background(colors.surfaceVariant)
            .toggleable(checked, enabled = checked || canAdd) { toggle() }
            .semantics { contentDescription = "图片 $id" },
    ) {
        preview?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (checked) {
            Box(Modifier.fillMaxSize().border(3.dp, colors.primary).padding(6.dp)) {
                Box(Modifier.align(Alignment.TopEnd).size(26.dp).background(colors.primary, CircleShape), Alignment.Center) {
                    Text("${position + 1}", color = colors.onPrimary)
                }
            }
        }
    }
}

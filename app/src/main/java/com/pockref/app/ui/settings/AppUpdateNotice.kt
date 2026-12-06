package com.pockref.app.ui.settings

import com.pockref.app.ui.GlassAlertDialog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.pockref.app.update.AppUpdateController

@Composable
internal fun AppUpdateNotice(
    controller: AppUpdateController,
    showAutomatically: Boolean,
    modifier: Modifier = Modifier,
) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val state by controller.state.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    val manifest = state.manifest ?: return
    var detailsRequested by remember(manifest.versionCode) { mutableStateOf(false) }
    if (!showAutomatically && state.noticeVisible) {
        FilledTonalIconButton(onClick = { detailsRequested = true }, modifier = modifier.size(40.dp)) {
            Icon(Icons.Rounded.SystemUpdate, contentDescription = "发现新版本 ${manifest.versionName}")
        }
    }
    val showDetails = if (showAutomatically) state.noticeVisible else detailsRequested
    if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED) && showDetails) {
        val remindLater = {
            controller.later()
            detailsRequested = false
        }
        GlassAlertDialog(
            onDismissRequest = { if (showAutomatically) remindLater() else detailsRequested = false },
            title = { Text("新版本 ${manifest.versionName}") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${"%.1f".format(manifest.size / 1048576.0)} MB")
                    Text(manifest.notes)
                    state.message?.let { Text(it) }
                    if (state.downloading) {
                        LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth())
                        Text("${state.progress}%")
                        TextButton(onClick = controller::cancelDownload) { Text("取消下载") }
                    }
                    TextButton(onClick = {
                        controller.ignoreCurrentVersion()
                        detailsRequested = false
                    }) {
                        Text("忽略此版本")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !state.checking && !state.downloading && !state.preparingInstall,
                    onClick = {
                        if (state.readyApk != null) controller.installReady() else controller.downloadAndInstall()
                    },
                ) { Text(if (state.readyApk != null) "继续安装" else "下载并安装") }
            },
            dismissButton = {
                TextButton(onClick = remindLater) { Text("稍后提醒") }
            },
        )
    }
}

package com.pockref.app.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface as MaterialSurface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.pockref.app.model.Model3DEditSession
import com.pockref.app.model.Model3DView
import com.pockref.app.model.SceneImage
import com.pockref.app.model3d.Model3DFraming
import com.pockref.app.model3d.Model3DRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val modelPresets = listOf(
    Triple("正面", 0f, 0f), Triple("背面", 180f, 0f),
    Triple("左侧", -90f, 0f), Triple("右侧", 90f, 0f), Triple("顶面", 0f, 90f),
    Triple("左四分之三", -45f, 12f), Triple("右四分之三", 45f, 12f),
)

private data class ModelFrame(val image: SceneImage, val scale: Float, val offset: Offset) {
    val width = (image.displaySize.width * image.scale * scale).coerceAtLeast(1f)
    val height = (image.displaySize.height * image.scale * scale).coerceAtLeast(1f)
    val aspect = (image.displaySize.width.toDouble() / image.displaySize.height)
        .takeIf { it.isFinite() && it > 0.0 } ?: 1.0
    private val radians = Math.toRadians(image.rotationDegrees.toDouble())
    private val cosine = cos(radians).toFloat()
    private val sine = sin(radians).toFloat()

    fun center(size: IntSize): Offset = Offset(size.width / 2f, size.height / 2f) + offset +
        image.center * scale

    fun local(delta: Offset): Offset = Offset(
        (cosine * delta.x + sine * delta.y) * if (image.flipX) -1f else 1f,
        (-sine * delta.x + cosine * delta.y) * if (image.flipY) -1f else 1f,
    )

    // Bound the canvas in the rotated texture's axes so every canvas corner is covered.
    fun viewportSize(size: IntSize): Offset = Offset(
        abs(cosine) * size.width + abs(sine) * size.height,
        abs(sine) * size.width + abs(cosine) * size.height,
    )

    fun contains(point: Offset, size: IntSize): Boolean {
        val local = local(point - center(size))
        return abs(local.x) <= width / 2f && abs(local.y) <= height / 2f
    }
}

@Composable
internal fun Model3DEditOverlay(
    session: Model3DEditSession,
    image: SceneImage,
    canvasScale: Float,
    canvasOffset: Offset,
    onLiveVisibility: (Boolean) -> Unit,
    onAction: (PockRefAction) -> Unit,
) {
    val original = image.model3D ?: return
    val frame = remember(image, canvasScale, canvasOffset) { ModelFrame(image, canvasScale, canvasOffset) }
    val currentFrame by rememberUpdatedState(frame)
    val dispatch by rememberUpdatedState(onAction)
    val setLiveVisibility by rememberUpdatedState(onLiveVisibility)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var view by remember(session) { mutableStateOf(session.view) }
    var renderer by remember(session) { mutableStateOf<Model3DRenderer?>(null) }
    var isSaving by remember(session) { mutableStateOf(false) }
    var panel by remember(session) { mutableStateOf("") }

    fun update(value: Model3DView) {
        view = value
        session.view = value
        renderer?.display(value)
    }

    fun finish() {
        if (isSaving) return
        val active = renderer ?: return
        val draft = view
        isSaving = true
        scope.launch {
            try {
                val preview = active.snapshotForEdit(draft, original.view, frame.aspect)
                if (preview == null) {
                    dispatch(PockRefAction.CancelModel3DEdit)
                } else {
                    dispatch(PockRefAction.CommitModel3DEdit(image.id, original, preview.view, preview.png))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                dispatch(PockRefAction.Model3DEditError("生成 3D 预览失败：${error.message.orEmpty()}"))
                isSaving = false
            }
        }
    }

    LaunchedEffect(session, original.source, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val active = Model3DRenderer(original.source)
            try {
                active.initialize()
                active.display(session.view)
                renderer = active
                awaitCancellation()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (error !is Exception && error !is LinkageError) throw error
                dispatch(PockRefAction.Model3DEditError("打开 3D 模型失败：${error.message.orEmpty()}"))
                dispatch(PockRefAction.CancelModel3DEdit)
            } finally {
                renderer = null
                setLiveVisibility(false)
                active.close()
            }
        }
    }
    if (!session.floatingWindow) {
        BackHandler { if (!isSaving) dispatch(PockRefAction.CancelModel3DEdit) }
    }
    val finishEdit by rememberUpdatedState<() -> Unit> { finish() }

    Box(Modifier.fillMaxSize().clipToBounds().testTag("model3d-editor")) {
        renderer?.let { active ->
            androidx.compose.runtime.key(active) { ModelTexture(active, frame, setLiveVisibility) }
        }
        Box(Modifier.fillMaxSize().pointerInput(session) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                val startFrame = currentFrame
                val inModel = startFrame.contains(down.position, size)
                var tap = true
                var multiTouch = false
                do {
                    val event = awaitPointerEvent()
                    val pressed = event.changes.count { it.pressed }
                    if (pressed > 1) multiTouch = true
                    val pan = startFrame.local(event.calculatePan())
                    if (pan != Offset.Zero || multiTouch) tap = false
                    if (!isSaving && renderer != null) {
                        if (pressed >= 2) {
                            update(view.copy(
                                zoom = (view.zoom * event.calculateZoom()).coerceIn(.3f, 5f),
                                panX = (view.panX + pan.x / startFrame.width).coerceIn(-1f, 1f),
                                panY = (view.panY + pan.y / startFrame.height).coerceIn(-1f, 1f),
                            ))
                        } else if (!multiTouch && pressed == 1 && pan != Offset.Zero) {
                            val yaw = ((view.yaw - 180f * pan.x / startFrame.width + 180f) % 360f + 360f) %
                                360f - 180f
                            update(view.copy(yaw = yaw,
                                pitch = (view.pitch + 180f * pan.y / startFrame.height).coerceIn(-90f, 90f)))
                        }
                    }
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
                if (!inModel && tap) finishEdit()
            }
        })

        if (renderer == null) {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
        MaterialSurface(
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(8.dp),
            shape = MaterialTheme.shapes.large,
            color = CanvasToolColors.surface,
            tonalElevation = 3.dp,
        ) {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                if (panel == "camera") {
                    ScrollableModelTools {
                        modelPresets.forEach { (label, yaw, pitch) ->
                            TextButton(onClick = {
                                update(view.copy(yaw = yaw, pitch = pitch, panX = 0f, panY = 0f))
                                panel = ""
                            }, enabled = !isSaving) { Text(label) }
                        }
                    }
                }
                if (panel == "light") {
                    ScrollableModelTools {
                        LightDirectionPad(view, !isSaving) { yaw, pitch ->
                            update(view.copy(lightYaw = yaw, lightPitch = pitch))
                        }
                        Column(Modifier.size(width = 152.dp, height = 64.dp)) {
                            Text("主光亮度", style = MaterialTheme.typography.labelMedium)
                            Slider(
                                value = view.lightIntensity, valueRange = 0f..3f, enabled = !isSaving,
                                onValueChange = { update(view.copy(lightIntensity = it)) },
                                modifier = Modifier.semantics { contentDescription = "主光亮度" },
                            )
                        }
                    }
                }
                ScrollableModelTools {
                    TextButton(onClick = { dispatch(PockRefAction.CancelModel3DEdit) }, enabled = !isSaving) {
                        Text("取消")
                    }
                    Button(onClick = { finish() }, enabled = renderer != null && !isSaving,
                        modifier = Modifier.testTag("model3d-done")) {
                        Text(if (isSaving) "保存中" else "完成")
                    }
                    FilterChip(
                        selected = panel == "camera", enabled = renderer != null && !isSaving,
                        onClick = { panel = if (panel == "camera") "" else "camera" }, label = { Text("视角") },
                    )
                    FilterChip(
                        selected = panel == "light", enabled = renderer != null && !isSaving,
                        onClick = { panel = if (panel == "light") "" else "light" }, label = { Text("打光") },
                    )
                    FilterChip(
                        selected = view.whiteModel, enabled = renderer != null && !isSaving,
                        onClick = { update(view.copy(whiteModel = !view.whiteModel)) }, label = { Text("白模") },
                    )
                    TextButton(onClick = { update(Model3DView()) }, enabled = renderer != null && !isSaving) {
                        Text("复位")
                    }
                }
            }
        }
    }
}

@Composable
private fun ScrollableModelTools(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun LightDirectionPad(
    view: Model3DView,
    enabled: Boolean,
    onLightDirection: (Float, Float) -> Unit,
) {
    val update by rememberUpdatedState(onLightDirection)
    val color = MaterialTheme.colorScheme.primary
    val background = MaterialTheme.colorScheme.surfaceVariant
    Canvas(Modifier.size(width = 104.dp, height = 64.dp)
        .semantics { contentDescription = "主光方向" }
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown()
                fun setPosition(point: Offset) {
                    val yaw = ((point.x / size.width - .5f) * 360f).coerceIn(-180f, 180f)
                    val pitch = ((.5f - point.y / size.height) * 180f).coerceIn(-90f, 90f)
                    update(yaw, pitch)
                }
                setPosition(down.position)
                down.consume()
                do {
                    val event = awaitPointerEvent()
                    event.changes.firstOrNull { it.id == down.id }?.let {
                        if (it.pressed) setPosition(it.position)
                        it.consume()
                    }
                } while (event.changes.any { it.pressed })
            }
        },
    ) {
        drawRoundRect(background, cornerRadius = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx()))
        drawLine(color.copy(alpha = .25f), Offset(center.x, 0f), Offset(center.x, size.height))
        drawLine(color.copy(alpha = .25f), Offset(0f, center.y), Offset(size.width, center.y))
        drawCircle(
            color, radius = 5.dp.toPx(),
            center = Offset((.5f + view.lightYaw / 360f) * size.width,
                (.5f - view.lightPitch / 180f) * size.height),
        )
    }
}

@Composable
private fun ModelTexture(renderer: Model3DRenderer, frame: ModelFrame, onLiveVisibility: (Boolean) -> Unit) =
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val size = IntSize(constraints.maxWidth, constraints.maxHeight)
        if (size.width == 0 || size.height == 0) return@BoxWithConstraints
        val viewport = frame.viewportSize(size)
        val center = frame.local(frame.center(size) - Offset(size.width / 2f, size.height / 2f))
        val framing = Model3DFraming(
            aspect = frame.aspect,
            scaleX = frame.width.toDouble() / viewport.x,
            scaleY = frame.height.toDouble() / viewport.y,
            shiftX = center.x.toDouble() / viewport.x,
            shiftY = -center.y.toDouble() / viewport.y,
        )
        LaunchedEffect(renderer, framing) { renderer.setFraming(framing) }
        val showFrame by rememberUpdatedState(onLiveVisibility)
        val renderScale = minOf(1f, 1536f / maxOf(viewport.x, viewport.y))
        val textureWidth = (viewport.x * renderScale).roundToInt().coerceAtLeast(1)
        val textureHeight = (viewport.y * renderScale).roundToInt().coerceAtLeast(1)
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                AndroidView(
                    modifier = Modifier.graphicsLayer {
                        rotationZ = frame.image.rotationDegrees
                        scaleX = viewport.x / textureWidth * if (frame.image.flipX) -1f else 1f
                        scaleY = viewport.y / textureHeight * if (frame.image.flipY) -1f else 1f
                    },
                    factory = { context ->
                        TextureView(context).apply {
                            isOpaque = false
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                                    renderer.attach(Surface(texture), width, height)
                                }

                                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                                    renderer.resize(width, height)
                                }

                                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = showFrame(true)

                                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                                    showFrame(false)
                                    renderer.detach { texture.release() }
                                    return false
                                }
                            }
                        }
                    },
                )
            },
        ) { measurables, constraints ->
            val texture = measurables.single().measure(Constraints.fixed(textureWidth, textureHeight))
            val size = IntSize(constraints.maxWidth, constraints.maxHeight)
            layout(size.width, size.height) {
                texture.place((size.width - textureWidth) / 2, (size.height - textureHeight) / 2)
            }
        }
    }

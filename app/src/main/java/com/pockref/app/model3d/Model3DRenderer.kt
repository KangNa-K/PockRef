package com.pockref.app.model3d

import android.graphics.Bitmap
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import androidx.core.graphics.createBitmap
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.MaterialInstance
import com.google.android.filament.PixelBufferDescriptor
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SwapChain
import com.google.android.filament.SwapChainFlags
import com.google.android.filament.Texture
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.Gltfio
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import com.pockref.app.core.CoreSourceRef
import com.pockref.app.model.Model3DView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/** Places the board item's original projection inside the larger editor viewport. */
internal data class Model3DFraming(
    val aspect: Double = 1.0,
    val scaleX: Double = 1.0,
    val scaleY: Double = 1.0,
    val shiftX: Double = 0.0,
    val shiftY: Double = 0.0,
)

internal data class Model3DPreview(val view: Model3DView, val png: ByteArray)

/**
 * One on-demand Filament session. The same camera, scene and alpha pipeline feed the
 * TextureView swap chain and the offscreen PNG preview.
 */
class Model3DRenderer(private val source: CoreSourceRef) : AutoCloseable {
    private val thread = HandlerThread("PockRef Model3D").apply { start() }
    private val handler = Handler(thread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleLock = Any()

    @Volatile
    private var closed = false

    // All access below this point is on the Filament thread.
    private var session: FilamentSession? = null
    private var surface: Surface? = null
    private var swapChain: SwapChain? = null
    private var width = 0
    private var height = 0
    private var view = Model3DView()
    private var framing: Model3DFraming? = null
    private var frameScheduled = false
    private var frameRetries = 0
    private val frameCallback = Choreographer.FrameCallback(::renderFrame)

    suspend fun initialize() = onRenderer {
        if (session == null) {
            val bytes = GlbValidator.openRenderAsset(source)
            Gltfio.init()
            val loaded = FilamentSession()
            try {
                loaded.load(bytes)
                session = loaded
            } catch (error: Throwable) {
                try {
                    loaded.close()
                } catch (cleanupError: Throwable) {
                    error.addSuppressed(cleanupError)
                }
                throw error
            }
        }
        connectSurface()
    }

    /**
     * Returns transparent sRGB PNG data. Rendering uses the worker thread and PNG encoding
     * runs on a separate dispatcher so it cannot block live gesture frames.
     */
    suspend fun snapshot(view: Model3DView, side: Int = 1024): ByteArray =
        snapshot(view, side, aspect = 1.0)

    internal suspend fun snapshotForEdit(
        draft: Model3DView, original: Model3DView, aspect: Double,
    ): Model3DPreview? {
        val side = 2048
        val fitted = onRenderer {
            checkNotNull(session).fitPreview(draft, aspect, side)
        }
        if (fitted == original) return null
        return Model3DPreview(fitted, snapshot(fitted, side, aspect))
    }

    private suspend fun snapshot(view: Model3DView, side: Int, aspect: Double): ByteArray {
        require(side == 1024 || side == 2048) { "3D preview must be 1024 or 2048 pixels square." }
        val readback = CompletableDeferred<ByteBuffer>()
        onRenderer { checkNotNull(session) { "Initialize the 3D model before taking a snapshot." }
            .capture(view, side, aspect, handler, readback) }
        val pixels = withTimeoutOrNull(READBACK_TIMEOUT_MS) { readback.await() }
            ?: throw IOException("The 3D renderer did not return a preview.")
        return withContext(Dispatchers.Default) {
            val bitmap = createBitmap(side, side, Bitmap.Config.ARGB_8888)
            try {
                // Filament returns top-down RGBA, already premultiplied as on the live Surface.
                // Android's PNG encoder converts this premultiplied Bitmap to straight alpha.
                bitmap.copyPixelsFromBuffer(pixels)
                ByteArrayOutputStream().use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        throw IOException("Could not encode the 3D preview.")
                    }
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * Transfers ownership of [surface] to the renderer, even if the renderer has already closed.
     * The caller retains ownership of the corresponding SurfaceTexture until [detach] acknowledges.
     */
    fun attach(surface: Surface, width: Int, height: Int) {
        if (!postOpen {
                updateLive {
                    if (this.surface !== surface) {
                        releaseSurface()
                        this.surface = surface
                    }
                    this.width = width
                    this.height = height
                    connectSurface()
                }
            }) {
            surface.release()
        }
    }

    /**
     * Releases the Surface after its swap chain is destroyed, then calls [onDetached] on main.
     * TextureView listeners can return false and release their SurfaceTexture in the callback.
     */
    fun detach(onDetached: () -> Unit = {}) {
        if (!handler.post {
                try {
                    updateLive(::releaseSurface)
                } finally {
                    mainHandler.post(onDetached)
                }
            }) {
            // The worker only quits after its final swap chain and Surface are released.
            mainHandler.post(onDetached)
        }
    }

    fun resize(width: Int, height: Int) {
        postOpen {
            if (this.width != width || this.height != height) {
                this.width = width
                this.height = height
                updateLive(::connectSurface)
            }
        }
    }

    fun display(view: Model3DView) {
        postOpen {
            if (this.view != view) {
                this.view = view
                requestFrame()
            }
        }
    }

    internal fun setFraming(framing: Model3DFraming) {
        postOpen {
            if (this.framing != framing) {
                this.framing = framing
                requestFrame()
            }
        }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            handler.post {
                val loaded = session
                try {
                    updateLive(::releaseSurface)
                } finally {
                    session = null
                    try {
                        updateLive { loaded?.close() }
                    } finally {
                        thread.quitSafely()
                    }
                }
            }
        }
    }

    private fun connectSurface() {
        val loaded = session ?: return
        val target = surface ?: return
        if (!target.isValid || width < 1 || height < 1) return
        if (swapChain == null) swapChain = loaded.createSwapChain(target)
        requestFrame()
    }

    private fun releaseSurface() {
        if (frameScheduled) Choreographer.getInstance().removeFrameCallback(frameCallback)
        frameScheduled = false
        frameRetries = 0
        val chain = swapChain
        val target = surface
        swapChain = null
        surface = null
        try {
            if (chain != null) checkNotNull(session).destroyLiveSwapChain(chain)
        } finally {
            target?.release()
        }
    }

    private fun requestFrame() {
        frameRetries = 0
        scheduleFrame()
    }

    private fun scheduleFrame() {
        if (frameScheduled || closed || swapChain == null || framing == null || width < 1 || height < 1) return
        frameScheduled = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun renderFrame(frameTimeNanos: Long) {
        frameScheduled = false
        val loaded = session ?: return
        val chain = swapChain ?: return
        val framing = framing ?: return
        if (closed || width < 1 || height < 1 || surface?.isValid != true) return
        updateLive {
            if (!loaded.draw(chain, width, height, view, framing, frameTimeNanos) && frameRetries++ < MAX_SKIPPED_FRAMES) {
                scheduleFrame()
            }
        }
    }

    private fun updateLive(action: () -> Unit) {
        try {
            action()
        } catch (error: RuntimeException) {
            // The surface can disappear independently of the app (window removal / GPU reset).
            // The next detach or close still owns cleanup.
            Log.w(TAG, "3D live surface operation failed.", error)
        }
    }

    private suspend fun <T> onRenderer(action: () -> T): T = suspendCancellableCoroutine { continuation ->
        if (!postOpen {
                if (continuation.isActive) continuation.resumeWith(runCatching(action))
            }) {
            continuation.resumeWith(Result.failure(IllegalStateException("The 3D renderer is closed.")))
        }
    }

    private fun postOpen(action: () -> Unit): Boolean = synchronized(lifecycleLock) {
        !closed && handler.post(action)
    }

    private companion object {
        const val TAG = "Model3DRenderer"
        const val MAX_SKIPPED_FRAMES = 8
        const val READBACK_TIMEOUT_MS = 15_000L
    }
}

private class FilamentSession : AutoCloseable {
    private val entities = EntityManager.get()
    private var engine: Engine? = null
    private var scene: Scene? = null
    private var renderer: Renderer? = null
    private var captureRenderer: Renderer? = null
    private var filamentView: View? = null
    private var cameraEntity = 0
    private lateinit var camera: Camera
    private var lightEntity = 0
    private var fillLightEntity = 0
    private var ambient: IndirectLight? = null
    private var materials: UbershaderProvider? = null
    private var loader: AssetLoader? = null
    private var asset: FilamentAsset? = null
    private var primitives = emptyList<Primitive>()
    private var white: MaterialInstance? = null
    private var whiteDoubleSided: MaterialInstance? = null
    private var isWhite = false
    private lateinit var center: FloatArray
    private lateinit var normalizedExtent: FloatArray
    private var scale = 1f
    private var rootTransform = 0
    private val transform = FloatArray(16)

    fun load(bytes: ByteBuffer) {
        val engine = Engine.create(Engine.Backend.OPENGL).also { this.engine = it }
        val provider = UbershaderProvider(engine).also { materials = it }
        val loader = AssetLoader(engine, provider, entities).also { this.loader = it }
        val asset = loader.createAsset(bytes)?.also { this.asset = it }
            ?: throw IOException("Filament could not read the GLB model.")
        val resourceLoader = ResourceLoader(engine)
        val renderables = asset.renderableEntities
        try {
            resourceLoader.loadResources(asset)
            // JNI in Filament 1.82 reads the array length even though the Java API allows null.
            if (renderables.isEmpty() || asset.popRenderables(IntArray(renderables.size)) != renderables.size) {
                throw IOException("Filament could not load all GLB geometry or textures.")
            }
        } finally {
            resourceLoader.destroy()
        }
        val bounds = asset.boundingBox
        center = bounds.center
        val extent = bounds.halfExtent
        val radius = hypot(hypot(extent[0].toDouble(), extent[1].toDouble()), extent[2].toDouble())
        val normalizedScale = (1.0 / radius).toFloat()
        if (!normalizedScale.isFinite() || normalizedScale <= 0f || center.any { !it.isFinite() } ||
            center.any { !(it * normalizedScale).isFinite() }
        ) {
            throw IOException("The 3D model has invalid or empty bounds.")
        }
        scale = normalizedScale
        normalizedExtent = FloatArray(3) { extent[it] * scale }
        rootTransform = engine.transformManager.getInstance(asset.root)
        asset.releaseSourceData()

        val scene = engine.createScene().also { this.scene = it }
        scene.addEntities(renderables)
        cameraEntity = entities.create()
        camera = engine.createCamera(cameraEntity)
        camera.lookAt(0.0, 0.0, CAMERA_DISTANCE, 0.0, 0.0, 0.0)
        camera.setExposure(16f, 1f / 125f, 100f)
        configureLighting(engine, scene)
        filamentView = engine.createView().apply {
            setScene(scene)
            setCamera(this@FilamentSession.camera)
            blendMode = View.BlendMode.TRANSLUCENT
            antiAliasing = View.AntiAliasing.FXAA
            dithering = View.Dithering.NONE
        }
        renderer = createRenderer(engine)
        collectMaterials(engine, renderables)
    }

    fun createSwapChain(surface: Surface): SwapChain =
        checkNotNull(engine).createSwapChain(surface, SwapChainFlags.CONFIG_TRANSPARENT)

    fun destroyLiveSwapChain(chain: SwapChain) {
        val engine = checkNotNull(engine)
        engine.destroySwapChain(chain)
        engine.flushAndWait()
    }

    fun draw(
        chain: SwapChain, width: Int, height: Int, view: Model3DView,
        framing: Model3DFraming, frameTimeNanos: Long,
    ): Boolean {
        val renderer = checkNotNull(renderer)
        applyView(view, width, height, framing)
        if (!renderer.beginFrame(chain, frameTimeNanos)) return false
        try {
            renderer.render(checkNotNull(filamentView))
        } finally {
            renderer.endFrame()
        }
        return true
    }

    fun capture(
        view: Model3DView, side: Int, aspect: Double, handler: Handler, readback: CompletableDeferred<ByteBuffer>,
    ) {
        val engine = checkNotNull(engine)
        val pixels = ByteBuffer.allocateDirect(side * side * 4)
        val renderer = captureRenderer ?: createRenderer(engine).also { captureRenderer = it }
        val chain = engine.createSwapChain(side, side, SwapChainFlags.CONFIG_TRANSPARENT)
        try {
            applyView(view, side, side, Model3DFraming(aspect = aspect))
            if (!renderer.beginFrame(chain, 0)) {
                throw IOException("Filament could not start an offscreen 3D frame.")
            }
            try {
                renderer.render(checkNotNull(filamentView))
                renderer.readPixels(
                    0, 0, side, side,
                    PixelBufferDescriptor(pixels, Texture.Format.RGBA, Texture.Type.UBYTE, 1, 0, 0, 0, handler, Runnable {
                        pixels.rewind()
                        readback.complete(pixels)
                    }),
                )
            } finally {
                renderer.endFrame()
            }
        } finally {
            // The readback was queued before swap chain destruction. Flush even when no TextureView
            // is attached, as there will be no subsequent live frame to submit those commands.
            engine.destroySwapChain(chain)
            engine.flushAndWait()
        }
    }

    private fun setModelRotation(view: Model3DView) {
        val yaw = view.yaw.bounded(-180f, 180f, 0f)
        val pitch = view.pitch.bounded(-90f, 90f, 0f)
        Matrix.setRotateM(transform, 0, pitch, 1f, 0f, 0f)
        Matrix.rotateM(transform, 0, -yaw, 0f, 1f, 0f)
    }

    fun fitPreview(view: Model3DView, aspect: Double, side: Int): Model3DView {
        setModelRotation(view)
        // Filament's camera shift is a fraction of the full viewport span.
        val xScale = 2.0 * maxOf(1.0, aspect) * TAN_HALF_FOV
        val yScale = 2.0 * maxOf(1.0, 1.0 / aspect) * TAN_HALF_FOV
        val corner = FloatArray(4)
        val rotated = FloatArray(4)
        var minX = 0.0
        var maxX = 0.0
        var minY = 0.0
        var maxY = 0.0
        // Project the eight corners of the centered model bounds at 1x zoom. All
        // corners are in front of the camera, so these extrema enclose the mesh.
        for (index in 0..7) {
            for (axis in 0..2) {
                corner[axis] = if (index and (1 shl axis) == 0) -normalizedExtent[axis] else normalizedExtent[axis]
            }
            Matrix.multiplyMV(rotated, 0, transform, 0, corner, 0)
            val depth = CAMERA_DISTANCE - rotated[2]
            val x = rotated[0] / (depth * xScale)
            val y = -rotated[1] / (depth * yScale)
            minX = minOf(minX, x)
            maxX = maxOf(maxX, x)
            minY = minOf(minY, y)
            maxY = maxOf(maxY, y)
        }

        val limit = 0.5 - PREVIEW_MARGIN_PIXELS.toDouble() / side
        val zoom = minOf(
            view.zoom.bounded(0.3f, 5f, 1f).toDouble(),
            2.0 * limit / maxOf(maxX - minX, maxY - minY),
        ).toFloat()
        fun fitPan(pan: Float, min: Double, max: Double): Float {
            val lower = maxOf(-1.0, -limit - min * zoom).toFloat()
            val upper = minOf(1.0, limit - max * zoom).toFloat()
            return pan.bounded(-1f, 1f, 0f).coerceIn(lower, maxOf(lower, upper))
        }
        return view.copy(zoom = zoom, panX = fitPan(view.panX, minX, maxX), panY = fitPan(view.panY, minY, maxY))
    }

    private fun applyView(view: Model3DView, width: Int, height: Int, framing: Model3DFraming) {
        val engine = checkNotNull(engine)
        val zoom = view.zoom.bounded(0.3f, 5f, 1f)
        setModelRotation(view)
        Matrix.scaleM(transform, 0, scale, scale, scale)
        Matrix.translateM(transform, 0, -center[0], -center[1], -center[2])
        engine.transformManager.setTransform(rootTransform, transform)

        val aspect = framing.aspect
        val fov = Math.toDegrees(2.0 * atan(TAN_HALF_FOV / zoom))
        val direction = if (aspect >= 1.0) Camera.Fov.VERTICAL else Camera.Fov.HORIZONTAL
        camera.setProjection(fov, aspect, 0.1, 12.0, direction)
        camera.setScaling(framing.scaleX, framing.scaleY)
        camera.setShift(
            framing.shiftX + view.panX.bounded(-1f, 1f, 0f) * framing.scaleX,
            framing.shiftY - view.panY.bounded(-1f, 1f, 0f) * framing.scaleY,
        )
        checkNotNull(filamentView).viewport = Viewport(0, 0, width, height)

        val lightYaw = Math.toRadians(view.lightYaw.bounded(-180f, 180f, -35f).toDouble())
        val lightPitch = Math.toRadians(view.lightPitch.bounded(-90f, 90f, 45f).toDouble())
        val lights = engine.lightManager
        val key = lights.getInstance(lightEntity)
        lights.setDirection(
            key,
            (-sin(lightYaw) * cos(lightPitch)).toFloat(),
            (-sin(lightPitch)).toFloat(),
            (-cos(lightYaw) * cos(lightPitch)).toFloat(),
        )
        lights.setIntensity(key, KEY_LUX * view.lightIntensity.bounded(0f, 3f, 1f))
        if (isWhite != view.whiteModel) {
            val renderables = engine.renderableManager
            primitives.forEach { primitive ->
                val material = if (view.whiteModel) {
                    if (primitive.doubleSided) checkNotNull(whiteDoubleSided) else checkNotNull(white)
                } else primitive.material
                renderables.setMaterialInstanceAt(primitive.renderable, primitive.index, material)
            }
            isWhite = view.whiteModel
        }
    }

    private fun configureLighting(engine: Engine, scene: Scene) {
        ambient = IndirectLight.Builder()
            .irradiance(1, floatArrayOf(0.65f, 0.65f, 0.65f))
            .intensity(14_000f)
            .build(engine)
        scene.indirectLight = ambient

        lightEntity = entities.create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1f, 1f, 1f)
            .direction(0f, -1f, -1f)
            .intensity(KEY_LUX)
            .castShadows(true)
            .shadowOptions(LightManager.ShadowOptions().apply { mapSize = 1024 })
            .build(engine, lightEntity)
        scene.addEntity(lightEntity)

        fillLightEntity = entities.create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .direction(-0.6f, 0.2f, 0.7f)
            .intensity(8_000f)
            .build(engine, fillLightEntity)
        scene.addEntity(fillLightEntity)
    }

    private fun createRenderer(engine: Engine): Renderer = engine.createRenderer().apply {
        setClearOptions(Renderer.ClearOptions().apply {
            setClearColor(0.0, 0.0, 0.0, 0.0)
            clear = true
        })
    }

    private fun collectMaterials(engine: Engine, renderables: IntArray) {
        val manager = engine.renderableManager
        primitives = buildList {
            for (entity in renderables) {
                val renderable = manager.getInstance(entity)
                for (index in 0 until manager.getPrimitiveCount(renderable)) {
                    val material = manager.getMaterialInstanceAt(renderable, index)
                    add(Primitive(renderable, index, material, material.isDoubleSided))
                }
            }
        }
        white = createWhiteMaterial(doubleSided = false)
        whiteDoubleSided = createWhiteMaterial(doubleSided = true)
    }

    private fun createWhiteMaterial(doubleSided: Boolean): MaterialInstance {
        val config = MaterialProvider.MaterialKey().apply { this.doubleSided = doubleSided }
        val provider = checkNotNull(materials)
        val material = provider.createMaterialInstance(config, IntArray(8), "PockRef matte", null)
            ?: throw IOException("Filament could not create the 3D model's matte material.")
        return material.apply {
            setParameter("baseColorFactor", 0.72f, 0.72f, 0.72f, 1f)
            setParameter("metallicFactor", 0f)
            setParameter("roughnessFactor", 0.86f)
            setParameter("emissiveFactor", 0f, 0f, 0f)
        }
    }

    override fun close() {
        val engine = engine ?: return
        try {
            filamentView?.let(engine::destroyView)
            captureRenderer?.let(engine::destroyRenderer)
            renderer?.let(engine::destroyRenderer)
            scene?.let(engine::destroyScene)
            asset?.let { loader?.destroyAsset(it) }
            white?.let(engine::destroyMaterialInstance)
            whiteDoubleSided?.let(engine::destroyMaterialInstance)
            loader?.destroy()
            materials?.let {
                it.destroyMaterials()
                it.destroy()
            }
            ambient?.let(engine::destroyIndirectLight)
            for (entity in intArrayOf(cameraEntity, lightEntity, fillLightEntity)) {
                if (entity != 0) {
                    engine.destroyEntity(entity)
                    entities.destroy(entity)
                }
            }
        } finally {
            this.engine = null
            engine.destroy()
        }
    }

    private fun Float.bounded(min: Float, max: Float, fallback: Float): Float =
        if (isFinite()) coerceIn(min, max) else fallback

    private data class Primitive(
        val renderable: Int,
        val index: Int,
        val material: MaterialInstance,
        val doubleSided: Boolean,
    )

    private companion object {
        const val CAMERA_DISTANCE = 4.0
        val TAN_HALF_FOV = tan(Math.toRadians(35.0) / 2.0)
        const val PREVIEW_MARGIN_PIXELS = 4
        const val KEY_LUX = 56_000f
    }
}

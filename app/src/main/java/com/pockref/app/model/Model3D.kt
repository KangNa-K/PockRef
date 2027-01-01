package com.pockref.app.model

import com.pockref.app.core.CoreSourceRef
import org.json.JSONObject

const val GLB_MIME_TYPE = "model/gltf-binary"

internal fun isGlbDocument(name: String?, mimeType: String?): Boolean =
    mimeType.equals(GLB_MIME_TYPE, ignoreCase = true) ||
        name?.endsWith(".glb", ignoreCase = true) == true

data class Model3D(
    val source: CoreSourceRef,
    val view: Model3DView = Model3DView(),
)

data class Model3DView(
    val yaw: Float = 35f,
    val pitch: Float = 12f,
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val lightYaw: Float = -35f,
    val lightPitch: Float = 45f,
    val lightIntensity: Float = 1f,
    val whiteModel: Boolean = false,
)

/** A draft shared by the current canvas host and its recreated rendering surface. */
class Model3DEditSession(val imageId: String, val floatingWindow: Boolean, var view: Model3DView)

/** The core exchanges bounded file references. A disk codec supplies its own trusted source. */
internal object Model3DJson {
    fun encode(model: Model3D): JSONObject = JSONObject()
        .put("source", JSONObject()
            .put("path", model.source.path)
            .put("offset", model.source.offset.toLong())
            .put("length", model.source.length.toLong())
            .put("hash", model.source.hash ?: JSONObject.NULL))
        .put("view", encodeView(model.view))

    fun decode(json: JSONObject): Model3D {
        val source = json.getJSONObject("source")
        return Model3D(
            CoreSourceRef(
                source.getString("path"),
                source.get("offset").toString().toULong(),
                source.get("length").toString().toULong(),
                source.optString("hash").takeUnless { source.isNull("hash") || it.isEmpty() },
            ),
            decodeView(json.getJSONObject("view")),
        )
    }

    fun encodeView(view: Model3DView): JSONObject = JSONObject()
        .put("yaw", view.yaw).put("pitch", view.pitch).put("zoom", view.zoom)
        .put("panX", view.panX).put("panY", view.panY)
        .put("lightYaw", view.lightYaw).put("lightPitch", view.lightPitch)
        .put("lightIntensity", view.lightIntensity).put("whiteModel", view.whiteModel)

    fun decodeView(view: JSONObject): Model3DView {
        fun read(key: String, range: ClosedFloatingPointRange<Float>): Float {
            val value = view.getDouble(key).toFloat()
            require(value.isFinite() && value in range) { "3D 模型参数无效（$key）" }
            return value
        }
        return Model3DView(
            yaw = read("yaw", -360f..360f),
            pitch = read("pitch", -90f..90f),
            zoom = read("zoom", 0.3f..5f),
            panX = read("panX", -1f..1f),
            panY = read("panY", -1f..1f),
            lightYaw = read("lightYaw", -180f..180f),
            lightPitch = read("lightPitch", -90f..90f),
            lightIntensity = read("lightIntensity", 0f..3f),
            whiteModel = view.getBoolean("whiteModel"),
        )
    }
}

package com.pockref.app.model3d

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.core.CoreSourceRef
import com.pockref.app.model.Model3DView
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class GlbRenderSceneTest {
    @Test
    fun rendererInputKeepsOnlyTheDefaultSceneGeometry() {
        val metadata = """
            {
                "asset":{"version":"2.0"},
                "scene":1,"scenes":[{"nodes":[0]},{"name":"active/scene","nodes":[1]}],
                "nodes":[{"mesh":0},{"children":[2]},{"mesh":0},{"mesh":0}],
                "meshes":[{"primitives":[{"attributes":{"POSITION":0}}]}],
                "accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3",
                              "min":[0,0,0],"max":[1,1,0]}],
                "bufferViews":[{"buffer":0,"byteLength":36}],"buffers":[{"byteLength":36}]
            }
        """.trimIndent().encodeToByteArray()
        val positions = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN).apply {
            floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f).forEach { putFloat(it) }
        }.array()
        val original = glb(metadata, positions)

        val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("default-scene-", ".glb", directory)
        try {
            file.writeBytes(original)
            val render = GlbValidator.openRenderAsset(CoreSourceRef(file.path, length = original.size.toULong()))
            render.position(12)
            val json = ByteArray(render.int)
            assertEquals(0x4e4f534a, render.int)
            render.get(json)
            val renderJson = json.decodeToString()
            assertTrue(renderJson.contains("\"name\":\"active/scene\""))
            val selected = JSONObject(renderJson)
            assertEquals(0, selected.getInt("scene"))
            val scenes = selected.getJSONArray("scenes")
            assertEquals(1, scenes.length())
            assertEquals(1, scenes.getJSONObject(0).getJSONArray("nodes").getInt(0))
            val nodes = selected.getJSONArray("nodes")
            assertFalse(nodes.getJSONObject(0).has("mesh"))
            assertFalse(nodes.getJSONObject(3).has("mesh"))
            assertEquals(2, nodes.getJSONObject(1).getJSONArray("children").getInt(0))
            assertEquals(0, nodes.getJSONObject(2).getInt("mesh"))
            assertEquals(positions.size, render.int)
            assertEquals(0x004e4942, render.int)
            assertArrayEquals(positions, ByteArray(render.remaining()).also { render.get(it) })
            assertArrayEquals(original, file.readBytes())
        } finally {
            file.delete()
        }
    }

    @Test
    fun savedPreviewFitsModelWithoutChangingViewsThatAlreadyFit() = runBlocking {
        val metadata = """
            {
                "asset":{"version":"2.0"},"scene":0,"scenes":[{"nodes":[0]}],"nodes":[{"mesh":0}],
                "meshes":[{"primitives":[{"attributes":{"POSITION":0},"material":0}]}],
                "materials":[{"doubleSided":true}],
                "accessors":[{"bufferView":0,"componentType":5126,"count":6,"type":"VEC3",
                              "min":[-1,-0.34,0],"max":[1,0.34,0]}],
                "bufferViews":[{"buffer":0,"byteLength":72}],"buffers":[{"byteLength":72}]
            }
        """.trimIndent().encodeToByteArray()
        val coordinates = floatArrayOf(
            -1f, -.34f, 0f, 1f, -.34f, 0f, 1f, .34f, 0f,
            -1f, -.34f, 0f, 1f, .34f, 0f, -1f, .34f, 0f,
        )
        val positions = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN).apply {
            coordinates.forEach { putFloat(it) }
        }.array()
        val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("preview-fit-", ".glb", directory)
        try {
            file.writeBytes(glb(metadata, positions))
            Model3DRenderer(CoreSourceRef(file.path, length = file.length().toULong())).use { renderer ->
                renderer.initialize()
                val front = Model3DView(yaw = 0f, pitch = 0f)
                val safe = front.copy(zoom = .8f, panX = .1f, panY = -.1f)
                assertNull(renderer.snapshotForEdit(safe, safe, aspect = 1.0))
                val relit = safe.copy(lightYaw = 20f)
                val relitPreview = checkNotNull(renderer.snapshotForEdit(relit, safe, aspect = 1.0))
                assertEquals(relit, relitPreview.view)
                assertTransparentMargins(relitPreview.png)

                val shifted = front.copy(panX = -.9f, panY = .9f)
                val shiftedPreview = checkNotNull(renderer.snapshotForEdit(shifted, shifted, aspect = 1.0))
                assertEquals(shifted.zoom, shiftedPreview.view.zoom, 0f)
                assertTrue(shiftedPreview.view.panX in shifted.panX..0f)
                assertTrue(shiftedPreview.view.panY in 0f..shifted.panY)
                assertTransparentMargins(shiftedPreview.png)

                val enlarged = front.copy(zoom = 5f)
                val enlargedPreview = checkNotNull(renderer.snapshotForEdit(enlarged, front, aspect = 1.0))
                assertTrue(enlargedPreview.view.zoom < enlarged.zoom)
                assertEquals(0f, enlargedPreview.view.panX, .00001f)
                assertEquals(0f, enlargedPreview.view.panY, .00001f)
                assertTransparentMargins(enlargedPreview.png)

                val rotated = enlarged.copy(yaw = -25f, pitch = 30f, panX = 1f, panY = -1f, whiteModel = true)
                val rotatedPreview = checkNotNull(renderer.snapshotForEdit(rotated, front, aspect = .7))
                val fitted = rotatedPreview.view
                assertTrue(fitted.zoom < rotated.zoom && fitted.panX < rotated.panX && fitted.panY > rotated.panY)
                assertEquals(rotated, fitted.copy(zoom = rotated.zoom, panX = rotated.panX, panY = rotated.panY))
                assertTransparentMargins(rotatedPreview.png)
                assertNull(renderer.snapshotForEdit(fitted, fitted, aspect = .7))
            }
        } finally {
            file.delete()
        }
    }

    private fun assertTransparentMargins(png: ByteArray) {
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
        try {
            val side = bitmap.width
            assertEquals(2048, side)
            assertEquals(side, bitmap.height)
            val row = IntArray(side)
            var visible = 0
            for (y in 0 until side) {
                bitmap.getPixels(row, 0, side, 0, y, side, 1)
                for (x in row.indices) {
                    if (row[x] ushr 24 == 0) continue
                    // Allow one pixel of FXAA and rounding at the edge of the 4px margin.
                    assertTrue("Preview touches the edge at ($x, $y)", x in 3 until side - 3 && y in 3 until side - 3)
                    visible++
                }
            }
            assertTrue("Preview must contain the model", visible > side * side / 10)
        } finally {
            bitmap.recycle()
        }
    }

    private fun glb(metadata: ByteArray, positions: ByteArray): ByteArray {
        val jsonLength = (metadata.size + 3) and -4
        val size = 28 + jsonLength + positions.size
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546c67).putInt(2).putInt(size)
            putInt(jsonLength).putInt(0x4e4f534a).put(metadata)
            repeat(jsonLength - metadata.size) { put(0x20.toByte()) }
            putInt(positions.size).putInt(0x004e4942).put(positions)
        }.array()
    }
}

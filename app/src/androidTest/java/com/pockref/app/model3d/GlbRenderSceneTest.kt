package com.pockref.app.model3d

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.core.CoreSourceRef
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val jsonLength = (metadata.size + 3) and -4
        val size = 28 + jsonLength + positions.size
        val original = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546c67).putInt(2).putInt(size)
            putInt(jsonLength).putInt(0x4e4f534a).put(metadata)
            repeat(jsonLength - metadata.size) { put(0x20.toByte()) }
            putInt(positions.size).putInt(0x004e4942).put(positions)
        }.array()

        val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("default-scene-", ".glb", directory)
        try {
            file.writeBytes(original)
            val render = GlbValidator.openRenderAsset(CoreSourceRef(file.path, length = size.toULong()))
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
}

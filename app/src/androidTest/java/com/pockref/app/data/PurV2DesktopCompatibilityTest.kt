package com.pockref.app.data

import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pockref.app.core.CoreSourceRef
import com.pockref.app.model.CanvasMarkupStroke
import com.pockref.app.model.CanvasMarkupText
import com.pockref.app.model.CropRect
import com.pockref.app.model.Model3D
import com.pockref.app.model.PockRefScene
import com.pockref.app.model.SceneGroup
import com.pockref.app.model.SceneImage
import com.pockref.app.model.Size2D
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.hypot
import kotlin.math.cos
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real SQLite/Bitmap tests: a PockRef-only round trip cannot detect Qt SQL encoding errors. */
@RunWith(AndroidJUnit4::class)
class PurV2DesktopCompatibilityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val codec = PurSceneCodec()

    @Test
    fun v1RangesBeyondUnsignedIntDoNotReadAnEarlierImage() {
        val expected = asset("image-1.png")
        val source = File.createTempFile("pockref-v1-large-offset-", ".pur", context.cacheDir)
        val imageOffset = (1L shl 32) + 224L
        val parser = PurFileParser()
        try {
            RandomAccessFile(source, "rw").use { file ->
                val version = "1.3.1".toByteArray(Charsets.UTF_16BE)
                file.writeInt(version.size)
                file.write(version)
                file.writeShort(1)
                file.writeShort(0)
                file.writeLong(imageOffset + expected.size)
                file.writeInt(0)
                file.writeInt(0)
                // A wrapped Int offset would select this unrelated image.
                file.seek(224L)
                file.write(asset("image-2.png"))
                file.seek(imageOffset)
                file.write(expected)
                file.writeInt(1)
                file.writeLong(imageOffset)
                file.writeLong(imageOffset + expected.size)
            }

            val image = parser.parseFromFile(source).images.single()
            assertEquals(-1, image.imageByteOffset)
            assertEquals(imageOffset, image.sourceOffset)
            assertEquals(expected.size.toLong(), image.sourceLength)
            parser.release()
            assertArrayEquals(expected, ImageSourceReader.read(image))
        } finally {
            parser.release()
            source.delete()
        }
    }

    @Test
    fun v2SavingUsesTheFileRangeAndPublishedBackingSurvivesRebind() {
        val expected = asset("image-1.png")
        val source = File.createTempFile("pockref-v2-file-source-", ".bin", context.cacheDir)
        var saved: File? = null
        var next: File? = null
        var retained: File? = null
        try {
            source.outputStream().use { output ->
                output.write(ByteArray(17))
                output.write(expected)
                output.write(asset("image-2.png"))
            }
            val original = image(3, Offset.Zero).copy(
                sourcePath = source.absolutePath,
                sourceOffset = 17,
                sourceLength = expected.size.toLong(),
            )
            val savedFile = save(PockRefScene(images = listOf(original)), "android-file-range.pur")
            saved = savedFile
            withDatabase(savedFile) { db ->
                db.rawQuery("SELECT data FROM images", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertArrayEquals(expected, cursor.getBlob(0))
                }
            }
            val loaded = codec.readFromFile(savedFile).images.single()
            retained = File(loaded.sourcePath!!)
            val nextFile = save(sampleScene(), "android-file-range-next.pur")
            next = nextFile
            codec.readFromFile(nextFile)
            codec.release()
            assertArrayEquals(expected, ImageSourceReader.read(loaded))
        } finally {
            codec.release()
            retained?.delete()
            source.delete()
            saved?.delete()
            next?.delete()
        }
    }

    @Test
    fun savedGeometryMatchesDesktopStreamsAndWorldCoordinates() {
        val scene = sampleScene()
        val file = save(scene, "android-fixed.pur")
        withDatabase(file) { db ->
            db.rawQuery("SELECT transform, typeof(transform), sort_order, typeof(sort_order) FROM items ORDER BY id", null).use { cursor ->
                scene.images.forEach { image ->
                    assertTrue(cursor.moveToNext())
                    assertEquals("text", cursor.getString(1))
                    assertEquals("text", cursor.getString(3))
                    val payload = cursor.getString(0).toByteArray(Charsets.ISO_8859_1)
                    // Negative/fractional values exercise bytes that UTF-8 decoding would corrupt.
                    assertTrue(payload.any { it.toInt() < 0 })
                    val matrix = readTransform(payload)
                    listOf(-120.0 to -80.0, 120.0 to -80.0, 120.0 to 80.0, -120.0 to 80.0, 0.0 to 0.0).forEach { (x, y) ->
                        val angle = Math.toRadians(image.rotationDegrees.toDouble())
                        val sx = x * image.displaySize.width * image.scale / 240 * if (image.flipX) -1 else 1
                        val sy = y * image.displaySize.height * image.scale / 160 * if (image.flipY) -1 else 1
                        assertEquals(image.center.x + sx * cos(angle) - sy * sin(angle), matrix[0] * x + matrix[3] * y + matrix[6], 0.0001)
                        assertEquals(image.center.y + sx * sin(angle) + sy * cos(angle), matrix[1] * x + matrix[4] * y + matrix[7], 0.0001)
                    }
                    assertEquals(0.0, matrix[2], 0.0)
                    assertEquals(0.0, matrix[5], 0.0)
                    assertEquals(1.0, matrix[8], 0.0)
                }
            }
            // Captured from a rectangle saved by desktop PureRef, independently of this writer.
            val nativePath = asset("desktop-rectangle-240x160.bin")
            db.rawQuery("SELECT image_bounds, typeof(image_bounds), image_transform, typeof(image_transform) FROM items_images", null).use { cursor ->
                var count = 0
                while (cursor.moveToNext()) {
                    count++
                    assertEquals("text", cursor.getString(1))
                    assertArrayEquals(nativePath, cursor.getString(0).toByteArray(Charsets.ISO_8859_1))
                    assertEquals("text", cursor.getString(3))
                    val matrix = readTransform(cursor.getString(2).toByteArray(Charsets.ISO_8859_1))
                    assertArrayEquals(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, -120.0, -80.0, 1.0), matrix, 0.0)
                }
                assertEquals(3, count)
            }
        }
        val loaded = codec.readFromFile(file)
        assertEquals(3, loaded.images.size)
        scene.images.zip(loaded.images).forEach { (expected, actual) ->
            assertEquals(expected.center.x, actual.center.x, 0.001f)
            assertEquals(expected.center.y, actual.center.y, 0.001f)
            assertEquals(expected.displaySize.width * expected.scale, actual.displaySize.width, 0.001f)
            assertEquals(expected.displaySize.height * expected.scale, actual.displaySize.height, 0.001f)
        }
    }

    @Test
    fun allQtValuesUseTextWhileImageAndPrivateMetadataRemainBinary() {
        val scene = sampleScene().let { scene ->
            scene.copy(
                groups = listOf(SceneGroup(name = "Native group", imageIds = scene.images.take(2).map { it.id })),
                markupTexts = listOf(CanvasMarkupText(text = "Geometry check", position = Offset(-125.5f, 321.25f), fontSize = 24f)),
                markupStrokes = listOf(CanvasMarkupStroke(points = listOf(Offset(-180.25f, 250.5f), Offset(140.75f, 250.5f)))),
            )
        }
        val file = save(scene, "android-fixed-group-markup.pur")
        withDatabase(file) { db ->
            listOf("items" to "transform", "items" to "sort_order", "items_images" to "image_transform",
                "items_images" to "image_bounds", "metadata" to "view_transform", "items_notes" to "fixed_size",
                "items_drawings" to "strokes", "images" to "data", "pockref_metadata" to "json").forEach { (table, column) ->
                db.rawQuery("SELECT typeof($column) FROM $table", null).use { cursor ->
                    assertTrue("Missing $table.$column", cursor.moveToFirst())
                    do {
                        assertEquals("$table.$column", if (table in setOf("images", "pockref_metadata")) "blob" else "text", cursor.getString(0))
                    } while (cursor.moveToNext())
                }
            }
            db.rawQuery("SELECT data FROM images ORDER BY id", null).use { cursor ->
                scene.images.forEach { image ->
                    assertTrue(cursor.moveToNext())
                    assertArrayEquals(image.imageBytes, cursor.getBlob(0))
                }
            }
        }
        val loaded = codec.readFromFile(file)
        assertFalse("Shared native notes/drawings belong to annotation layers", loaded.requiresGroupFlattening)
        assertEquals(1, loaded.groups.size)
        assertEquals(2, loaded.groups.single().imageIds.size)
        assertEquals("Geometry check", loaded.markupTexts.single().text)
        assertEquals(1, loaded.markupStrokes.size)
    }

    @Test
    fun glbSaveAndReopenPreservesPreviewAndEditableModel() {
        val preview = asset("image-1.png")
        val glb = File.createTempFile("pockref-desktop-glb-", ".glb", context.cacheDir)
        val saved = File(context.filesDir, "android-glb-desktop-compatibility.pur")
        try {
            val modelBytes = minimalGlb()
            glb.writeBytes(modelBytes)
            val image = image(1, Offset.Zero).copy(
                name = "Model preview.png",
                imageBytes = preview,
                model3D = Model3D(CoreSourceRef(glb.absolutePath, length = modelBytes.size.toULong())),
            )
            codec.writePureRefCompatible(PockRefScene(name = "GLB desktop compatibility", images = listOf(image)),
                saved.outputStream(), context.cacheDir)

            withDatabase(saved) { db ->
                db.rawQuery("SELECT data, format, source_type FROM images", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    val payload = cursor.getBlob(0)
                    assertArrayEquals("PureRef must receive the static PNG preview", preview,
                        payload.copyOfRange(0, preview.size))
                    assertEquals("PNG", cursor.getString(1))
                    assertEquals(1, cursor.getInt(2))
                }
                db.rawQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name LIKE 'pockref_%'", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("PureRef must retain GLB data without private SQLite tables", 0, cursor.getInt(0))
                }
                db.rawQuery("SELECT data FROM images", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    val payload = cursor.getBlob(0)
                    assertArrayEquals(preview, payload.copyOfRange(0, preview.size))
                    assertTrue(payload.copyOfRange(payload.size - 9, payload.size)
                        .contentEquals("PockRef3D".toByteArray(Charsets.US_ASCII)))
                }
            }

            val reopened = codec.readFromFile(saved).images.single()
            assertArrayEquals(preview, ImageSourceReader.read(reopened))
            val restoredModel = requireNotNull(reopened.model3D)
            RandomAccessFile(restoredModel.source.path, "r").use { input ->
                input.seek(restoredModel.source.offset.toLong())
                val restored = ByteArray(restoredModel.source.length.toInt())
                input.readFully(restored)
                assertArrayEquals(modelBytes, restored)
            }
        } finally {
            codec.release()
            glb.delete()
            saved.delete()
        }
    }

    @Test
    fun nativeMarkupGroupsStillRequireFlatteningForUnrepresentedOrMixedContents() {
        val images = sampleScene().images
        val scene = PockRefScene(
            images = images,
            groups = listOf(SceneGroup(name = "Image group", imageIds = images.take(2).map { it.id })),
            markupTexts = listOf(CanvasMarkupText(text = "Shared note", position = Offset.Zero, fontSize = 24f)),
            markupStrokes = listOf(CanvasMarkupStroke(points = listOf(Offset.Zero, Offset(10f, 10f)))),
        )
        val mutations: List<Pair<String, (SQLiteDatabase) -> Unit>> = listOf(
            "missing-shared-document" to { db -> db.execSQL("DELETE FROM pockref_metadata") },
            "uncovered-native-note" to { db ->
                db.execSQL("UPDATE items SET id = id + 10000 WHERE id IN (SELECT id FROM items_notes)")
                db.execSQL("UPDATE items_notes SET id = id + 10000")
            },
            "unsupported-shared-document" to { db ->
                val metadata = db.rawQuery("SELECT json FROM pockref_metadata", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    JSONObject(String(cursor.getBlob(0), Charsets.UTF_8))
                }
                metadata.getJSONObject("annotationDocument").put("schemaVersion", Int.MAX_VALUE)
                db.execSQL("UPDATE pockref_metadata SET json=?", arrayOf(metadata.toString().toByteArray(Charsets.UTF_8)))
            },
            "unknown-native-item" to { db -> db.execSQL("DELETE FROM items_notes") },
            "mixed-image-and-markup-group" to { db ->
                db.execSQL("""
                    UPDATE items SET parent = (
                        SELECT MIN(parent) FROM items
                        WHERE id IN (SELECT id FROM items_images) AND parent >= 0
                    )
                    WHERE id IN (SELECT id FROM items_notes)
                """.trimIndent())
            },
            "nested-markup-group" to { db ->
                db.execSQL("""
                    UPDATE items SET parent = (
                        SELECT MIN(parent) FROM items
                        WHERE id IN (SELECT id FROM items_images) AND parent >= 0
                    )
                    WHERE id IN (SELECT parent FROM items WHERE id IN (SELECT id FROM items_notes))
                """.trimIndent())
            },
        )
        for ((name, mutation) in mutations) {
            val file = save(scene, "android-markup-group-$name.pur")
            try {
                assertFalse("$name starts with supported annotation groups", codec.readFromFile(file).requiresGroupFlattening)
                rewriteDatabase(file, mutation)
                assertTrue(name, codec.readFromFile(file).requiresGroupFlattening)
            } finally {
                codec.release()
                file.delete()
            }
        }
    }

    @Test
    fun previousBinaryGeometryCanBeOpenedAndResavedWithoutLosingLayout() {
        // Same native desktop scene, converted to the previous Android BLOB/short-path encoding.
        val broken = File(context.cacheDir, "previous-android.pur").apply { writeBytes(asset("previous-android.pur")) }
        val native = File(context.cacheDir, "desktop-native.pur").apply { writeBytes(asset("desktop-native.pur")) }
        val expected = codec.readFromFile(native)
        val oldScene = codec.readFromFile(broken)
        assertEquals(3, oldScene.images.size)
        expected.images.zip(oldScene.images).forEach { (a, b) ->
            assertEquals(a.center.x, b.center.x, 0f)
            assertEquals(a.center.y, b.center.y, 0f)
            assertEquals(a.displaySize, b.displaySize)
        }
        val repaired = save(oldScene, "android-repaired.pur")
        withDatabase(repaired) { db ->
            db.rawQuery("SELECT transform, typeof(transform) FROM items ORDER BY id", null).use { cursor ->
                expected.images.forEach { image ->
                    assertTrue(cursor.moveToNext())
                    assertEquals("text", cursor.getString(1))
                    val matrix = readTransform(cursor.getString(0).toByteArray(Charsets.ISO_8859_1))
                    assertEquals(image.center.x.toDouble(), matrix[6], 0.0)
                    assertEquals(image.center.y.toDouble(), matrix[7], 0.0)
                }
            }
        }
    }

    @Test
    fun croppedPixelsAndClipCornersMatchCanvasWithRotationMirrorsAndGroups() {
        val crop = CropRect(0.125f, 0.0625f, 0.625f, 0.8125f) // off-centre 120 x 120 source pixels
        val images = (0..3).map { index ->
            image(index % 3 + 1, Offset(index * 230f - 345f, -80f)).copy(
                id = "crop-$index", cropRect = crop, displaySize = Size2D(150f, 150f), scale = 0.8f,
                rotationDegrees = if (index == 0) 0f else index * 23f,
                flipX = index and 1 != 0, flipY = index and 2 != 0, zIndex = index,
            )
        } + image(2, Offset(0f, 180f)).copy(
            id = "wide-crop", cropRect = CropRect(0.25f, 0.25f, 0.875f, 0.75f),
            displaySize = Size2D(225f, 120f), rotationDegrees = -19f, zIndex = 4,
        )
        val expected = PockRefScene(name = "Crop aspect and mirrors", images = images,
            groups = listOf(SceneGroup(name = "Cropped group", imageIds = images.take(2).map { it.id })))
        var file = save(expected, "android-cropped.pur")
        repeat(3) { cycle ->
            assertNativeCropGeometry(file, images)
            val loaded = codec.readFromFile(file)
            assertEquals(1, loaded.groups.size)
            assertEquals(2, loaded.groups.single().imageIds.size)
            images.zip(loaded.images).forEach { (a, b) ->
                assertCropEquals(a.cropRect!!, b.cropRect!!)
                assertEquals(a.displaySize.width * a.scale, b.displaySize.width, 0.001f)
                assertEquals(a.displaySize.height * a.scale, b.displaySize.height, 0.001f)
                // Test pixel mapping, since a mirrored image can canonically become a
                // 180-degree rotation plus a Y mirror when the matrix is decomposed.
                listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 1.0, 0.3 to 0.7).forEach { (u, v) ->
                    val p = canvasPoint(a, u, v)
                    val q = canvasPoint(b, u, v)
                    assertEquals(p.first, q.first, 0.001)
                    assertEquals(p.second, q.second, 0.001)
                }
            }
            file = save(loaded, "android-cropped-cycle-${cycle + 1}.pur")
        }
    }

    @Test
    fun desktopCropDeterminesVisibleSizeAndOffCentrePositionAcrossSaves() {
        // Opened and re-saved by desktop PureRef. The path is offset within the
        // original centred 240 x 160 image; private Android metadata is absent.
        var file = File(context.cacheDir, "desktop-cropped.pur").apply { writeBytes(asset("desktop-cropped.pur")) }
        repeat(3) { cycle ->
            val scene = codec.readFromFile(file)
            val image = scene.images.first()
            assertCropEquals(CropRect(0.125f, 0.0625f, 0.625f, 0.8125f), image.cropRect!!)
            assertEquals(120f, image.displaySize.width, 0.001f)
            assertEquals(120f, image.displaySize.height, 0.001f)
            assertEquals(-30f, image.center.x, 0.001f)
            assertEquals(-9f, image.center.y, 0.001f)
            file = save(scene, "android-desktop-crop-cycle-${cycle + 1}.pur")
        }
    }

    @Test
    fun legacyPrivateCropIsRecoveredWithoutMultiplyingItsVisibleSizeAgain() {
        val crop = CropRect(0.125f, 0.0625f, 0.625f, 0.8125f)
        // Previous Android wrote a full-image clip and compressed the whole raster
        // into the visible dimensions. Only its private JSON knew the actual crop.
        val scene = PockRefScene(images = listOf(image(1, Offset(30f, 60f)).copy(displaySize = Size2D(120f, 120f))))
        val legacy = save(scene, "legacy-private-crop.pur")
        rewriteDatabase(legacy) { db ->
            val json = db.rawQuery("SELECT json FROM pockref_metadata", null).use { it.moveToFirst(); JSONObject(String(it.getBlob(0))) }
            json.getJSONObject("images").getJSONObject("pur-v2-image-1").apply {
                remove("nativeCropBounds")
                put("androidHasCrop", true)
                put("cropRect", JSONObject().put("x", crop.left).put("y", crop.top).put("width", crop.cropWidth).put("height", crop.cropHeight))
            }
            db.execSQL("UPDATE pockref_metadata SET json=?", arrayOf(json.toString().toByteArray()))
        }
        val loaded = codec.readFromFile(legacy)
        assertCropEquals(crop, loaded.images.single().cropRect!!)
        assertEquals(Size2D(120f, 120f), loaded.images.single().displaySize)
        val repaired = save(loaded, "android-repaired-crop.pur")
        assertNativeCropGeometry(repaired, loaded.images)
        val reopened = codec.readFromFile(repaired).images.single()
        assertEquals(Size2D(120f, 120f), reopened.displaySize)
        assertCropEquals(crop, reopened.cropRect!!)
    }

    @Test
    fun desktopResetCropOverridesStalePrivateMetadata() {
        val source = image(1, Offset(20f, -40f)).copy(
            cropRect = CropRect(0.125f, 0.0625f, 0.625f, 0.8125f), displaySize = Size2D(120f, 120f),
        )
        val file = save(PockRefScene(images = listOf(source)), "native-reset-crop.pur")
        val full = save(PockRefScene(images = listOf(source.copy(cropRect = null))), "full-crop-path.pur")
        val nativeValues = withDatabaseResult(full) { db ->
            db.rawQuery("SELECT image_bounds, image_transform FROM items_images", null).use {
                it.moveToFirst(); it.getString(0) to it.getString(1)
            }
        }
        rewriteDatabase(file) { db ->
            db.execSQL("UPDATE items_images SET image_bounds=?, image_transform=?", arrayOf(nativeValues.first, nativeValues.second))
        }
        val reset = codec.readFromFile(file).images.single()
        assertNull(reset.cropRect)
        assertEquals(Size2D(240f, 160f), reset.displaySize)
        assertEquals(source.center, reset.center)
    }

    private fun assertNativeCropGeometry(file: File, expected: List<SceneImage>) {
        withDatabase(file) { db ->
            db.rawQuery("SELECT it.transform, ii.image_transform, ii.image_bounds, im.data FROM items_images ii JOIN items it ON it.id=ii.id JOIN images im ON im.id=ii.image ORDER BY it.z", null).use { cursor ->
                expected.forEach { image ->
                    assertTrue(cursor.moveToNext())
                    val item = readTransform(cursor.getString(0).toByteArray(Charsets.ISO_8859_1))
                    val pixels = readTransform(cursor.getString(1).toByteArray(Charsets.ISO_8859_1))
                    val clip = ByteBuffer.wrap(cursor.getString(2).toByteArray(Charsets.ISO_8859_1)).order(ByteOrder.BIG_ENDIAN)
                    val crop = image.cropRect!!
                    assertArrayEquals(image.imageBytes.takeIf { it.isNotEmpty() } ?: asset("image-${image.name.substringAfterLast(' ')}.png"), cursor.getBlob(3))
                    if (image.displaySize.width == image.displaySize.height && crop.cropWidth * 240 == crop.cropHeight * 160) {
                        assertEquals("Square source pixels must retain equal X/Y scale", hypot(item[0], item[1]), hypot(item[3], item[4]), 1e-6)
                    }
                    listOf(0.0 to 0.0, 1.0 to 0.0, 1.0 to 1.0, 0.0 to 1.0, 0.3 to 0.7).forEachIndexed { index, (u, v) ->
                        val x = image.intrinsicWidth * (crop.left + u * crop.cropWidth)
                        val y = image.intrinsicHeight * (crop.top + v * crop.cropHeight)
                        val local = map(pixels, x, y)
                        val world = map(item, local.first, local.second)
                        val canvas = canvasPoint(image, u, v)
                        assertEquals(canvas.first, world.first, 0.001)
                        assertEquals(canvas.second, world.second, 0.001)
                        if (index < 4) {
                            assertEquals(local.first, clip.getDouble(30 + index * 20), 0.001)
                            assertEquals(local.second, clip.getDouble(38 + index * 20), 0.001)
                        }
                    }
                }
            }
        }
    }

    private fun assertCropEquals(expected: CropRect, actual: CropRect) {
        assertEquals(expected.left, actual.left, 1e-6f)
        assertEquals(expected.top, actual.top, 1e-6f)
        assertEquals(expected.right, actual.right, 1e-6f)
        assertEquals(expected.bottom, actual.bottom, 1e-6f)
    }

    private fun map(matrix: DoubleArray, x: Double, y: Double) =
        (matrix[0] * x + matrix[3] * y + matrix[6]) to (matrix[1] * x + matrix[4] * y + matrix[7])

    /** Same source-to-visible-rectangle contract as drawSceneImage, without codec math. */
    private fun canvasPoint(image: SceneImage, u: Double, v: Double): Pair<Double, Double> {
        val x = (u - 0.5) * image.displaySize.width * image.scale * if (image.flipX) -1 else 1
        val y = (v - 0.5) * image.displaySize.height * image.scale * if (image.flipY) -1 else 1
        val angle = Math.toRadians(image.rotationDegrees.toDouble())
        return (image.center.x + x * cos(angle) - y * sin(angle)) to (image.center.y + x * sin(angle) + y * cos(angle))
    }

    private fun sampleScene(): PockRefScene = PockRefScene(name = "PureRef geometry compatibility", images = listOf(
        image(1, Offset(-300.5f, -120.25f)),
        image(2, Offset(240.75f, -120.25f)).copy(displaySize = Size2D(300f, 128f), scale = 0.75f, rotationDegrees = 33f, flipX = true),
        image(3, Offset(-60.5f, 200.75f)).copy(rotationDegrees = -17f, flipY = true),
    ), backgroundColor = Color(0xFF202020))

    private fun image(index: Int, center: Offset) = SceneImage(
        id = "image-$index", name = "IMAGE $index", mimeType = "image/png", imageBytes = asset("image-$index.png"),
        intrinsicWidth = 240, intrinsicHeight = 160, center = center, displaySize = Size2D(240f, 160f), zIndex = index,
    )

    private fun asset(name: String): ByteArray = instrumentation.context.assets.open("pur-compat/$name").use { it.readBytes() }

    private fun minimalGlb(): ByteArray {
        val json = "{\"asset\":{\"version\":\"2.0\"}}".toByteArray(Charsets.UTF_8)
        val paddedLength = (json.size + 3) and -4
        return ByteBuffer.allocate(20 + paddedLength).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x46546C67).putInt(2).putInt(20 + paddedLength)
            .putInt(paddedLength).putInt(0x4E4F534A)
            .put(json).put(ByteArray(paddedLength - json.size) { 0x20 })
            .array()
    }

    private fun save(scene: PockRefScene, name: String): File = File(context.filesDir, name).apply {
        outputStream().use { codec.writePureRefCompatible(scene, it, context.cacheDir) }
    }

    private fun readTransform(payload: ByteArray): DoubleArray {
        assertEquals(77, payload.size)
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        assertEquals(0x50, buffer.int)
        assertEquals(0, buffer.get().toInt())
        return DoubleArray(9) { buffer.double }
    }

    private fun withDatabase(file: File, block: (SQLiteDatabase) -> Unit) {
        withDatabaseResult(file, block)
    }

    private fun <T> withDatabaseResult(file: File, block: (SQLiteDatabase) -> T): T {
        return databaseFile(file) { dbFile ->
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use(block)
        }
    }

    private fun rewriteDatabase(file: File, block: (SQLiteDatabase) -> Unit) {
        val original = file.readBytes()
        val prefixSize = original.size - ByteBuffer.wrap(original).order(ByteOrder.BIG_ENDIAN).getLong(14).toInt()
        databaseFile(file) { dbFile ->
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use(block)
            val sqlite = dbFile.readBytes()
            val header = original.copyOfRange(0, prefixSize)
            ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).putLong(14, sqlite.size.toLong())
            val wrapped = header + sqlite.copyOfRange(prefixSize, sqlite.size) + sqlite.copyOfRange(0, prefixSize)
            MessageDigest.getInstance("MD5").digest(wrapped.copyOfRange(104, wrapped.size))
                .joinToString("") { "%02x".format(it) }.toByteArray(Charsets.UTF_16BE).copyInto(wrapped, 40)
            file.writeBytes(wrapped)
        }
    }

    private fun <T> databaseFile(file: File, block: (File) -> T): T {
        val bytes = file.readBytes()
        val dbSize = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).getLong(14).toInt()
        val prefixSize = bytes.size - dbSize
        val signature = "SQLite format 3\u0000".toByteArray()
        val offset = (prefixSize..bytes.size - signature.size).first { start -> signature.indices.all { bytes[start + it] == signature[it] } }
        val dbFile = File.createTempFile("pur-compat-", ".sqlite", context.cacheDir)
        try {
            dbFile.writeBytes(bytes.copyOfRange(offset, bytes.size) + bytes.copyOfRange(prefixSize, offset))
            return block(dbFile)
        } finally {
            dbFile.delete()
        }
    }
}

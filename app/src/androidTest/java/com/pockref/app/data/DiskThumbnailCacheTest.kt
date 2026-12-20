package com.pockref.app.data

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiskThumbnailCacheTest {
    private val directories = mutableListOf<File>()

    @After
    fun removeCacheDirectories() {
        directories.forEach { it.deleteRecursively() }
    }

    @Test
    fun missingIndexRemovesOrphanWebpFiles() {
        val directory = newCacheDirectory()
        val orphan = File(directory, "orphan.webp").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        DiskThumbnailCache(directory, 1024)

        assertFalse(orphan.exists())
        assertTrue(File(directory, "index").isFile)
        assertEquals("", File(directory, "index").readText())
    }

    @Test
    fun corruptIndexRemovesIndexedAndOrphanWebpFiles() {
        val directory = newCacheDirectory()
        val indexed = File(directory, "indexed.webp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val orphan = File(directory, "orphan.webp").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        File(directory, "index").writeText("broken index row\n")

        DiskThumbnailCache(directory, 1024)

        assertFalse(indexed.exists())
        assertFalse(orphan.exists())
        assertEquals("", File(directory, "index").readText())
    }

    @Test
    fun startupEvictsByActualFileSizesWhenIndexUnderstatesThem() {
        val directory = newCacheDirectory()
        val oldestName = thumbnailCacheFileName("oldest")
        val newestName = thumbnailCacheFileName("newest")
        val oldest = File(directory, oldestName).apply { writeBytes(ByteArray(6)) }
        val newest = File(directory, newestName).apply { writeBytes(ByteArray(5)) }
        File(directory, "index").writeText("oldest\t$oldestName\t0\nnewest\t$newestName\t0")

        DiskThumbnailCache(directory, 8)

        assertFalse(oldest.exists())
        assertTrue(newest.isFile)
        assertEquals(5L, directory.listFiles()
            ?.filter { it.extension == "webp" }
            ?.sumOf { it.length() })
        assertEquals("newest", File(directory, "index").readText().substringBefore('\t'))
    }

    @Test
    fun failedOverwriteLeavesPreviousThumbnailAndIndexUsable() {
        val directory = newCacheDirectory()
        val cache = DiskThumbnailCache(directory, 1024 * 1024)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val key = "overwrite"
        try {
            bitmap.eraseColor(0xff336699.toInt())
            cache.put(key, bitmap)
            val thumbnail = File(directory, thumbnailCacheFileName(key))
            val originalBytes = thumbnail.readBytes()
            val originalIndex = File(directory, "index").readText()

            bitmap.recycle()
            cache.put(key, bitmap)

            assertTrue(thumbnail.isFile)
            assertTrue(originalBytes.contentEquals(thumbnail.readBytes()))
            assertEquals(originalIndex, File(directory, "index").readText())
            val cached = cache.get(key)
            assertNotNull(cached)
            cached?.recycle()
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    @Test
    fun concurrentInstancesKeepOneCompleteIndexForSharedDirectory() {
        val directory = newCacheDirectory()
        val first = DiskThumbnailCache(directory, 1024 * 1024)
        val second = DiskThumbnailCache(directory, 1024 * 1024)
        val executor = Executors.newFixedThreadPool(6)
        val keys = (0 until 48).map { "concurrent-$it" }
        try {
            val writes = keys.mapIndexed { index, key ->
                executor.submit {
                    val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(0xff000000.toInt() or index)
                        (if (index % 2 == 0) first else second).put(key, bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
            writes.forEach { it.get() }

            val indexLines = File(directory, "index").readLines()
            assertEquals(keys.size, indexLines.size)
            assertEquals(keys.toSet(), indexLines.map { it.substringBefore('\t') }.toSet())
            keys.forEach { key ->
                val bitmap = first.get(key)
                assertNotNull(bitmap)
                bitmap?.recycle()
            }
            assertTrue(directory.listFiles()
                ?.filter { it.extension == "webp" }
                ?.sumOf { it.length() }!! <= 1024 * 1024)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun newCacheDirectory(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.cacheDir, "thumbnail-cache-test-${UUID.randomUUID()}")
            .also {
                it.mkdirs()
                File(it, ".v2_migrated").createNewFile()
                directories += it
            }
    }
}

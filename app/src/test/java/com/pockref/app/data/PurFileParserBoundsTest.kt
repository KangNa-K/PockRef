package com.pockref.app.data

import java.io.RandomAccessFile
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PurFileParserBoundsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun oversizedIndexFailsBeforeNarrowingOrAllocating() {
        val source = temporary.newFile()
        RandomAccessFile(source, "rw").use { file ->
            writeHeader(file, indexOffset = 224L)
            file.setLength(224L + Int.MAX_VALUE + 1L)
        }

        val error = assertThrows(IllegalArgumentException::class.java) {
            PurFileParser().parseFromFile(source)
        }
        assertTrue(error.message!!.contains("V1 index"))
    }

    @Test
    fun oversizedTransformsFailBeforeNarrowingOrAllocating() {
        val source = temporary.newFile()
        val imageEnd = 225L
        val indexOffset = imageEnd + Int.MAX_VALUE + 1L
        RandomAccessFile(source, "rw").use { file ->
            writeHeader(file, indexOffset)
            file.seek(indexOffset)
            file.writeInt(1)
            file.writeLong(224L)
            file.writeLong(imageEnd)
        }

        val error = assertThrows(IllegalArgumentException::class.java) {
            PurFileParser().parseFromFile(source)
        }
        assertTrue(error.message!!.contains("V1 transforms"))
    }

    private fun writeHeader(file: RandomAccessFile, indexOffset: Long) {
        val version = "1.3.1".toByteArray(Charsets.UTF_16BE)
        file.writeInt(version.size)
        file.write(version)
        file.writeShort(1)
        file.writeShort(0)
        file.writeLong(indexOffset)
        file.writeInt(0)
        file.writeInt(0)
    }
}

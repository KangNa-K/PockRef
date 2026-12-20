package com.pockref.app.ui

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OptimizationBackupLifecycleTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun replacementKeepsCurrentUndoBackupUntilNewBackupCommits() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val first = lifecycle.begin()
        assertTrue(lifecycle.writeOriginal(first, "image-a", byteArrayOf(1, 2), "image/png"))
        assertTrue(lifecycle.commit(first).accepted)
        val firstDirectory = lifecycle.currentDirectory()!!

        val replacement = lifecycle.begin()
        assertTrue(lifecycle.writeOriginal(replacement, "image-b", byteArrayOf(3, 4), "image/jpeg"))
        assertTrue(firstDirectory.isDirectory)

        val result = lifecycle.commit(replacement)

        val replacementDirectory = lifecycle.currentDirectory()!!
        assertTrue(result.accepted)
        assertEquals(replacementDirectory, result.currentDirectory)
        assertFalse(firstDirectory.exists())
        assertTrue(replacementDirectory.isDirectory)
    }

    @Test
    fun discardingCancelledRunLeavesCurrentBackupAndRejectsLateWrites() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val first = lifecycle.begin()
        lifecycle.writeOriginal(first, "image-a", byteArrayOf(1), "image/png")
        lifecycle.commit(first)
        val currentDirectory = lifecycle.currentDirectory()!!

        val cancelled = lifecycle.begin()
        val cancelledDirectory = cancelled.directory
        lifecycle.writeOriginal(cancelled, "image-b", byteArrayOf(2), "image/jpeg")
        lifecycle.discard(cancelled)

        assertEquals(currentDirectory, lifecycle.currentDirectory())
        assertTrue(currentDirectory.isDirectory)
        assertFalse(cancelledDirectory.exists())
        assertFalse(lifecycle.writeOriginal(cancelled, "image-c", byteArrayOf(3), "image/png"))
    }

    @Test
    fun successfulUndoConsumesCommittedDirectoryAndItsSnapshots() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val run = lifecycle.begin()
        val originalBytes = byteArrayOf(7, 8, 9)
        lifecycle.writeOriginal(run, "image-a", originalBytes, "image/webp")
        lifecycle.commit(run)
        val directory = lifecycle.currentDirectory()!!

        val snapshot = lifecycle.readOriginal(directory, "image-a")
        assertArrayEquals(originalBytes, snapshot?.bytes)
        assertEquals("image/webp", snapshot?.mimeType)
        assertTrue(lifecycle.consume(directory))

        assertFalse(directory.exists())
        assertNull(lifecycle.currentDirectory())
        assertFalse(lifecycle.consume(directory))
    }

    @Test
    fun committingEmptyRunDoesNotReplaceExistingUndoBackup() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val first = lifecycle.begin()
        lifecycle.writeOriginal(first, "image-a", byteArrayOf(1), "image/png")
        lifecycle.commit(first)
        val currentDirectory = lifecycle.currentDirectory()!!

        val empty = lifecycle.begin()
        val result = lifecycle.commit(empty)

        assertTrue(result.accepted)
        assertEquals(currentDirectory, lifecycle.currentDirectory())
        assertTrue(currentDirectory.isDirectory)
        assertFalse(empty.directory.exists())
    }

    @Test
    fun retryRunCanCarryForwardPreviouslyCommittedSnapshots() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val first = lifecycle.begin()
        lifecycle.writeOriginal(first, "image-a", byteArrayOf(1), "image/png")
        lifecycle.commit(first)
        val previousDirectory = lifecycle.currentDirectory()!!

        val retry = lifecycle.begin(preserveCommitted = true)
        val carriedSnapshot = lifecycle.readOriginal(retry.directory, "image-a")
        lifecycle.writeOriginal(retry, "image-b", byteArrayOf(2), "image/jpeg")
        lifecycle.commit(retry)

        val currentDirectory = lifecycle.currentDirectory()!!
        assertArrayEquals(byteArrayOf(1), carriedSnapshot?.bytes)
        assertFalse(previousDirectory.exists())
        assertArrayEquals(byteArrayOf(1), lifecycle.readOriginal(currentDirectory, "image-a")?.bytes)
        assertArrayEquals(byteArrayOf(2), lifecycle.readOriginal(currentDirectory, "image-b")?.bytes)
    }

    @Test
    fun cancelledRunCanCommitCarriedUndoSnapshotWithoutNewResults() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val first = lifecycle.begin()
        lifecycle.writeOriginal(first, "image-a", byteArrayOf(1), "image/png")
        lifecycle.commit(first)
        val previousDirectory = lifecycle.currentDirectory()!!

        val cancelled = lifecycle.begin(preserveCommitted = true)
        val result = lifecycle.commit(cancelled)

        val currentDirectory = lifecycle.currentDirectory()!!
        assertTrue(result.accepted)
        assertFalse(previousDirectory.exists())
        assertArrayEquals(byteArrayOf(1), lifecycle.readOriginal(currentDirectory, "image-a")?.bytes)
    }

    @Test
    fun partialRunKeepsCarriedAndNewUndoSnapshotsWhenCommittedAfterFailure() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val first = lifecycle.begin()
        lifecycle.writeOriginal(first, "image-a", byteArrayOf(1), "image/png")
        lifecycle.commit(first)

        val partial = lifecycle.begin(preserveCommitted = true)
        lifecycle.writeOriginal(partial, "image-b", byteArrayOf(2), "image/jpeg")
        val result = lifecycle.commit(partial)

        assertTrue(result.accepted)
        val currentDirectory = lifecycle.currentDirectory()!!
        assertArrayEquals(byteArrayOf(1), lifecycle.readOriginal(currentDirectory, "image-a")?.bytes)
        assertArrayEquals(byteArrayOf(2), lifecycle.readOriginal(currentDirectory, "image-b")?.bytes)
    }

    @Test
    fun constructingAnotherInstancePreservesActiveAndCommittedDirectories() {
        val cache = temporary.newFolder()
        val firstInstance = OptimizationBackupLifecycle(cache)
        val committed = firstInstance.begin()
        firstInstance.writeOriginal(committed, "image-a", byteArrayOf(1), "image/png")
        firstInstance.commit(committed)
        val pending = firstInstance.begin()
        firstInstance.writeOriginal(pending, "image-b", byteArrayOf(2), "image/jpeg")

        val secondInstance = OptimizationBackupLifecycle(cache)
        val otherPending = secondInstance.begin()
        secondInstance.discard(otherPending)

        assertTrue(committed.directory.isDirectory)
        assertTrue(pending.directory.isDirectory)
        assertArrayEquals(byteArrayOf(1), firstInstance.readOriginal(committed.directory, "image-a")?.bytes)
        assertArrayEquals(byteArrayOf(2), firstInstance.readOriginal(pending.directory, "image-b")?.bytes)
    }

    @Test
    fun lateCancelledCallbacksCannotDeleteOrCommitTheReplacement() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val cancelled = lifecycle.begin()
        val callbackReady = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val callback = executor.submit<Boolean> {
                callbackReady.countDown()
                check(releaseCallback.await(5, TimeUnit.SECONDS))
                lifecycle.discard(cancelled)
                val wrote = lifecycle.writeOriginal(cancelled, "late", byteArrayOf(9), "image/png")
                val committed = lifecycle.commit(cancelled).accepted
                wrote || committed
            }
            assertTrue(callbackReady.await(5, TimeUnit.SECONDS))
            lifecycle.discard(cancelled)
            val replacement = lifecycle.begin()
            lifecycle.writeOriginal(replacement, "image-a", byteArrayOf(1), "image/png")
            releaseCallback.countDown()

            assertFalse(callback.get(5, TimeUnit.SECONDS))
            assertTrue(replacement.directory.isDirectory)
            assertFalse(cancelled.directory.exists())
            assertTrue(lifecycle.commit(replacement).accepted)
            assertArrayEquals(byteArrayOf(1), lifecycle.readOriginal(replacement.directory, "image-a")?.bytes)
        } finally {
            releaseCallback.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun repeatedCallbacksPreserveTheFirstOriginalBytesAndMime() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val pending = lifecycle.begin()
        lifecycle.writeOriginal(pending, "image-a", byteArrayOf(1), "image/png")
        lifecycle.writeOriginal(pending, "image-a", byteArrayOf(2), "image/jpeg")

        val snapshot = lifecycle.readOriginal(pending.directory, "image-a")!!
        assertArrayEquals(byteArrayOf(1), snapshot.bytes)
        assertEquals("image/png", snapshot.mimeType)
    }

    @Test
    fun imageIdsCannotEscapeTheBackupDirectory() {
        val cache = temporary.newFolder()
        val lifecycle = OptimizationBackupLifecycle(cache)
        val backup = lifecycle.begin()
        val imageId = "../../outside"

        assertTrue(lifecycle.writeOriginal(backup, imageId, byteArrayOf(4, 5), "image/png"))
        assertTrue(lifecycle.commit(backup).accepted)

        val committedDirectory = lifecycle.currentDirectory()!!
        assertTrue(committedDirectory.listFiles().orEmpty().all { it.parentFile == committedDirectory })
        assertArrayEquals(byteArrayOf(4, 5), lifecycle.readOriginal(committedDirectory, imageId)?.bytes)
        assertFalse(File(cache.parentFile, "outside.dat").exists())
    }

    @Test
    fun failedBackupWriteAndDiscardPreserveTheCommittedBackup() {
        val lifecycle = OptimizationBackupLifecycle(temporary.newFolder())
        val committed = lifecycle.begin()
        lifecycle.writeOriginal(committed, "image-a", byteArrayOf(1), "image/png")
        lifecycle.commit(committed)
        val pending = lifecycle.begin()
        val imageKey = MessageDigest.getInstance("SHA-256")
            .digest("image-b".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val blockedMime = File(pending.directory, "$imageKey.mime").apply { mkdir() }
        File(blockedMime, "block-rename").writeText("occupied")

        assertThrows(IOException::class.java) {
            lifecycle.writeOriginal(pending, "image-b", byteArrayOf(2), "image/jpeg")
        }
        assertFalse(File(pending.directory, "$imageKey.dat").exists())
        lifecycle.discard(pending)

        assertEquals(committed.directory, lifecycle.currentDirectory())
        assertArrayEquals(byteArrayOf(1), lifecycle.readOriginal(committed.directory, "image-a")?.bytes)
        assertFalse(pending.directory.exists())
    }
}

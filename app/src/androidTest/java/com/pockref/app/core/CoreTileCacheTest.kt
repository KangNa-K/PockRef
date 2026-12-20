package com.pockref.app.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pockref.app.data.ImageTileKey
import com.pockref.app.data.ImageTileRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreTileCacheTest {
    private fun request(column: Int) = ImageTileRequest(
        ImageTileKey("image", column, 0), column * 1024, 0, 1024, 1024,
    )

    @Test fun repeatedRequestsCoalesceAndCancelledCompletionIsRejected() {
        val diagnostics = mutableListOf<String>()
        CoreTileCache(CoreMode.RUST) { message, _ -> diagnostics.add(message) }.use { cache ->
            val tile = request(0)
            val first = cache.prepare("source-a", listOf(tile), emptySet()) { }
            assertEquals(1, first.size)
            assertTrue(cache.prepare("source-a", listOf(tile), emptySet()) { }.isEmpty())
            cache.prepare("source-a", emptyList(), emptySet()) { }
            assertFalse(cache.complete(first.single(), 4L * 1024 * 1024) { })
            val retry = cache.prepare("source-a", listOf(tile), emptySet()) { }
            assertEquals(1, retry.size)
            assertTrue(cache.complete(retry.single(), 4L * 1024 * 1024) { })
            assertTrue(cache.prepare("source-a", listOf(tile), setOf(tile.key)) { }.isEmpty())
            assertTrue(diagnostics.toString(), diagnostics.isEmpty())
        }
    }

    @Test fun sourceReplacementRejectsOldLeaseAndNativeBudgetEvictsHostHandles() {
        CoreTileCache(CoreMode.RUST) { message, error -> throw AssertionError(message, error) }.use { cache ->
            val firstTile = request(0)
            val old = cache.prepare("source-a", listOf(firstTile), emptySet()) { }.single()
            val current = cache.prepare("source-b", listOf(firstTile), emptySet()) { }.single()
            assertFalse(cache.complete(old, 24L * 1024 * 1024) { })
            assertTrue(cache.complete(current, 24L * 1024 * 1024) { })
            val evicted = mutableListOf<ImageTileKey>()
            val next = cache.prepare("source-b", listOf(request(1)), setOf(firstTile.key), evicted::add).single()
            assertTrue(cache.complete(next, 24L * 1024 * 1024, evicted::add))
            assertEquals(listOf(firstTile.key), evicted)
            cache.reset()
            assertFalse(cache.complete(next, 24L * 1024 * 1024) { })
        }
    }

    @Test fun kotlinAndShadowKeepExistingHostCacheBehavior() {
        for (mode in listOf(CoreMode.KOTLIN, CoreMode.SHADOW)) {
            CoreTileCache(mode) { _, _ -> }.use { cache ->
                val first = request(0)
                val next = request(1)
                val work = cache.prepare("source", listOf(first, next), setOf(first.key)) { }
                assertFalse(cache.active)
                assertEquals(listOf(next), work.map { it.request })
                assertEquals(null, work.single().lease)
                assertTrue(cache.complete(work.single(), 1) { })
                cache.finish(work)
            }
        }
    }

    @Test fun concurrentRefreshTriggersCancelObsoleteWorkWithoutOverlap() = runBlocking {
        withTimeout(5_000L) {
            val queue = CoreTileRefreshQueue()
            val started = CompletableDeferred<Unit>()
            val cleanupStarted = CompletableDeferred<Unit>()
            val releaseCleanup = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            var passes = 0
            var active = 0
            var maxActive = 0
            var oldWork = emptyList<CoreTileCache.Work>()
            CoreTileCache(CoreMode.RUST) { message, error -> throw AssertionError(message, error) }.use { cache ->
                val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                    queue.consume {
                        passes++
                        active++
                        maxActive = maxOf(maxActive, active)
                        val work = cache.prepare("source", listOf(request(0)), emptySet()) { }
                        try {
                            if (passes == 1) {
                                assertEquals(1, work.size)
                                oldWork = work
                                started.complete(Unit)
                                awaitCancellation()
                            } else if (work.isNotEmpty()) {
                                // The identical pending tile receives a fresh
                                // lease after the previous refresh's finally.
                                assertFalse(cache.complete(oldWork.single(), 4L * 1024 * 1024) { })
                                cache.finish(oldWork)
                                assertTrue(cache.complete(work.single(), 4L * 1024 * 1024) { })
                                finished.complete(Unit)
                            }
                        } finally {
                            if (passes == 1) {
                                // Hold cancellation cleanup while concurrent
                                // requests arrive so the conflated queue sees
                                // one pending refresh deterministically.
                                withContext(NonCancellable) {
                                    cleanupStarted.complete(Unit)
                                    releaseCleanup.await()
                                }
                            }
                            cache.finish(work)
                            active--
                        }
                    }
                }
                try {
                    queue.request()
                    started.await()
                    val callers = List(100) {
                        launch(start = CoroutineStart.UNDISPATCHED) { queue.request() }
                    }
                    callers.forEach { it.join() }
                    cleanupStarted.await()
                    assertEquals(1, passes)
                    assertFalse(finished.isCompleted)
                    releaseCleanup.complete(Unit)
                    finished.await()
                    assertTrue(passes >= 2)
                    assertEquals(1, maxActive)
                    assertEquals(0, active)
                } finally {
                    releaseCleanup.complete(Unit)
                    worker.cancelAndJoin()
                    queue.close()
                }
            }
        }
    }

    @Test fun newerViewportWaitsForCancelledRefreshLeaseRelease() = runBlocking {
        withTimeout(5_000L) {
            val queue = CoreTileRefreshQueue()
            val started = CompletableDeferred<Unit>()
            val cleanupStarted = CompletableDeferred<Unit>()
            val releaseCleanup = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            var column = 0
            var passes = 0
            var oldWork = emptyList<CoreTileCache.Work>()
            CoreTileCache(CoreMode.RUST) { message, error -> throw AssertionError(message, error) }.use { cache ->
                val worker = launch(start = CoroutineStart.UNDISPATCHED) {
                    queue.consume {
                        passes++
                        val requestedColumn = column
                        val work = cache.prepare("source", listOf(request(requestedColumn)), emptySet()) { }
                        try {
                            assertEquals(1, work.size)
                            if (requestedColumn == 0) {
                                oldWork = work
                                started.complete(Unit)
                                awaitCancellation()
                            } else {
                                assertTrue(releaseCleanup.isCompleted)
                                assertFalse(cache.complete(oldWork.single(), 4L * 1024 * 1024) { })
                                assertEquals(1, work.single().request.key.column)
                                assertTrue(cache.complete(work.single(), 4L * 1024 * 1024) { })
                                finished.complete(Unit)
                            }
                        } finally {
                            if (requestedColumn == 0) {
                                // A deterministic cancellation barrier proves
                                // the next prepare waits for all old cleanup.
                                withContext(NonCancellable) {
                                    cleanupStarted.complete(Unit)
                                    releaseCleanup.await()
                                }
                            }
                            cache.finish(work)
                        }
                    }
                }
                try {
                    queue.request()
                    started.await()
                    column = 1
                    queue.request()
                    cleanupStarted.await()
                    assertEquals(1, passes)
                    assertFalse(finished.isCompleted)
                    releaseCleanup.complete(Unit)
                    finished.await()
                    assertEquals(2, passes)
                } finally {
                    releaseCleanup.complete(Unit)
                    worker.cancelAndJoin()
                    queue.close()
                }
            }
        }
    }

    @Test fun priorityPrefixStaysWithinNativeByteBudget() {
        CoreTileCache(CoreMode.RUST) { message, error -> throw AssertionError(message, error) }.use { cache ->
            val requests = (0 until 32).map(::request)
            val evicted = mutableListOf<ImageTileKey>()
            val work = cache.prepare("source", requests, emptySet(), evicted::add)
            assertEquals((0 until 8).toList(), work.map { it.request.key.column })
            work.reversed().forEach {
                assertTrue(cache.complete(it, 4L * 1024 * 1024, evicted::add))
            }
            val cached = requests.take(8).mapTo(mutableSetOf()) { it.key }
            repeat(3) {
                assertTrue(cache.prepare("source", requests, cached, evicted::add).isEmpty())
            }
            assertTrue(evicted.isEmpty())
        }
    }

    @Test fun actualAllocationCannotEvictHigherPriorityTiles() {
        CoreTileCache(CoreMode.RUST) { message, error -> throw AssertionError(message, error) }.use { cache ->
            val requests = listOf(request(0), request(1))
            val evicted = mutableListOf<ImageTileKey>()
            val work = cache.prepare("source", requests, emptySet(), evicted::add)
            assertTrue(cache.complete(work[0], 24L * 1024 * 1024, evicted::add))
            assertFalse(cache.complete(work[1], 24L * 1024 * 1024, evicted::add))
            assertTrue(cache.prepare("source", requests, setOf(requests[0].key), evicted::add).isEmpty())
            assertTrue(evicted.isEmpty())
        }
    }

    @Test fun lateHigherPriorityCompletionEvictsLowerPriorityResident() {
        CoreTileCache(CoreMode.RUST) { message, error -> throw AssertionError(message, error) }.use { cache ->
            val requests = listOf(request(0), request(1))
            val evicted = mutableListOf<ImageTileKey>()
            val work = cache.prepare("source", requests, emptySet(), evicted::add)
            assertTrue(cache.complete(work[1], 24L * 1024 * 1024, evicted::add))
            assertTrue(cache.complete(work[0], 24L * 1024 * 1024, evicted::add))
            assertEquals(listOf(requests[1].key), evicted)
            assertTrue(cache.prepare("source", requests, setOf(requests[0].key), evicted::add).isEmpty())
        }
    }

    @Test fun largerAllocationPreservesEarlierResidentPriority() {
        CoreTileCache(CoreMode.RUST, nativeBudgetBytes = 12L * 1024 * 1024) { message, error ->
            throw AssertionError(message, error)
        }.use { cache ->
            val evicted = mutableListOf<ImageTileKey>()
            val resident = listOf(request(1), request(2))
            cache.prepare("source", resident, emptySet(), evicted::add).forEach {
                assertTrue(cache.complete(it, 4L * 1024 * 1024, evicted::add))
            }
            val requests = (0..2).map(::request)
            val cached = resident.mapTo(mutableSetOf()) { it.key }
            val work = cache.prepare("source", requests, cached, evicted::add).single()
            assertEquals(requests[0], work.request)
            assertTrue(cache.complete(work, 6L * 1024 * 1024, evicted::add))
            assertEquals(listOf(requests[2].key), evicted)
            assertTrue(cache.prepare("source", requests, setOf(requests[0].key, requests[1].key), evicted::add).isEmpty())
        }
    }

    @Test fun sourceReplacementResetAndCloseRejectOldCompletionsInEveryMode() {
        for (mode in listOf(CoreMode.KOTLIN, CoreMode.SHADOW, CoreMode.RUST)) {
            val cache = CoreTileCache(mode) { message, error -> throw AssertionError(message, error) }
            try {
                val oldSource = cache.prepare("source-a", listOf(request(0)), emptySet()) { }.single()
                val replaced = cache.prepare("source-b", listOf(request(0)), emptySet()) { }.single()
                assertFalse(cache.complete(oldSource, 4L * 1024 * 1024) { })
                cache.finish(listOf(oldSource))
                assertTrue(cache.complete(replaced, 4L * 1024 * 1024) { })
                val beforeReset = cache.prepare("source-b", listOf(request(1)), emptySet()) { }.single()
                cache.reset()
                val current = cache.prepare("source-b", listOf(request(1)), emptySet()) { }.single()
                assertFalse(cache.complete(beforeReset, 4L * 1024 * 1024) { })
                cache.finish(listOf(beforeReset))
                assertTrue(cache.complete(current, 4L * 1024 * 1024) { })
                val pending = cache.prepare("source-b", listOf(request(2)), emptySet()) { }.single()
                cache.close()
                assertFalse(cache.complete(pending, 4L * 1024 * 1024) { })
                assertTrue(cache.prepare("source-b", listOf(request(0)), emptySet()) { }.isEmpty())
            } finally {
                cache.close()
            }
        }
    }
}

package com.pockref.app.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasViewportDecodeFlowTest {
    @Test
    fun continuousChangesRefreshBeforeTheyStopAndKeepTheFinalViewport() = runBlocking {
        withTimeout(5_000) {
            val firstRefresh = CompletableDeferred<Unit>()
            var currentViewport = 0
            val refreshed = mutableListOf<Int>()
            val changes = flow {
                emit(currentViewport) // Initial viewport is handled by the scene effect.
                currentViewport = 1
                emit(currentViewport)
                firstRefresh.await() // A debounce waiting for the stream to stop would deadlock.
                for (viewport in 2..100) {
                    currentViewport = viewport
                    emit(viewport)
                }
            }
            changes.collectViewportChanges {
                refreshed += currentViewport
                firstRefresh.complete(Unit)
            }
            assertEquals(1, refreshed.first())
            assertEquals(100, refreshed.last())
            assertTrue("Conflate obsolete intermediate viewports", refreshed.size < 100)
        }
    }

    @Test
    fun initialViewportDoesNotDuplicateTheSceneDecode() = runBlocking {
        var refreshes = 0
        flow {
            emit(Unit)
            delay(100)
        }.collectViewportChanges { refreshes++ }
        assertEquals(0, refreshes)
    }
}

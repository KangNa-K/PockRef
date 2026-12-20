package com.pockref.app.ui

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop

private const val VIEWPORT_DECODE_INTERVAL_MS = 80L

/** The scene effect handles the initial viewport. Keep the last change even during a long pinch. */
internal suspend fun Flow<*>.collectViewportChanges(refresh: suspend () -> Unit) {
    drop(1).conflate().collect {
        refresh()
        delay(VIEWPORT_DECODE_INTERVAL_MS)
    }
}

package com.pockref.app.core

import android.view.Choreographer

/** Main-thread query allowance shared across gestures for the controller's lifetime. */
internal class CoreFrameQueryBudget(
    private val postFrameCallback: (Choreographer.FrameCallback) -> Unit = {
        Choreographer.getInstance().postFrameCallback(it)
    },
    private val removeFrameCallback: (Choreographer.FrameCallback) -> Unit = {
        Choreographer.getInstance().removeFrameCallback(it)
    },
) : AutoCloseable {
    private var framePending = false
    private var closed = false
    private val frameCallback = Choreographer.FrameCallback {
        framePending = false
    }

    fun tryAcquire(): Boolean {
        if (closed || framePending) return false
        framePending = true
        postFrameCallback(frameCallback)
        return true
    }

    override fun close() {
        if (closed) return
        closed = true
        if (framePending) removeFrameCallback(frameCallback)
        framePending = false
    }
}

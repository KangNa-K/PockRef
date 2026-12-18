package com.pockref.app.ui

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Test

class CanvasPanTest {
    private fun pan(fingers: Int, singleEnabled: Boolean) =
        canvasPanDeltaForPointerCount(fingers, Offset(10f, 20f), Offset(15f, 12f), singleEnabled)

    @Test
    fun enablingSingleFingerPanKeepsTwoFingerPan() {
        assertEquals(Offset(5f, -8f), pan(1, true))
        assertEquals(Offset(5f, -8f), pan(2, true))
        assertEquals(Offset.Zero, pan(3, true))
    }

    @Test
    fun disablingSingleFingerPanAllowsOnlyTwoFingers() {
        assertEquals(Offset.Zero, pan(1, false))
        assertEquals(Offset(5f, -8f), pan(2, false))
        assertEquals(Offset.Zero, pan(3, false))
    }
}

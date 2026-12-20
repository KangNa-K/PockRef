package com.pockref.app.core

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pockref.app.ui.CanvasBitmapWorkingSet
import com.pockref.core.planDecodeLevel
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreBitmapPolicyTest {
    @Test
    fun nativeWorkingSetMatchesKotlinAcrossViewportAndBudgetChanges() {
        val diagnostics = mutableListOf<String>()
        val random = Random(7103L)
        val cached = linkedMapOf<String, CanvasBitmapWorkingSet.BitmapInfo>()
        CanvasBitmapWorkingSet(12, 48_000L).use { kotlin ->
            CanvasBitmapWorkingSet(12, 48_000L, CoreMode.RUST) { message, _ ->
                diagnostics.add(message)
            }.use { rust ->
                repeat(240) { step ->
                    repeat(3) {
                        val id = "image-${random.nextInt(24)}"
                        cached[id] = CanvasBitmapWorkingSet.BitmapInfo(
                            step % 6, 16 + random.nextInt(64), 16 + random.nextInt(64),
                        )
                    }
                    if (step % 5 == 0) cached.remove("image-${random.nextInt(24)}")
                    val protected = cached.keys.filterIndexed { index, _ -> (index + step) % 4 == 0 }.toSet()
                    val expected = kotlin.update(cached, protected)
                    assertEquals("working set step $step", expected, rust.update(cached, protected))
                    expected.forEach(cached::remove)
                }
                assertEquals(emptySet<String>(), kotlin.update(emptyMap(), emptySet()))
                assertEquals(emptySet<String>(), rust.update(emptyMap(), emptySet()))
            }
        }
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
    }

    @Test
    fun shadowWorkingSetPreservesProtectedEntriesBeyondBudget() {
        val diagnostics = mutableListOf<String>()
        val cached = linkedMapOf(
            "a" to CanvasBitmapWorkingSet.BitmapInfo(2, 512, 512),
            "b" to CanvasBitmapWorkingSet.BitmapInfo(2, 512, 512),
        )
        CanvasBitmapWorkingSet(0, 0L, CoreMode.SHADOW) { message, _ ->
            diagnostics.add(message)
        }.use { cache ->
            assertTrue(cache.update(cached, cached.keys).isEmpty())
            assertEquals(cached.keys, cache.update(cached, emptySet()))
        }
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
    }

    @Test
    fun decodeLadderMatchesEveryBoundaryAndOriginalResolution() {
        val ladder = intArrayOf(128, 256, 512, 1024, 2048, 4096)
        for (maximum in 0..6) {
            for (target in listOf(0, 1, 127, 128, 129, 255, 256, 257, 511, 512, 513,
                1024, 1025, 2048, 2049, 4096, 4097, Int.MAX_VALUE)) {
                val expected = if (maximum == 6) 6 else {
                    (0..maximum).firstOrNull { ladder[it] >= target } ?: maximum
                }
                assertEquals("target=$target maximum=$maximum", expected,
                    planDecodeLevel(target.toUInt(), maximum.toUInt()).toInt())
            }
        }
    }
}

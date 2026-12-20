package com.pockref.app.ui

import com.pockref.app.core.CoreMode
import com.pockref.core.NativeBitmapCost
import com.pockref.core.NativeBitmapWorkingSet

/**
 * Android equivalent of iOS VisibleImageLODWorkingSet.
 *
 * The cache is bounded by decoded pixel cost and entry count. The caller
 * protects the current viewport and interaction targets from eviction.
 */
internal class CanvasBitmapWorkingSet(
    private val maximumEntryCount: Int = DEFAULT_MAXIMUM_ENTRY_COUNT,
    private val maximumCostBytes: Long = defaultMaximumCostBytes(),
    private val mode: CoreMode = CoreMode.KOTLIN,
    private val report: (String, Throwable?) -> Unit = { _, _ -> },
) : AutoCloseable {
    internal data class BitmapInfo(
        val level: Int,
        val width: Int,
        val height: Int,
    ) {
        val costBytes: Long
            get() = width.toLong().coerceAtLeast(1) *
                height.toLong().coerceAtLeast(1) * BYTES_PER_PIXEL
    }

    private data class Entry(val info: BitmapInfo, val access: Long)

    private val entries = mutableMapOf<String, Entry>()
    private var accessCounter = 0L
    private var native: NativeBitmapWorkingSet? = null
    private var nativeUnavailable = false

    @Synchronized
    fun update(
        cached: Map<String, BitmapInfo>,
        protectedIds: Set<String>,
    ): Set<String> {
        if (mode == CoreMode.KOTLIN || nativeUnavailable) return updateKotlin(cached, protectedIds)
        val expected = if (mode == CoreMode.SHADOW) updateKotlin(cached, protectedIds) else null
        val actual = try {
            val cache = native ?: NativeBitmapWorkingSet(
                maximumEntryCount.coerceAtLeast(0).toUInt(), maximumCostBytes.coerceAtLeast(0).toULong(),
            ).also { native = it }
            cache.update(cached.map { (id, info) -> NativeBitmapCost(id, info.costBytes.toULong()) },
                protectedIds.toList()).toSet()
        } catch (error: Exception) {
            disableNative(error)
            null
        } catch (error: LinkageError) {
            disableNative(error)
            null
        }
        if (expected != null) {
            if (actual != null && expected != actual) report("SHADOW bitmap working set discrepancy", null)
            return expected
        }
        return actual ?: updateKotlin(cached, protectedIds)
    }

    private fun updateKotlin(cached: Map<String, BitmapInfo>, protectedIds: Set<String>): Set<String> {
        entries.keys.retainAll(cached.keys)
        cached.forEach { (id, info) ->
            entries[id] = Entry(info, entries[id]?.access ?: nextAccess())
        }
        protectedIds.forEach { id ->
            entries[id]?.let { entries[id] = it.copy(access = nextAccess()) }
        }

        val evicted = linkedSetOf<String>()
        while (entries.size > maximumEntryCount || totalCost() > maximumCostBytes) {
            val victim = entries.entries
                .asSequence()
                .filter { it.key !in protectedIds }
                .minByOrNull { it.value.access }
                ?.key ?: break
            entries.remove(victim)
            evicted += victim
        }
        return evicted
    }

    @Synchronized
    override fun close() {
        val cache = native
        native = null
        try { cache?.closeCache() }
        catch (error: Exception) { report("Native bitmap working set close failed", error) }
        catch (error: LinkageError) { report("Native bitmap working set close failed", error) }
        finally {
            try { cache?.close() }
            catch (error: Exception) { report("Native bitmap handle close failed", error) }
            catch (error: LinkageError) { report("Native bitmap handle close failed", error) }
        }
    }

    private fun disableNative(error: Throwable) {
        nativeUnavailable = true
        report("Native bitmap working set failed, using Kotlin policy", error)
        close()
    }

    private fun totalCost(): Long = entries.values.sumOf { it.info.costBytes }

    private fun nextAccess(): Long = ++accessCounter

    companion object {
        const val DEFAULT_MAXIMUM_ENTRY_COUNT = 512
        private const val BYTES_PER_PIXEL = 4L
        private const val MINIMUM_COST_BYTES = 32L * 1024 * 1024
        private const val MAXIMUM_COST_BYTES = 96L * 1024 * 1024

        fun defaultMaximumCostBytes(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Long =
            (maxHeapBytes / 16).coerceIn(MINIMUM_COST_BYTES, MAXIMUM_COST_BYTES)
    }
}

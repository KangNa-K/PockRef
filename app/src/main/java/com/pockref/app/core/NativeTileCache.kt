package com.pockref.app.core

import com.pockref.app.data.ImageTileKey
import com.pockref.app.data.ImageTileRequest
import com.pockref.core.NativeTileCache
import com.pockref.core.NativeTileLease
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow

/** Main-thread cache costs and leases paired with Android-owned bitmap handles. */
internal class CoreTileCache(
    private val mode: CoreMode,
    nativeBudgetBytes: Long = DEFAULT_NATIVE_BUDGET_BYTES,
    private val report: (String, Throwable?) -> Unit,
) : AutoCloseable {
    data class Work(
        val request: ImageTileRequest,
        val lease: NativeTileLease?,
        val owner: NativeTileCache? = null,
        val generation: Long = 0L,
    )

    private val budgetBytes = nativeBudgetBytes.coerceAtLeast(1L)
    private var native: NativeTileCache? = null
    private var source: String? = null
    private var generation = 0L
    private var closed = false
    private val residentKeys = mutableMapOf<String, ImageTileKey>()
    private val allocationBytes = mutableMapOf<ImageTileKey, Long>()
    private val pendingLeases = mutableMapOf<String, NativeTileLease>()
    private var wanted = emptyMap<String, ImageTileRequest>()
    private var unavailable = false

    val active: Boolean get() = mode == CoreMode.RUST && !unavailable && !closed

    fun prepare(
        sourceIdentity: String,
        requests: List<ImageTileRequest>,
        cached: Set<ImageTileKey>,
        evict: (ImageTileKey) -> Unit,
    ): List<Work> {
        if (closed) return emptyList()
        if (source != sourceIdentity) {
            reset()
            source = sourceIdentity
        }
        if (!active) return fallbackWork(requests, cached)
        return try {
            val cache = native ?: NativeTileCache(budgetBytes.toULong()).also { native = it }
            wanted = selectPriorityPrefix(requests).associateBy { key(sourceIdentity, it.key) }
            pendingLeases.keys.retainAll(wanted.keys)
            // Touch low-priority residents first, preserving higher priorities
            // in LRU. Decode work still follows the planner's original order.
            val batch = cache.prepare(wanted.keys.toList().asReversed())
            batch.evictedKeys.forEach { residentKeys.remove(it)?.let(evict) }
            batch.requests.forEach { pendingLeases[it.key] = it }
            val started = batch.requests.associateBy { it.key }
            wanted.mapNotNull { (key, request) ->
                started[key]?.let { Work(request, it, cache, generation) }
            }
        } catch (error: Exception) {
            disable(error)
            source = sourceIdentity
            fallbackWork(requests, cached)
        } catch (error: LinkageError) {
            disable(error)
            source = sourceIdentity
            fallbackWork(requests, cached)
        }
    }

    fun complete(work: Work, bytes: Long, evict: (ImageTileKey) -> Unit): Boolean {
        if (closed || work.generation != generation) return false
        val lease = work.lease ?: return true
        val cache = native ?: return false
        if (work.owner !== cache || pendingLeases[lease.key] !== lease) return false
        pendingLeases.remove(lease.key)
        return try {
            val cost = bytes.coerceAtLeast(1L)
            allocationBytes[work.request.key] = cost
            var reservedBytes = 0L
            for ((nativeKey, request) in wanted) {
                val requestBytes = tileBytes(request)
                if (requestBytes > budgetBytes - reservedBytes) {
                    cache.fail(lease)
                    return false
                }
                reservedBytes += requestBytes
                if (nativeKey == lease.key) break
            }
            // Restore resident priority after out-of-order completions. New
            // leases from this touch pass have no decode owner, so release them.
            val touched = cache.prepare(wanted.keys.toList().asReversed())
            touched.requests.forEach(cache::fail)
            touched.evictedKeys.forEach { residentKeys.remove(it)?.let(evict) }
            val completion = cache.complete(lease, cost.toULong())
            completion.evictedKeys.forEach { residentKeys.remove(it)?.let(evict) }
            if (completion.accepted) residentKeys[lease.key] = work.request.key
            completion.accepted
        } catch (error: Exception) {
            disable(error)
            false
        } catch (error: LinkageError) {
            disable(error)
            false
        }
    }

    fun finish(work: List<Work>) {
        val cache = native ?: return
        try {
            for (item in work) {
                val lease = item.lease ?: continue
                if (item.owner === cache && pendingLeases[lease.key] === lease) {
                    pendingLeases.remove(lease.key)
                    cache.fail(lease)
                }
            }
        } catch (error: Exception) {
            disable(error)
        } catch (error: LinkageError) {
            disable(error)
        }
    }

    fun reset() {
        generation += 1L
        val cache = native
        native = null
        residentKeys.clear()
        allocationBytes.clear()
        pendingLeases.clear()
        wanted = emptyMap()
        source = null
        if (cache != null) {
            try { cache.closeCache() }
            catch (error: Exception) { reportCloseFailure(error) }
            catch (error: LinkageError) { reportCloseFailure(error) }
            finally {
                try { cache.close() }
                catch (error: Exception) { reportCloseFailure(error) }
                catch (error: LinkageError) { reportCloseFailure(error) }
            }
        }
    }

    override fun close() {
        closed = true
        reset()
    }

    private fun fallbackWork(requests: List<ImageTileRequest>, cached: Set<ImageTileKey>): List<Work> =
        requests.filter { it.key !in cached }.map { Work(it, null, generation = generation) }

    /** Reserve the highest-priority prefix, including already resident tiles. */
    private fun selectPriorityPrefix(requests: List<ImageTileRequest>): List<ImageTileRequest> {
        var reservedBytes = 0L
        val selected = ArrayList<ImageTileRequest>(requests.size)
        for (request in requests) {
            val cost = tileBytes(request)
            if (cost > budgetBytes - reservedBytes) break
            selected += request
            reservedBytes += cost
        }
        return selected
    }

    private fun tileBytes(request: ImageTileRequest): Long = allocationBytes[request.key]
        ?: (request.sourceWidth.toLong().coerceAtLeast(1L) *
            request.sourceHeight.toLong().coerceAtLeast(1L) * 4L)

    private fun reportCloseFailure(error: Throwable) {
        unavailable = true
        report("Native tile cache close failed", error)
    }

    private fun disable(error: Throwable) {
        unavailable = true
        report("Native tile cache failed, using Android cache policy", error)
        try { reset() } catch (_: Exception) { }
        catch (_: LinkageError) { }
    }

    private fun key(source: String, key: ImageTileKey): String = "$source/${key.column}/${key.row}"

    private companion object {
        const val DEFAULT_NATIVE_BUDGET_BYTES: Long = 32L * 1024L * 1024L
    }
}

/** One main-thread consumer cancels and joins obsolete refreshes before starting the latest. */
internal class CoreTileRefreshQueue : AutoCloseable {
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private var consuming = false

    fun request() {
        requests.trySend(Unit)
    }

    suspend fun consume(refresh: suspend () -> Unit) {
        check(!consuming) { "Tile refresh queue already has a consumer" }
        consuming = true
        try {
            requests.receiveAsFlow().collectLatest { refresh() }
        } finally {
            consuming = false
        }
    }

    override fun close() {
        requests.close()
    }
}

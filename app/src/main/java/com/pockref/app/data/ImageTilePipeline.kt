package com.pockref.app.data

import kotlinx.coroutines.CoroutineDispatcher
import com.pockref.app.model.SceneImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class DecodedImageTile<T : Any>(
    val request: ImageTileRequest,
    val bitmap: T,
)

internal class ImageTilePipeline<T : Any>(
    private val decodeTile: suspend (SceneImage, ImageTileRequest) -> T?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val discardTile: (T) -> Unit = {},
) {
    private val decodePermit = Semaphore(1)

    suspend fun decode(
        image: SceneImage,
        requests: List<ImageTileRequest>,
        onTileDecoded: (DecodedImageTile<T>) -> Unit = {},
    ): List<DecodedImageTile<T>> = coroutineScope {
        requests.map { request ->
            async {
                var bitmap: T? = null
                var published = false
                try {
                    decodePermit.withPermit {
                        withContext(ioDispatcher) {
                            // Keep ownership before returning across the dispatcher.
                            // Prompt cancellation can discard withContext's result.
                            bitmap = decodeTile(image, request)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    bitmap?.let { decoded ->
                        DecodedImageTile(request, decoded).also {
                            onTileDecoded(it)
                            published = true
                        }
                    }
                } finally {
                    if (!published) bitmap?.let(discardTile)
                }
            }
        }.awaitAll().filterNotNull()
    }
}

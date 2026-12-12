package works.resolve.pathfinder.codingagent.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import works.resolve.pathfinder.ai.Content
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.ModelImageResizeOptions
import works.resolve.pathfinder.ai.TextContent

// Parallel tools may return images at the same time; keep only one decode/encode working set.
private val imageDispatcher = Dispatchers.Default.limitedParallelism(1)

internal suspend fun normalizeToolResultImages(
    content: List<Content>,
    decoder: ToolImageDecoder,
    resizeOptions: ModelImageResizeOptions?
): List<Content> {
    if (content.none { it is ImageContent }) return content
    return withContext(imageDispatcher) {
        var changed = false
        val normalized = buildList {
            for (block in content) {
                ensureActive()
                val resized = if (block is ImageContent) {
                    try {
                        resizeImage(block, decoder, resizeOptions)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: OutOfMemoryError) {
                        // A failed bitmap allocation must not start another encoding attempt.
                        null
                    } catch (_: Exception) {
                        // A broken image or unavailable codec must not discard the tool's output.
                        null
                    }
                } else {
                    null
                }
                if (resized == null) {
                    add(block)
                } else {
                    add(resized.image)
                    add(TextContent(formatDimensionNote(resized)))
                    changed = true
                }
            }
        }
        if (changed) normalized else content
    }
}

package works.resolve.pathfinder.codingagent.utils

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Base64
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.ModelImageResizeOptions

/**
 * Runs on the image worker. The target callback receives display-oriented dimensions;
 * a null target skips decoding pixels altogether.
 */
fun interface ToolImageDecoder {
    fun decode(
        bytes: ByteArray,
        mimeType: String,
        targetSize: (ImageDimensions) -> ImageDimensions?
    ): DecodedToolImage?
}

data class ImageDimensions(val width: Int, val height: Int)

interface DecodedToolImage : AutoCloseable {
    /** Null quality selects PNG. The byte limit here is for raw output, before base64. */
    fun encode(size: ImageDimensions, jpegQuality: Int?, maxBytes: Int): ByteArray?
}

internal data class ResizedImage(
    val image: ImageContent,
    val originalSize: ImageDimensions,
    val size: ImageDimensions
)

private val supportedMimeTypes = setOf("image/jpeg", "image/png", "image/webp")

internal suspend fun resizeImage(
    image: ImageContent,
    decoder: ToolImageDecoder,
    options: ModelImageResizeOptions?
): ResizedImage? {
    if (image.mimeType !in supportedMimeTypes) return null
    val maxWidth = options?.maxWidth ?: 2000
    val maxHeight = options?.maxHeight ?: 2000
    val maxBytes = options?.maxBytes ?: 4_718_592 // 4.5 MiB of base64, below Anthropic's limit.
    val jpegQuality = options?.jpegQuality ?: 80
    require(maxWidth > 0 && maxHeight > 0 && maxBytes > 0 && jpegQuality in 1..100)
    val maxRawBytes = (maxBytes - 1) / 4 * 3
    if (maxRawBytes == 0) return null

    val context = currentCoroutineContext()
    val bytes = Base64.getDecoder().decode(image.data)
    lateinit var original: ImageDimensions
    lateinit var target: ImageDimensions
    context.ensureActive()
    val decoded = decoder.decode(bytes, image.mimeType) { size ->
        context.ensureActive()
        original = size
        if (size.width <= maxWidth && size.height <= maxHeight && base64Size(bytes) < maxBytes) {
            null
        } else {
            target = fitDimensions(size, maxWidth, maxHeight)
            target
        }
    } ?: return null

    decoded.use {
        val fallbackQualities = listOf(85, 70, 55, 40).filterNot { it == jpegQuality }
        var size = target
        fun encode(quality: Int?): ByteArray? {
            context.ensureActive()
            val result = decoded.encode(size, quality, maxRawBytes)
            context.ensureActive()
            return result?.takeIf { it.isNotEmpty() && base64Size(it) < maxBytes }
        }
        while (true) {
            val png = encode(null)
            val jpeg = encode(jpegQuality)
            val candidate = if (png != null &&
                (jpeg == null || base64Size(png) <= base64Size(jpeg))
            ) {
                png to "image/png"
            } else {
                (jpeg ?: fallbackQualities.firstNotNullOfOrNull(::encode))?.let {
                    it to "image/jpeg"
                }
            }
            if (candidate != null) {
                val (data, mimeType) = candidate
                return ResizedImage(
                    ImageContent(Base64.getEncoder().encodeToString(data), mimeType),
                    original,
                    size
                )
            }
            if (size.width == 1 && size.height == 1) break
            size = ImageDimensions(
                (size.width * 3L / 4).toInt().coerceAtLeast(1),
                (size.height * 3L / 4).toInt().coerceAtLeast(1)
            )
        }
    }
    return null
}

private fun base64Size(bytes: ByteArray): Long = (bytes.size + 2L) / 3 * 4

private fun fitDimensions(size: ImageDimensions, maxWidth: Int, maxHeight: Int): ImageDimensions {
    var (width, height) = size
    if (width > maxWidth) {
        height = (height.toDouble() * maxWidth / width).roundToInt().coerceAtLeast(1)
        width = maxWidth
    }
    if (height > maxHeight) {
        width = (width.toDouble() * maxHeight / height).roundToInt().coerceAtLeast(1)
        height = maxHeight
    }
    return ImageDimensions(width, height)
}

internal fun formatDimensionNote(result: ResizedImage): String {
    val (originalWidth, originalHeight) = result.originalSize
    val (width, height) = result.size
    val scale = BigDecimal(originalWidth.toDouble() / width).setScale(2, RoundingMode.HALF_UP)
    return "[Image: original ${originalWidth}x$originalHeight, displayed at ${width}x$height. " +
        "Multiply coordinates by $scale to map to original image.]"
}

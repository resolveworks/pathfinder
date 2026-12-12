package works.resolve.pathfinder.runtime

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.OutputStream
import okio.Buffer
import works.resolve.pathfinder.codingagent.utils.DecodedToolImage
import works.resolve.pathfinder.codingagent.utils.ImageDimensions
import works.resolve.pathfinder.codingagent.utils.ToolImageDecoder

internal object AndroidToolImageDecoder : ToolImageDecoder {
    override fun decode(
        bytes: ByteArray,
        mimeType: String,
        targetSize: (ImageDimensions) -> ImageDimensions?
    ): DecodedToolImage? = try {
        val source = ImageDecoder.createSource(bytes)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            if (info.mimeType != mimeType) throw SkipDecode
            // ImageDecoder applies EXIF orientation to both the header size and the bitmap.
            val size = targetSize(ImageDimensions(info.size.width, info.size.height))
                ?: throw SkipDecode
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(size.width, size.height)
        }
        BitmapImage(bitmap)
    } catch (_: SkipDecode) {
        null
    }

    // ImageDecoder exposes header metadata only through this callback on supported APIs.
    private object SkipDecode : RuntimeException(null, null, false, false)
}

private class BitmapImage(private val source: Bitmap) : DecodedToolImage {
    private var scaled: Bitmap? = null

    override fun encode(size: ImageDimensions, jpegQuality: Int?, maxBytes: Int): ByteArray? {
        val bitmap = bitmapAt(size)
        val format = when (jpegQuality) {
            null -> Bitmap.CompressFormat.PNG
            else -> Bitmap.CompressFormat.JPEG
        }
        val output = BoundedImageOutput(maxBytes)
        return if (bitmap.compress(format, jpegQuality ?: 100, output) && !output.overflow) {
            output.buffer.readByteArray()
        } else {
            null
        }
    }

    private fun bitmapAt(size: ImageDimensions): Bitmap {
        val current = scaled ?: source
        if (current.width == size.width && current.height == size.height) return current
        scaled?.recycle()
        scaled = null
        // Rescale from the initial target bitmap, not from already reduced retries.
        if (source.width == size.width && source.height == size.height) return source
        return Bitmap.createScaledBitmap(source, size.width, size.height, true).also { scaled = it }
    }

    override fun close() {
        scaled?.recycle()
        source.recycle()
    }
}

// Bitmap.compress is synchronous; discard over-budget bytes without throwing into native code.
private class BoundedImageOutput(private val maxBytes: Int) : OutputStream() {
    val buffer = Buffer()
    var overflow = false
        private set

    override fun write(value: Int) {
        if (accepts(1)) buffer.writeByte(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (accepts(length)) buffer.write(bytes, offset, length)
    }

    private fun accepts(length: Int): Boolean {
        if (overflow) return false
        if (buffer.size + length <= maxBytes) return true
        overflow = true
        buffer.clear()
        return false
    }
}

package works.resolve.pathfinder.tools.webfetch

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StillImageFormatTest {

    @Test
    fun `still images are accepted only for their own MIME type`() {
        val fixtures = listOf(
            jpeg to "image/jpeg",
            png to "image/png",
            vp8 to "image/webp",
            vp8l to "image/webp",
            extendedWebp to "image/webp"
        )
        val mimeTypes = listOf("image/jpeg", "image/png", "image/webp", "application/octet-stream")
        for ((bytes, actualMime) in fixtures) {
            for (mime in mimeTypes) {
                assertEquals(
                    actualMime == mime,
                    StillImageFormat.fromMimeType(mime)?.matches(bytes) == true,
                    "$actualMime as $mime"
                )
            }
        }
        for (mime in mimeTypes) {
            assertFalse(StillImageFormat.fromMimeType(mime)?.matches(byteArrayOf()) == true)
        }
    }

    @Test
    fun `JPEG needs a marker after SOI`() {
        assertFalse(StillImageFormat.JPEG.matches(jpeg.copyOf(2)))
        assertFalse(StillImageFormat.JPEG.matches(jpeg.copyOf().apply { this[2] = 0 }))
    }

    @Test
    fun `PNG rejects an animation chunk but not the same bytes in text metadata`() {
        assertFalse(StillImageFormat.PNG.matches(apng))
        assertTrue(StillImageFormat.PNG.matches(png))
    }

    @Test
    fun `PNG requires a complete IHDR and walks only in bounds up to IDAT`() {
        assertFalse(StillImageFormat.PNG.matches(png.copyOf(32)))
        assertFalse(StillImageFormat.PNG.matches(png.copyOf().apply { this[11] = 12 }))
        assertFalse(StillImageFormat.PNG.matches(png.copyOf().apply { this[19] = 0 }))
        assertFalse(StillImageFormat.PNG.matches(png.copyOf().apply { fill(-1, 33, 37) }))
        assertFalse(StillImageFormat.PNG.matches(png.copyOf(65)))
    }

    @Test
    fun `WebP rejects animation indicated by VP8X or animation chunks`() {
        assertFalse(StillImageFormat.WEBP.matches(animatedWebp))
        assertFalse(StillImageFormat.WEBP.matches(extendedWebp.copyOf().apply { this[20] = 0x12 }))
        val animationChunk = byteArrayOf(0x41, 0x4e, 0x49, 0x4d, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        val unflagged = (vp8 + animationChunk).apply { this[4] = (size - 8).toByte() }
        assertFalse(StillImageFormat.WEBP.matches(unflagged))
    }

    @Test
    fun `WebP requires a bounded RIFF container and a recognizable image chunk`() {
        assertFalse(StillImageFormat.WEBP.matches(vp8.copyOf().apply { this[8] = 0 }))
        assertFalse(StillImageFormat.WEBP.matches(vp8.copyOf(vp8.size - 1)))
        assertFalse(StillImageFormat.WEBP.matches(vp8.copyOf().apply { fill(-1, 16, 20) }))
        assertFalse(StillImageFormat.WEBP.matches(vp8.copyOf().apply { this[23] = 0 }))
        val missingPadding = vp8l.copyOf(vp8l.size - 1).apply { this[4] = (size - 8).toByte() }
        assertFalse(StillImageFormat.WEBP.matches(missingPadding))
        val extendedHeaderOnly = extendedWebp.copyOf(30).apply { this[4] = (size - 8).toByte() }
        assertFalse(StillImageFormat.WEBP.matches(extendedHeaderOnly))
    }

    private companion object {
        // 1×1 images; the animated fixtures contain two frames.
        val jpeg = decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRof" +
                "Hh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAAB" +
                "AAAAAAAAAAAAAAAAAAAAAf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AH//Z"
        )
        val png = decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADHRFWHRDb21tZW50AGFjVEzG7PoN" +
                "AAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC"
        )
        val apng = decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAACGFjVEwAAAACAAAAAPONk3AAAAAa" +
                "ZmNUTAAAAAAAAAABAAAAAQAAAAAAAAAAAAEACgAAWn8w0AAAAAxJREFUeJxj+M/AAAADAQEAyf6S" +
                "7wAAABpmY1RMAAAAAQAAAAEAAAABAAAAAAAAAAAAAQAKAADBDNoEAAAAEGZkQVQAAAACeJxjYGD4" +
                "DwABAwEAaL/t9AAAAABJRU5ErkJggg=="
        )
        val vp8 = decode(
            "UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoBAAEAAUAmJaACdLoB+AADsAD+8ut//NgVzXPv9//S" +
                "4P0uD9Lg/9KQAAA="
        )
        val vp8l = decode("UklGRhwAAABXRUJQVlA4TA8AAAAvAAAAAAcQ/Y/+ByKi/wEA")
        val extendedWebp = decode(
            "UklGRlgAAABXRUJQVlA4WAoAAAAQAAAAAAAAAAAAQUxQSAIAAAAAgFZQOCAwAAAA0AEAnQEqAQAB" +
                "AAFAJiWgAnS6AfgAA7AA/vLrf/zYFc1z7/f/0uD9Lg/S4P/SkAAA"
        )
        val animatedWebp = decode(
            "UklGRsQAAABXRUJQVlA4WAoAAAACAAAAAAAAAAAAQU5JTQYAAAAAAAAAAABBTk1GSgAAAAAAAAAA" +
                "AAAAAAAAAGQAAAJWUDggMgAAADABAJ0BKgEAAQABQCYloAADcAD+8ut///mwP/bz/wR6Af//0uD/" +
                "/pcH//S4P/SkAAAAQU5NRkYAAAAAAAAAAAAAAAAAAABkAAAAVlA4IC4AAAA0AQCdASoBAAEAAAAm" +
                "JaAAA3AA/vtV4///S4P/+lwf/9Lg/9Lg//rV5Vesq6AA"
        )

        fun decode(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)
    }
}

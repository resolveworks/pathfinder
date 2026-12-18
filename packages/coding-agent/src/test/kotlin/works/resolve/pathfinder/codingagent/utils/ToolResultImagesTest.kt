package works.resolve.pathfinder.codingagent.utils

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import works.resolve.pathfinder.agent.AgentEvent
import works.resolve.pathfinder.agent.AgentTool
import works.resolve.pathfinder.agent.AgentToolResult
import works.resolve.pathfinder.agent.AgentToolUpdateCallback
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.ModelImageInputLimits
import works.resolve.pathfinder.ai.ModelImageResizeOptions
import works.resolve.pathfinder.ai.ModelInputLimits
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Tool
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.testing.FauxProvider
import works.resolve.pathfinder.codingagent.core.ModelRuntime
import works.resolve.pathfinder.codingagent.core.SessionManager
import works.resolve.pathfinder.codingagent.core.Settings
import works.resolve.pathfinder.codingagent.core.SettingsManager
import works.resolve.pathfinder.codingagent.core.createAgentSession
import works.resolve.pathfinder.codingagent.core.modelsStreamFn

class ToolResultImagesTest {
    private val image = ImageContent("AQIDBAUG", "image/png")

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `the current model profile applies once before tool end, persistence and replay`() =
        runTest {
            val limits =
                ModelInputLimits(ModelImageInputLimits(ModelImageResizeOptions(maxWidth = 100)))
            val small = FauxProvider().model.copy(id = "small", inputLimits = limits)
            val faux = FauxProvider(additionalModels = listOf(small))
            val codec = TestCodec(ImageDimensions(400, 200)) { _, _ -> byteArrayOf(1, 2, 3) }
            val args = JsonObject(emptyMap())
            val tool = object : AgentTool {
                override val label = "Screenshot"
                override val definition = Tool("screenshot", label, args)
                override suspend fun execute(
                    toolCallId: String,
                    arguments: JsonObject,
                    onUpdate: AgentToolUpdateCallback
                ) = AgentToolResult(listOf(image))
            }
            val reply = AssistantMessage(
                listOf(TextContent("ok")),
                small.api,
                small.provider,
                small.id,
                stopReason = StopReason.STOP
            )
            faux.appendResponse(
                reply.copy(
                    content = listOf(ToolCall("call", tool.definition.name, args)),
                    stopReason = StopReason.TOOL_USE
                )
            )
            val requests = mutableListOf<ToolResultMessage>()
            repeat(2) {
                faux.appendResponse { context, _, _, _ ->
                    requests.add(context.messages.filterIsInstance<ToolResultMessage>().single())
                    reply
                }
            }
            val file = temp.newFile("chat.jsonl")
            suspend fun open() = createAgentSession(
                manager = SessionManager.open(file),
                settingsManager = SettingsManager.inMemory(
                    Settings(defaultProvider = faux.model.provider, defaultModel = faux.model.id)
                ),
                modelRuntime = ModelRuntime(faux.models).apply { refresh() },
                streamFn = modelsStreamFn(faux.models),
                tools = listOf(tool),
                toolImageDecoder = codec
            ).session
            val session = open()
            session.setModel(small)
            val end = async(start = CoroutineStart.UNDISPATCHED) {
                session.events.filterIsInstance<AgentEvent.ToolExecutionEnd>().first()
            }
            session.prompt("capture")
            session.dispose()
            val content = end.await().result.content
            assertEquals(ImageDimensions(100, 50), codec.target)
            assertEquals(ImageContent("AQID", "image/png"), content.first())
            assertEquals(content, requests.single().content)

            val reopened = open()
            reopened.prompt("continue")
            reopened.dispose()
            assertEquals(listOf(content, content), requests.map { it.content })
            assertEquals(1, codec.closes)
        }

    @Test
    fun `text-only results pass through without consulting the decoder`() = runTest {
        val content = listOf(TextContent("text"))
        val decoder = ToolImageDecoder { _, _, _ -> throw AssertionError("Unexpected decode") }
        assertSame(content, normalizeToolResultImages(content, decoder, null))
    }

    @Test
    fun `an image already within all limits passes through without a pixel decode`() = runTest {
        val content = listOf(TextContent("thumbnail"), image.copy(mimeType = "image/webp"))
        val codec = TestCodec(ImageDimensions(2_000, 1_000))
        assertSame(content, normalizeToolResultImages(content, codec, null))
        assertEquals(null, codec.target)
        assertEquals(emptyList(), codec.attempts)
    }

    @Test
    fun `default dimensions resize with a coordinate note immediately after the image`() = runTest {
        val before = TextContent("before")
        val after = TextContent("after")
        val corrupt = image.copy(data = "not base64!")
        val content = listOf(before, image, corrupt, after)
        val target = ImageDimensions(1_000, 2_000)
        val codec = TestCodec(ImageDimensions(2_400, 4_800)) { _, quality ->
            // Both fit, and the shorter JPEG wins.
            if (quality == null) ByteArray(9) else byteArrayOf(1, 2, 3)
        }
        val normalized = normalizeToolResultImages(content, codec, null)
        assertNotSame(content, normalized)
        assertEquals(target, codec.target)
        assertEquals(listOf(Attempt(target, null), Attempt(target, 80)), codec.attempts)
        assertSame(before, normalized[0])
        assertEquals(ImageContent("AQID", "image/jpeg"), normalized[1])
        assertEquals(
            TextContent(
                "[Image: original 2400x4800, displayed at 1000x2000. " +
                    "Multiply coordinates by 2.40 to map to original image.]"
            ),
            normalized[2]
        )
        assertSame(corrupt, normalized[3])
        assertSame(after, normalized[4])
        assertEquals(1, codec.closes)
    }

    @Test
    fun `base64 ceiling is exclusive and PNG wins ties in encoded size`() = runTest {
        val size = ImageDimensions(100, 50)
        val codec = TestCodec(size) { _, quality ->
            // Both candidates encode to 4 bytes; JPEG's shorter raw size is irrelevant.
            if (quality == null) ByteArray(3) else ByteArray(2)
        }
        val content = listOf(image) // 6 raw bytes encode to 8, exactly maxBytes.
        val normalized =
            normalizeToolResultImages(content, codec, ModelImageResizeOptions(maxBytes = 8))
        assertEquals(size, codec.target)
        assertEquals(ImageContent("AAAA", "image/png"), normalized[0])
        assertEquals(
            TextContent(
                "[Image: original 100x50, displayed at 100x50. " +
                    "Multiply coordinates by 1.00 to map to original image.]"
            ),
            normalized[1]
        )
        assertEquals(listOf(3, 3), codec.rawLimits)
    }

    @Test
    fun `custom profile tries distinct JPEG qualities before reducing dimensions`() = runTest {
        val target = ImageDimensions(8, 4)
        val smaller = ImageDimensions(6, 3)
        val codec = TestCodec(ImageDimensions(30, 15)) { size, quality ->
            if (size == smaller && quality == 55) ByteArray(3) else ByteArray(6)
        }
        val normalized = normalizeToolResultImages(
            listOf(image),
            codec,
            ModelImageResizeOptions(maxWidth = 10, maxHeight = 4, maxBytes = 8, jpegQuality = 70)
        )
        assertEquals(target, codec.target)
        assertEquals(
            listOf(null, 70, 85, 55, 40).map { Attempt(target, it) } +
                listOf(null, 70, 85, 55).map { Attempt(smaller, it) },
            codec.attempts
        )
        assertEquals(ImageContent("AAAA", "image/jpeg"), normalized[0])
    }

    @Test
    fun `preserves the original result when no candidate fits even at one pixel`() = runTest {
        val content = listOf(image)
        val codec = TestCodec(ImageDimensions(4, 2)) { _, _ -> ByteArray(6) }
        assertSame(
            content,
            normalizeToolResultImages(content, codec, ModelImageResizeOptions(maxBytes = 8))
        )
        assertEquals(
            listOf(
                ImageDimensions(4, 2),
                ImageDimensions(3, 1),
                ImageDimensions(2, 1),
                ImageDimensions(1, 1)
            ),
            codec.attempts.map { it.size }.distinct()
        )
        assertEquals(1, codec.closes)
    }

    @Test
    fun `preserves the original on decode failure`() = runTest {
        val content = listOf(image)
        val decoder = ToolImageDecoder { _, _, _ -> throw IOException("Unreadable image") }
        assertSame(content, normalizeToolResultImages(content, decoder, null))
    }

    @Test
    fun `allocation failure closes the bitmap without trying another encoding`() = runTest {
        val content = listOf(image)
        val codec = TestCodec(ImageDimensions(4_000, 1_000)) { _, _ -> throw OutOfMemoryError() }
        assertSame(content, normalizeToolResultImages(content, codec, null))
        assertEquals(1, codec.attempts.size)
        assertEquals(1, codec.closes)
    }

    @Test
    fun `cancellation escapes unchanged and closes the decoded image`() = runTest {
        val cancellation = CancellationException("Aborted")
        val codec = TestCodec(ImageDimensions(4_000, 1_000)) { _, _ -> throw cancellation }
        val thrown = assertFailsWith<CancellationException> {
            normalizeToolResultImages(listOf(image), codec, null)
        }
        // Test dispatchers can recover the stack trace by copying the exception.
        assertSame(cancellation, if (thrown === cancellation) thrown else thrown.cause)
        assertEquals(1, codec.closes)
    }

    private data class Attempt(val size: ImageDimensions, val quality: Int?)

    private class TestCodec(
        private val size: ImageDimensions,
        private val encoded: (ImageDimensions, Int?) -> ByteArray? = { _, _ -> null }
    ) : ToolImageDecoder {
        var target: ImageDimensions? = null
        val attempts = mutableListOf<Attempt>()
        val rawLimits = mutableListOf<Int>()
        var closes = 0

        override fun decode(
            bytes: ByteArray,
            mimeType: String,
            targetSize: (ImageDimensions) -> ImageDimensions?
        ): DecodedToolImage? {
            target = targetSize(size) ?: return null
            return object : DecodedToolImage {
                override fun encode(
                    size: ImageDimensions,
                    jpegQuality: Int?,
                    maxBytes: Int
                ): ByteArray? {
                    attempts.add(Attempt(size, jpegQuality))
                    rawLimits.add(maxBytes)
                    return encoded(size, jpegQuality)
                }

                override fun close() {
                    closes++
                }
            }
        }
    }
}

package works.resolve.pathfinder.codingagent.core

import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.Cost
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.SystemMessage
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.utils.AssistantMessageDiagnostic
import works.resolve.pathfinder.ai.utils.DiagnosticErrorInfo

class JsonlCodecTest {

    private fun assistant(text: String, ts: Long) = AssistantMessage(
        content = listOf(TextContent(text)),
        api = "openai-completions",
        provider = "zai",
        model = "glm-4.6",
        usage = Usage(
            input = 1,
            output = 1,
            reasoning = 0,
            totalTokens = 2,
            cost = Cost(0.0, 0.0, 0.0, 0.0, 0.0)
        ),
        stopReason = StopReason.STOP,
        timestamp = ts
    )

    private fun roundtripEntry(entry: SessionEntry): SessionEntry {
        val line = JsonlCodec.encodeEntryLine(entry).trimEnd()
        val parsed = JsonlCodec.parseLine(line)
        return assertIs<JsonlCodec.Line.Entry>(parsed).entry
    }

    @Test
    fun `header line shape and roundtrip`() {
        val line = JsonlCodec.encodeHeaderLine(JsonlCodec.SessionHeader("sess-1", 0))
        assertTrue(line.endsWith("}\n") && !line.dropLast(1).contains("\n"))
        val timestamp = Json.parseToJsonElement(
            line
        ).jsonObject["timestamp"]!!.jsonPrimitive.content
        assertEquals("1970-01-01T00:00:00.000Z", timestamp)
        val parsed = assertIs<JsonlCodec.Line.Header>(JsonlCodec.parseLine(line.trimEnd()))
        assertEquals("sess-1", parsed.header.id)
        assertEquals(0L, parsed.header.timestamp)
    }

    @Test
    fun `timestamps use three-digit iso millis`() {
        val line = JsonlCodec.encodeEntryLine(
            ModelChangeEntry("e1", null, 1759098220386L, "zai", "glm-4.7")
        )
        val parsed = Json.parseToJsonElement(line).jsonObject["timestamp"]!!.jsonPrimitive.content
        assertEquals("2025-09-28T22:23:40.386Z", parsed)
        assertEquals(1759098220386L, JsonlCodec.parseIso(parsed))
    }

    @Test
    fun `session filename replaces separators`() {
        assertEquals(
            "2026-09-05T19-03-40-386Z_abc.jsonl",
            JsonlCodec.sessionFileName(JsonlCodec.parseIso("2026-09-05T19:03:40.386Z")!!, "abc")
        )
    }

    @Test
    fun `message entries roundtrip with full transcript shapes`() {
        val user = MessageEntry("m0", null, 7L, UserMessage.ofText("hello", 1L))
        assertEquals(user, roundtripEntry(user))

        val assistant = MessageEntry(
            "m1",
            "m0",
            8L,
            assistant("hi", 2L).copy(
                rawStopReason = "stop",
                responseId = "r",
                responseModel = "glm-4.6-actual",
                providerThinkingLevel = "high",
                thinkingLevel = ModelThinkingLevel.HIGH,
                diagnostics = listOf(
                    AssistantMessageDiagnostic(
                        type = "retry",
                        timestamp = 5L,
                        error = DiagnosticErrorInfo(
                            name = "TimeoutError",
                            message = "timed out",
                            stack = "stack",
                            code = JsonPrimitive(504)
                        ),
                        details = Json.parseToJsonElement("{\"attempt\":2}").jsonObject
                    )
                ),
                endTurn = true,
                durationMs = 42L,
                usage = assistant("hi", 2L).usage.copy(
                    cost = assistant("hi", 2L).usage.cost.copy(totalFromProvider = true)
                )
            )
        )
        assertEquals(assistant, roundtripEntry(assistant))

        val deferred = MessageEntry(
            "d0",
            "m1",
            9L,
            assistant("later", 1L).copy(stopReason = StopReason.DEFERRED)
        )
        // Deferred stop reason survives the wire: deferred assistant
        // messages are dropped from context, so the value must persist.
        assertEquals(deferred, roundtripEntry(deferred))

        val tool = MessageEntry(
            "m2",
            "m1",
            9L,
            ToolResultMessage(
                toolCallId = "c1",
                toolName = "read",
                content = listOf(TextContent("ok")),
                isError = false,
                timestamp = 3L,
                durationMs = 7L
            )
        )
        assertEquals(tool, roundtripEntry(tool))
    }

    @Test
    fun `context edit entries roundtrip`() {
        val nullEdit = ContextEditEntry(
            id = "e1",
            parentId = null,
            timestamp = 1L,
            targetId = "m0",
            replacement = null
        )
        val stringEdit = ContextEditEntry(
            id = "e2",
            parentId = "e1",
            timestamp = 2L,
            targetId = "m1",
            replacement = ContextEditReplacement(ContextEditableContent.Text("edited"))
        )
        val blocksEdit = ContextEditEntry(
            id = "e3",
            parentId = "e2",
            timestamp = 3L,
            targetId = "m2",
            replacement = ContextEditReplacement(
                ContextEditableContent.Blocks(
                    listOf(TextContent("blocks"), ImageContent("data", "image/png"))
                )
            )
        )
        listOf(nullEdit, stringEdit, blocksEdit).forEach {
            assertEquals(it, roundtripEntry(it))
        }

        val nullWire = Json.parseToJsonElement(
            JsonlCodec.encodeEntryLine(nullEdit).trimEnd()
        ).jsonObject
        assertEquals(JsonNull, nullWire["replacement"])
        val stringWire = Json.parseToJsonElement(
            JsonlCodec.encodeEntryLine(stringEdit).trimEnd()
        ).jsonObject
        assertEquals(
            "edited",
            stringWire["replacement"]!!.jsonObject["content"]!!.jsonPrimitive.content
        )
    }

    @Test
    fun `malformed typed payloads fall back to raw entries`() {
        val line = "{\"type\":\"context_edit\",\"id\":\"e1\",\"parentId\":null," +
            "\"timestamp\":\"1970-01-01T00:00:00.001Z\",\"targetId\":\"m0\"," +
            "\"replacement\":{\"content\":1}}"
        val entry =
            assertIs<RawEntry>(assertIs<JsonlCodec.Line.Entry>(JsonlCodec.parseLine(line)).entry)
        assertEquals("e1", entry.id)
    }

    @Test
    fun `configuration compaction and branch summary entries roundtrip`() {
        val entries = listOf(
            ModelChangeEntry("e1", null, 1L, provider = "zai", modelId = "glm-4.7"),
            ThinkingLevelEntry("e2", "e1", 2L, thinkingLevel = "high"),
            BranchSummaryEntry("e3", "e2", 3L, fromId = "e1", summary = "s"),
            CompactionEntry(
                id = "e4",
                parentId = "e3",
                timestamp = 4L,
                summary = "sum",
                firstKeptEntryId = "e2",
                tokensBefore = 100
            )
        )
        entries.forEach { assertEquals(it, roundtripEntry(it)) }

        // Compaction usage and system-message replay roundtrip.
        val compaction = CompactionEntry(
            id = "e5",
            parentId = "e4",
            timestamp = 5L,
            summary = "sum2",
            firstKeptEntryId = "e4",
            tokensBefore = 200,
            usage = Usage(1, 2, 0, 0, 0, 0, 3, Cost(0.0, 0.0, 0.0, 0.0, 0.0)),
            systemMessage = SystemMessage(
                content = listOf(TextContent("prompt")),
                sections = mapOf("preamble" to "researcher"),
                timestamp = 5L
            )
        )
        assertEquals(compaction, roundtripEntry(compaction))
    }

    @Test
    fun `assistant wire shape matches pi files`() {
        // pi serializes lowercase stop reasons. Its optional `reasoning` is
        // written whenever the provider reported one (explicit 0 included)
        // and omitted only when undefined; the typed Usage folds undefined
        // into 0, so the codec omits zero.
        val entry = MessageEntry(
            "m",
            null,
            0L,
            assistant("bye", 0L).copy(stopReason = StopReason.ABORTED)
        )
        val line = JsonlCodec.encodeEntryLine(entry).trimEnd()
        assertTrue("\"stopReason\":\"aborted\"" in line)
        assertTrue("reasoning" !in line)

        val piLine =
            """{"type":"message","id":"m","parentId":null,""" +
                """"timestamp":"2026-09-05T19:03:40.386Z",""" +
                """"message":{"role":"assistant","timestamp":1,"content":[],""" +
                """"api":"openai-completions","provider":"zai","model":"glm-4.6",""" +
                """"usage":{"input":1,"output":1,"cacheRead":0,"cacheWrite":0,""" +
                """"totalTokens":2,"cost":{"input":0,"output":0,"cacheRead":0,""" +
                """"cacheWrite":0,"total":0}},"stopReason":"aborted"}}"""
        val decoded = assertIs<JsonlCodec.Line.Entry>(JsonlCodec.parseLine(piLine)).entry
        val message = assertIs<AssistantMessage>((decoded as MessageEntry).message)
        assertEquals(StopReason.ABORTED, message.stopReason)
        assertEquals(0, message.usage.reasoning)
        // Only pi's wire strings decode; old Pathfinder shapes ("ABORTED",
        // "tool_use") are invalid data and stay raw rather than joining the tree.
        assertIs<RawEntry>(
            assertIs<JsonlCodec.Line.Entry>(
                JsonlCodec.parseLine(
                    piLine.replace("\"stopReason\":\"aborted\"", "\"stopReason\":\"ABORTED\"")
                )
            ).entry
        )
        assertIs<RawEntry>(
            assertIs<JsonlCodec.Line.Entry>(
                JsonlCodec.parseLine(
                    piLine.replace("\"stopReason\":\"aborted\"", "\"stopReason\":\"tool_use\"")
                )
            ).entry
        )

        // pi's wire value for TOOL_USE is camelCase.
        val toolUse = MessageEntry(
            "t",
            null,
            0L,
            assistant("run", 0L).copy(stopReason = StopReason.TOOL_USE)
        )
        assertTrue("\"stopReason\":\"toolUse\"" in JsonlCodec.encodeEntryLine(toolUse).trimEnd())
        assertEquals(toolUse, roundtripEntry(toolUse))
    }

    @Test
    fun `null or missing content decodes to empty content list`() {
        val withNull =
            """{"type":"message","id":"m","parentId":null,""" +
                """"timestamp":"2026-09-05T19:03:40.386Z",""" +
                """"message":{"role":"user","timestamp":1,"content":null}}"""
        val missing = withNull.replace(",\"content\":null", "")
        for (line in listOf(withNull, missing)) {
            val entry = assertIs<JsonlCodec.Line.Entry>(JsonlCodec.parseLine(line)).entry
            val message = assertIs<UserMessage>((entry as MessageEntry).message)
            assertTrue(message.content.isEmpty())
        }
    }

    @Test
    fun `blank malformed and unknown lines are skipped`() {
        assertNull(JsonlCodec.parseLine(""))
        assertNull(JsonlCodec.parseLine("   "))
        assertNull(JsonlCodec.parseLine("{ torn"))
        // Unknown type without the raw minimum (string id, timestamp).
        assertNull(JsonlCodec.parseLine("""{"type":"nope","id":"x"}"""))
        assertNull(JsonlCodec.parseLine("""not json at all"""))
        // Entries before a header are dropped by callers; the codec itself
        // still parses them.
        assertIs<JsonlCodec.Line.Entry>(
            JsonlCodec.parseLine(
                """{"type":"message","id":"m","parentId":null,""" +
                    """"timestamp":"2026-09-05T19:03:40.386Z",""" +
                    """"message":{"role":"user","timestamp":1,"content":[]}}"""
            )
        )
    }

    @Test
    fun `old v4 mutation lines are skipped`() {
        // The previous Pathfinder format's header and mutation lines are
        // neither migrated nor parsed.
        assertNull(
            JsonlCodec.parseLine("""{"kind":"header","version":4,"id":"a","createdAt":0}""")
        )
        assertNull(
            JsonlCodec.parseLine(
                """{"kind":"entry","seq":1,"id":"a","type":"message","parentId":null,"timestamp":1,"message":{"role":"user","timestamp":1,"content":[]}}"""
            )
        )
    }

    @Test
    fun `unknown entry types decode as raw entries and roundtrip verbatim`() {
        val usageLine =
            """{"type":"usage","id":"u","parentId":"m",""" +
                """"timestamp":"2026-09-05T19:03:40.386Z","kind":"cache_warm",""" +
                """"provider":"anthropic","model":"claude","usage":{"input":1}}"""
        val decoded = assertIs<JsonlCodec.Line.Entry>(JsonlCodec.parseLine(usageLine)).entry
        val raw = assertIs<RawEntry>(decoded)
        assertEquals("u", raw.id)
        assertEquals("m", raw.parentId)
        assertEquals(1788635020386L, raw.timestamp)
        assertEquals(usageLine, JsonlCodec.encodeEntryLine(raw).trimEnd())

        // Raw retention needs only a string id and a parseable timestamp;
        // even a typeless object indexes like pi's _buildIndex.
        val typelessLine = """{"id":"x","timestamp":"2026-09-05T20:03:40.386+01:00"}"""
        val typeless = assertIs<JsonlCodec.Line.Entry>(JsonlCodec.parseLine(typelessLine)).entry
        assertIs<RawEntry>(typeless)
        assertEquals(1788635020386L, typeless.timestamp)
        assertEquals(typelessLine + "\n", JsonlCodec.encodeEntryLine(typeless))
        assertNull(JsonlCodec.parseLine("""{"type":"usage","timestamp":"2026-09-05T19:03:40Z"}"""))
        assertNull(JsonlCodec.parseLine("""{"type":"usage","id":"u","timestamp":"yesterday"}"""))
    }

    @Test
    fun `parseIso accepts ISO offset date-times at millisecond precision`() {
        assertEquals(1788635020000L, JsonlCodec.parseIso("2026-09-05T19:03:40Z"))
        assertEquals(1788635020300L, JsonlCodec.parseIso("2026-09-05T19:03:40.3Z"))
        assertEquals(1788635020123L, JsonlCodec.parseIso("2026-09-05T19:03:40.1234567Z"))
        assertEquals(1788627820000L, JsonlCodec.parseIso("2026-09-05T19:03:40+02:00"))
        assertEquals(1788662020386L, JsonlCodec.parseIso("2026-09-05T19:03:40.386-07:30"))
        assertEquals(1788634980000L, JsonlCodec.parseIso("2026-09-05T19:03Z"))
    }

    @Test
    fun `round trips Pi expanded years`() {
        val timestamps = mapOf(
            -62198755200000L to "-000001-01-01T00:00:00.000Z",
            -62167219200000L to "0000-01-01T00:00:00.000Z",
            253402300800000L to "+010000-01-01T00:00:00.000Z"
        )
        for ((millis, iso) in timestamps) {
            assertEquals(millis, JsonlCodec.parseIso(iso))
            assertEquals(iso, JsonlCodec.formatIso(millis))
        }
    }

    @Test
    fun `parseIso rejects invalid calendar values and timestamps without offsets`() {
        val invalid = listOf(
            "2026-02-30T00:00:00Z",
            "2026-13-01T00:00:00Z",
            "2026-09-05T24:00:00Z",
            "2026-09-05T24:00:00.000001Z",
            "2026-09-05T19:60:00Z",
            "2026-09-05T19:03:60Z",
            "2026-09-05T19:03:40+25:00",
            "2026-09-05",
            "2026-09-05 19:03:40Z",
            "+999999999-01-01T00:00:00Z", // Overflows epoch millis.
            "not a timestamp"
        )
        for (timestamp in invalid) {
            assertNull(JsonlCodec.parseIso(timestamp), timestamp)
        }
    }

    @Test
    fun `timestamp codec is independent of the default time zone`() {
        val original = TimeZone.getDefault()
        try {
            val utc = "2026-09-05T19:03:40.386Z"
            val offset = "2026-09-05T12:03:40.386-07:00"
            for (zone in listOf("UTC", "Asia/Tokyo", "America/Los_Angeles")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                assertEquals(1788635020386L, JsonlCodec.parseIso(utc), zone)
                assertEquals(1788635020386L, JsonlCodec.parseIso(offset), zone)
                assertEquals(utc, JsonlCodec.formatIso(1788635020386L), zone)
                assertNull(JsonlCodec.parseIso("2026-09-05T19:03:40"), zone)
            }
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun `header requires string id and the current version`() {
        assertNull(
            JsonlCodec.parseLine(
                """{"type":"session","version":3,"timestamp":"2026-09-05T19:03:40.386Z"}"""
            )
        )
        assertNull(JsonlCodec.parseLine("""{"type":"session","version":2,"id":"a"}"""))
        assertNull(JsonlCodec.parseLine("""{"type":"session","id":"a"}"""))

        // The timestamp is not part of header identity: a missing one still
        // decodes the header.
        val header = assertIs<JsonlCodec.Line.Header>(
            JsonlCodec.parseLine("""{"type":"session","version":3,"id":"a"}""")
        )
        assertEquals("a", header.header.id)
        assertNull(header.header.timestamp)
    }

    @Test
    fun `system sections roundtrip their three states`() {
        // A section entry is absent, explicitly null (removes the section on
        // replay), or a string — all three survive a roundtrip.
        val entry = MessageEntry(
            "m",
            null,
            0L,
            SystemMessage(
                content = listOf(TextContent("prompt")),
                sections = linkedMapOf("keep" to "value", "drop" to null),
                timestamp = 1L
            )
        )
        val line = JsonlCodec.encodeEntryLine(entry).trimEnd()
        assertTrue("\"sections\":{\"keep\":\"value\",\"drop\":null}" in line)
        val decoded = assertIs<SystemMessage>((roundtripEntry(entry) as MessageEntry).message)
        assertEquals(mapOf("keep" to "value", "drop" to null), decoded.sections)

        // Omit-when-null: a message without sections keeps the key off the wire.
        val plain = MessageEntry(
            "m",
            null,
            0L,
            SystemMessage(content = listOf(TextContent("prompt")), timestamp = 1L)
        )
        assertTrue("sections" !in JsonlCodec.encodeEntryLine(plain))
        assertNull(
            assertIs<SystemMessage>((roundtripEntry(plain) as MessageEntry).message).sections
        )
    }
}

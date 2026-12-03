package works.resolve.pathfinder.codingagent.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import works.resolve.pathfinder.ai.AssistantMessage
import works.resolve.pathfinder.ai.Cost
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.Usage
import works.resolve.pathfinder.ai.UserMessage
import works.resolve.pathfinder.ai.testing.FakeClock

class SessionManagerTest {

    private val clock = FakeClock()
    private val abcHeader = """{"type":"session","version":3,"id":"abc",""" +
        """"timestamp":"2025-01-01T00:00:00Z","cwd":"/tmp"}"""
    private var sessionCounter = 0
    private var entryCounter = 0

    private fun user(text: String) = UserMessage.ofText(text, clock.now().toEpochMilliseconds())

    private fun assistant(stopReason: StopReason = StopReason.STOP, text: String = "hi") =
        AssistantMessage(
            content = if (text.isEmpty()) emptyList() else listOf(TextContent(text)),
            api = "openai-completions",
            provider = "zai",
            model = "glm-4.6",
            usage = Usage(0, 0, 0, 0, 0, 0, 0, Cost(0.0, 0.0, 0.0, 0.0, 0.0)),
            stopReason = stopReason,
            timestamp = clock.now().toEpochMilliseconds()
        )

    private fun testDispatcher() = Dispatchers.Unconfined

    private suspend fun manager(dir: File): SessionManager = SessionManager.create(
        dir = dir,
        clock = clock,
        idFactory = { "sess-${sessionCounter++}" },
        ioDispatcher = testDispatcher(),
        entryIdFactory = { "e${entryCounter++}" }
    )

    private fun jsonlFiles(dir: File): List<File> =
        dir.listFiles { f: File -> f.name.endsWith(".jsonl") }!!.toList()

    @Test
    fun `new session keeps setup entries in memory`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)

        m.appendModelChange("zai", "glm-4.6")
        m.appendThinkingLevelChange("off")

        assertTrue(jsonlFiles(dir).isEmpty())
        assertEquals(2, m.getEntries().size)
        assertEquals("e1", m.getLeafId())
    }

    @Test
    fun `first user message writes the full buffered prefix exclusively`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)

        m.appendModelChange("zai", "glm-4.6")
        m.appendMessage(user("hello"))

        val file = jsonlFiles(dir).single()
        val lines = file.readText().trimEnd().split("\n")
        assertEquals(3, lines.size)
        assertIs<JsonlCodec.Line.Header>(JsonlCodec.parseLine(lines[0]))
        assertEquals(
            listOf("e0", "e1"),
            lines.drop(1).map {
                assertIs<JsonlCodec.Line.Entry>(JsonlCodec.parseLine(it)).entry.id
            }
        )
        val reopened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
        assertEquals(1, reopened.buildSessionContext().messages.size)

        // Appends after the flush are single appended lines.
        clock.advanceMillis(10)
        m.appendMessage(assistant())
        assertEquals(4, file.readText().trimEnd().split("\n").size)
    }

    @Test
    fun `create and opening a missing path defer directory creation until writing`() = runTest {
        val dir = createTempDirectory()
        val createdDir = File(dir, "create/nested")
        val openedFile = File(dir, "open/nested/exact.jsonl")
        val created = manager(createdDir)
        val opened = SessionManager.open(openedFile, clock, ioDispatcher = testDispatcher())

        for (session in listOf(created, opened)) {
            session.appendModelChange("zai", "glm-4.6")
            val file = session.getSessionFile()!!
            assertFalse(file.parentFile!!.exists())
            session.appendMessage(user("hello"))
            assertEquals(3, file.readLines().size)
        }
        assertEquals(openedFile, opened.getSessionFile())
    }

    @Test
    fun `later entries append without rewriting earlier ones`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)

        m.appendMessage(user("hello"))
        m.appendModelChange("zai", "glm-4.6")
        m.appendMessage(assistant())

        val file = jsonlFiles(dir).single()
        assertEquals(
            listOf("e0", "e1", "e2"),
            file.readText().trimEnd().split("\n").drop(1).map {
                assertIs<JsonlCodec.Line.Entry>(JsonlCodec.parseLine(it)).entry.id
            }
        )
    }

    @Test
    fun `aborted empty assistant message commits a complete resumable file`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)

        m.appendModelChange("zai", "glm-4.6")
        m.appendMessage(user("hello"))
        clock.advanceMillis(10)
        // An instant abort is a committed empty-content assistant message.
        m.appendMessage(assistant(stopReason = StopReason.ABORTED, text = ""))

        val file = jsonlFiles(dir).single()
        val reopened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
        assertEquals(m.getSessionId(), reopened.getSessionId())
        assertContentEquals(m.getEntries().map { it.id }, reopened.getEntries().map { it.id })
        assertEquals(m.getLeafId(), reopened.getLeafId())

        clock.advanceMillis(10)
        reopened.appendMessage(user("continue"))
        assertEquals(5, file.readText().trimEnd().split("\n").size)
    }

    @Test
    fun `open repairs a torn tail`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)
        m.appendMessage(user("hello"))
        m.appendMessage(assistant())
        val file = jsonlFiles(dir).single()

        // Simulate a torn final append: last line without its newline.
        val text = file.readText()
        file.writeText(text.trimEnd())

        val reopened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
        assertEquals(2, reopened.getEntries().size)
        assertTrue(file.readText().endsWith("\n"))
    }

    @Test
    fun `open adds a newline after an unterminated malformed final fragment`() = runTest {
        val file = File(createTempDirectory(), "malformed-tail.jsonl")
        val content = "$abcHeader\n{\"type\":\"message\""
        file.writeText(content)

        val opened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())

        assertEquals("abc", opened.getSessionId())
        assertTrue(opened.getEntries().isEmpty())
        assertEquals("$content\n", file.readText())
    }

    @Test
    fun `open decodes a long unicode line and repairs an unterminated final line`() = runTest {
        val file = File(createTempDirectory(), "large.jsonl")
        val text = "café🌍".repeat(150_000)
        val header = JsonlCodec.encodeHeaderLine(JsonlCodec.SessionHeader("large", 0L))
        val first = JsonlCodec.encodeEntryLine(MessageEntry("a", null, 0L, user(text)))
        val last = JsonlCodec.encodeEntryLine(MessageEntry("b", "a", 0L, user("tail")))
        file.writeText(header + first + last.removeSuffix("\n"))

        val opened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())

        assertEquals(listOf("a", "b"), opened.getBranch().map { it.id })
        val firstMessage = assertIs<UserMessage>(opened.buildSessionContext().messages.first())
        assertEquals(listOf(TextContent(text)), firstMessage.content)
        assertEquals(header + first + last, file.readText())
    }

    @Test
    fun `listing skips a large file with a non-session first entry`() = runTest {
        val dir = createTempDirectory()
        val entry = JsonlCodec.encodeEntryLine(MessageEntry("a", null, 0L, user("not a session")))
        File(dir, "zzz.jsonl").writeText(entry + "x".repeat(1024 * 1024))
        val valid = manager(dir)
        valid.appendMessage(user("list me"))

        val info = SessionManager.list(dir, ioDispatcher = testDispatcher()).single()

        assertEquals(valid.getSessionId(), info.id)
        assertEquals("list me", info.firstMessage)
    }

    @Test
    fun `open rejects non-session content and initializes empty files`() = runTest {
        val dir = createTempDirectory()
        val garbage = File(dir, "garbage.jsonl").apply { writeText("not a session\n") }
        assertFailsWith<SessionError> {
            SessionManager.open(garbage, clock, ioDispatcher = testDispatcher())
        }.let { assertEquals(SessionErrorCode.INVALID_ENTRY, it.code) }

        // A v4 header line is likewise unreadable.
        val v4 = File(dir, "v4.jsonl")
            .apply { writeText("""{"kind":"header","version":4,"id":"a","createdAt":0}""" + "\n") }
        assertFailsWith<SessionError> {
            SessionManager.open(v4, clock, ioDispatcher = testDispatcher())
        }

        val empty = File(dir, "empty.jsonl").apply { writeText("") }
        val initialized = SessionManager.open(empty, clock, ioDispatcher = testDispatcher())
        assertEquals(1, empty.readText().trimEnd().split("\n").size)
        assertTrue(initialized.getEntries().isEmpty())
    }

    @Test
    fun `branch and resetLeaf move the leaf`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)
        m.appendMessage(user("a"))
        m.appendMessage(assistant())
        val first = m.getEntries().first().id

        m.branch(first)
        assertEquals(first, m.getLeafId())
        clock.advanceMillis(10)
        m.appendMessage(user("a2"))
        assertEquals(
            listOf("a", "a2"),
            m.buildSessionContext().messages.map {
                (it as UserMessage).content.single().let { c -> (c as TextContent).text }
            }
        )

        assertFailsWith<SessionError> { m.branch("nope") }
            .let { assertEquals(SessionErrorCode.NOT_FOUND, it.code) }

        m.resetLeaf()
        assertNull(m.getLeafId())
        assertTrue(m.getBranch().isEmpty())
    }

    @Test
    fun `list derives modified from message timestamps and sorts descending`() = runTest {
        val dir = createTempDirectory()
        val older = manager(dir)
        older.appendMessage(user("old"))
        older.appendMessage(assistant())

        clock.advanceMillis(5_000)
        val newer = manager(dir)
        newer.appendMessage(user("new"))
        clock.advanceMillis(10)
        newer.appendMessage(assistant())

        val infos = SessionManager.list(dir, ioDispatcher = testDispatcher())
        assertEquals(listOf(newer.getSessionId(), older.getSessionId()), infos.map { it.id })
        val info = infos.first()
        assertEquals(2, info.messageCount)
        assertEquals("new", info.firstMessage)
        assertEquals("new hi", info.allMessagesText)
        assertEquals(newer.getEntries()[1].timestamp, info.modified)
        assertTrue(info.createdAt <= info.modified)
    }

    @Test
    fun `header-only file lists with the no-messages sentinel`() = runTest {
        val dir = createTempDirectory()
        val file = File(dir, "empty.jsonl").apply { writeText("") }
        val m = SessionManager.open(file, clock, ioDispatcher = testDispatcher())

        val info = SessionManager.list(dir, ioDispatcher = testDispatcher()).single()
        assertEquals(m.getSessionId(), info.id)
        assertEquals("(no messages)", info.firstMessage)
        assertEquals(0, info.messageCount)
        assertEquals(info.createdAt, info.modified)
    }

    @Test
    fun `appends dispatch file io to the injected dispatcher`() = runTest {
        val io = DispatcherSpy()
        val dir = createTempDirectory()
        val m = SessionManager.create(dir, clock, ioDispatcher = io, entryIdFactory = { "e0" })

        m.appendMessage(user("hello"))
        clock.advanceMillis(10)
        m.appendMessage(assistant())

        assertTrue(io.dispatched)
        assertTrue(jsonlFiles(dir).isNotEmpty())
    }

    @Test
    fun `open on a missing file stays in memory until the first user message`() = runTest {
        val dir = createTempDirectory()
        val file = File(dir, "explicit.jsonl")
        val m = SessionManager.open(file, clock, ioDispatcher = testDispatcher(), entryIdFactory = {
            "e0"
        })

        assertTrue(!file.exists())
        assertEquals(0, m.getEntries().size)

        m.appendMessage(user("hello"))

        // Written to the explicit path, header + the user entry.
        assertEquals(2, file.readText().trimEnd().split("\n").size)
        clock.advanceMillis(10)
        m.appendMessage(assistant())
        assertEquals(3, file.readText().trimEnd().split("\n").size)
        val reopened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
        assertEquals(2, reopened.getEntries().size)
    }

    @Test
    fun `open restores the flushed state and appends single lines`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)
        m.appendMessage(user("hello"))
        m.appendMessage(assistant())
        val file = jsonlFiles(dir).single()

        val reopened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
        clock.advanceMillis(10)
        reopened.appendMessage(user("more"))

        // The conversation presence was restored from the loaded entries, so
        // this append goes straight to the file instead of rewriting it
        // exclusively.
        assertEquals(4, file.readText().trimEnd().split("\n").size)
    }

    @Test
    fun `list skips malformed lines but still derives the summary`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)
        m.appendMessage(user("hello"))
        m.appendMessage(assistant())
        val file = jsonlFiles(dir).single()
        // A torn/garbage middle line is skipped like pi's parseSessionEntryLine.
        file.appendText("{not json}\n")
        file.appendText(JsonlCodec.encodeEntryLine(MessageEntry("x", null, 1L, user("tail"))))

        val info = SessionManager.list(dir, ioDispatcher = testDispatcher()).single()
        assertEquals(3, info.messageCount)
        assertEquals("hello hi tail", info.allMessagesText)
        assertEquals("hello", info.firstMessage)
    }

    @Test
    fun `a parsed non-header before a current header rejects the file without repair`() = runTest {
        val dir = createTempDirectory()
        val file = File(dir, "entry-first.jsonl")
        val header = JsonlCodec.encodeHeaderLine(JsonlCodec.SessionHeader("abc", 0L)).trimEnd()
        val nonHeaders = listOf(
            """{"type":"message","id":"1"}""",
            """{"type":"session","version":3,"id":1}""",
            "[]",
            "true",
            "\"false\""
        )
        for (first in nonHeaders) {
            file.writeText("$first\n$header")
            assertRejectedSession(file, "abc")
        }
    }

    @Test
    fun `open list and discovery skip leading blanks malformed lines and falsy JSON`() = runTest {
        val dir = createTempDirectory()
        val file = File(dir, "header.jsonl")
        val prefixes = listOf(
            "\n  \n",
            "not json\n{broken json\n1e\n",
            "null\nfalse\n-0\n\"\"\n"
        )
        for (prefix in prefixes) {
            val content = "$prefix$abcHeader"
            file.writeText(content)

            val info = SessionManager.list(dir, ioDispatcher = testDispatcher()).single()
            assertEquals("abc", info.id, prefix)
            assertEquals(1_735_689_600_000L, info.modified, prefix)
            assertEquals(file, SessionManager.findMostRecentSession(dir, testDispatcher()), prefix)

            val opened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
            assertEquals("abc", opened.getSessionId(), prefix)
            assertEquals("$content\n", file.readText())
            assertEquals(file, SessionManager.findSessionById(dir, "abc", testDispatcher()), prefix)
        }
    }

    @Test
    fun `only discovery rejects a header beyond the scan limit`() = runTest {
        val dir = createTempDirectory()
        val file = File(dir, "large-prefix.jsonl")
        val prefix = "x".repeat(1024 * 1024 + 1)
        val header = JsonlCodec.encodeHeaderLine(JsonlCodec.SessionHeader("large-prefix", 0L))
        file.writeText("$prefix\n$header")

        assertNull(SessionManager.findMostRecentSession(dir, testDispatcher()))
        assertNull(SessionManager.findSessionById(dir, "large-prefix", testDispatcher()))
        assertEquals("large-prefix", SessionManager.list(dir, testDispatcher()).single().id)
        assertEquals(
            "large-prefix",
            SessionManager.open(file, clock, ioDispatcher = testDispatcher()).getSessionId()
        )
    }

    @Test
    fun `a lone carriage return does not split lines`() = runTest {
        val dir = createTempDirectory()
        val header =
            JsonlCodec.encodeHeaderLine(JsonlCodec.SessionHeader("cr-1", 0L)).trimEnd()
        val userLine =
            JsonlCodec.encodeEntryLine(MessageEntry("a", null, 1L, user("x"))).trimEnd()
        val assistantLine =
            JsonlCodec.encodeEntryLine(MessageEntry("b", "a", 2L, assistant())).trimEnd()

        // \r alone is not a line break: the joined pair is one unparsable
        // line, skipped whole, exactly like pi's \n-only split.
        val cr = File(dir, "cr.jsonl")
        cr.writeText(header + "\n" + userLine + "\r" + assistantLine + "\n")
        val opened = SessionManager.open(cr, clock, ioDispatcher = testDispatcher())
        assertTrue(opened.getEntries().isEmpty())
        assertNull(opened.getLeafId())

        // \r\n line endings parse: the trailing \r is JSON whitespace.
        val crlf = File(dir, "crlf.jsonl")
        crlf.writeText(header + "\r\n" + userLine + "\r\n")
        assertEquals(
            listOf("a"),
            SessionManager.open(crlf, clock, ioDispatcher = testDispatcher())
                .getEntries().map { it.id }
        )
    }

    @Test
    fun `list falls back to the entry timestamp when a message lacks its own`() = runTest {
        val dir = createTempDirectory()
        val file = File(dir, "notime.jsonl")
        file.writeText(
            """{"type":"session","version":3,"id":"s",""" +
                """"timestamp":"2026-09-05T19:03:40.000Z"}""" + "\n" +
                """{"type":"message","id":"m1","parentId":null,""" +
                """"timestamp":"2026-09-05T19:03:42.000Z",""" +
                """"message":{"role":"user",""" +
                """"content":[{"type":"text","text":"hi"}]}}""" + "\n"
        )

        val info = SessionManager.list(dir, ioDispatcher = testDispatcher()).single()

        assertEquals(1, info.messageCount)
        assertEquals("hi", info.firstMessage)
        assertEquals(1788635022000L, info.modified)
    }

    @Test
    fun `failed append keeps memory in line with the file`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)
        m.appendMessage(user("hello"))
        val file = jsonlFiles(dir).single()
        val written = file.readText()
        val userEntryId = m.getLeafId()
        assertTrue(file.delete())
        assertTrue(file.mkdir())

        assertFailsWith<SessionError> {
            m.appendMessage(assistant())
        }.let { assertEquals(SessionErrorCode.STORAGE, it.code) }
        assertEquals(userEntryId, m.getLeafId())
        assertEquals(listOf("e0"), m.getEntries().map { it.id })

        assertTrue(file.delete())
        file.writeText(written)
        clock.advanceMillis(10)
        m.appendMessage(assistant())
        assertEquals(userEntryId, m.getLeafEntry()!!.parentId)

        val reopened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
        assertContentEquals(m.getEntries().map { it.id }, reopened.getEntries().map { it.id })
    }

    @Test
    fun `a failed first write leaves no entry or conversation`() = runTest {
        val dir = createTempDirectory()
        val m = manager(dir)
        val file = m.getSessionFile()!!
        assertTrue(file.mkdirs())

        assertFailsWith<SessionError> {
            m.appendMessage(user("hello"))
        }.let { assertEquals(SessionErrorCode.STORAGE, it.code) }
        assertNull(m.getLeafId())
        assertTrue(m.getEntries().isEmpty())

        assertTrue(file.delete())
        m.appendMessage(user("hello"))
        assertEquals(2, file.readText().trimEnd().split("\n").size)
    }

    @Test
    fun `a known-type entry failing typed decode is retained raw and chains`() = runTest {
        val dir = createTempDirectory()
        val header = JsonlCodec.encodeHeaderLine(JsonlCodec.SessionHeader("sess", 0L))
        val rawLine =
            """{"type":"message","id":"m0","parentId":null,"timestamp":"2026-09-05T19:03:40.000Z","message":{"role":"user","content":42}}"""
        val file = File(dir, "raw.jsonl").apply { writeText(header + rawLine + "\n") }

        val m = SessionManager.open(
            file,
            clock,
            ioDispatcher = testDispatcher(),
            entryIdFactory = { "e0" }
        )
        val raw = assertIs<RawEntry>(m.getEntry("m0"))
        assertEquals("m0", raw.id)

        m.appendMessage(user("after"))
        val appended = assertIs<MessageEntry>(m.getLeafEntry())
        assertEquals("m0", appended.parentId)
        assertTrue(file.readText().contains(rawLine))

        val reopened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
        assertEquals("m0", reopened.getEntry(appended.id)!!.parentId)
    }

    @Test
    fun `a later current header cannot replace the first unsupported header`() = runTest {
        val file = File(createTempDirectory(), "versions.jsonl")
        val current = JsonlCodec.encodeHeaderLine(JsonlCodec.SessionHeader("s", 0L)).trimEnd()
        val unsupported = listOf(
            """{"type":"session","version":1,"id":"s"}""",
            """{"type":"session","version":2,"id":"s"}""",
            """{"type":"session","version":4,"id":"s"}""",
            """{"type":"session","version":"3","id":"s"}""",
            """{"type":"session","id":"s"}"""
        )
        for (header in unsupported) {
            file.writeText("$header\n$current")
            assertRejectedSession(file, "s")
        }
    }

    private suspend fun assertRejectedSession(file: File, id: String) {
        val content = file.readText()
        val dir = file.parentFile!!
        val error = assertFailsWith<SessionError>(content) {
            SessionManager.open(file, clock, ioDispatcher = testDispatcher())
        }
        assertEquals(SessionErrorCode.INVALID_ENTRY, error.code, content)
        assertTrue(SessionManager.list(dir, testDispatcher()).isEmpty(), content)
        assertNull(SessionManager.findMostRecentSession(dir, testDispatcher()), content)
        assertNull(SessionManager.findSessionById(dir, id, testDispatcher()), content)
        assertEquals(content, file.readText())
    }

    @Test
    fun `a missing or junk header timestamp falls back to the file mtime`() = runTest {
        val dir = createTempDirectory()
        val headers = listOf(
            """{"type":"session","version":3,"id":"s","timestamp":"not-a-date"}""",
            """{"type":"session","version":3,"id":"s"}"""
        )
        for ((index, header) in headers.withIndex()) {
            val sessionDir = File(dir, "s$index").apply { mkdirs() }
            val file = File(sessionDir, "session.jsonl").apply { writeText(header + "\n") }
            assertTrue(file.setLastModified(1_500_000_000_000L))
            val mtime = file.lastModified()

            val opened = SessionManager.open(file, clock, ioDispatcher = testDispatcher())
            assertEquals("s", opened.getSessionId())

            val info = SessionManager.list(sessionDir, ioDispatcher = testDispatcher()).single()
            assertEquals(mtime, info.modified)
            assertEquals(mtime, info.createdAt)
        }
    }

    private class DispatcherSpy : kotlinx.coroutines.CoroutineDispatcher() {
        var dispatched = false
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            dispatched = true
            block.run()
        }
    }

    private fun createTempDirectory(): File =
        kotlin.io.path.createTempDirectory("session-manager-test").toFile()
}

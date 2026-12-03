package works.resolve.pathfinder.ai.transport

/** Frames UTF-8 text incrementally, including the last event if EOF arrives without a blank line. */
internal class SseDecoder(private val emit: suspend (SseEvent) -> Unit) {
    private var startOfStream = true
    private var skipLeadingLf = false
    private val pendingLine = StringBuilder()
    private var name: String? = null
    private val data = mutableListOf<String>()
    private val raw = mutableListOf<String>()

    suspend fun push(chars: CharArray, count: Int) {
        for (index in 0 until count) {
            val char = chars[index]
            if (startOfStream) {
                startOfStream = false
                if (char == '\uFEFF') continue
            }
            if (skipLeadingLf) {
                skipLeadingLf = false
                if (char == '\n') continue
            }
            if (char == '\r' || char == '\n') {
                decodeLine()
                skipLeadingLf = char == '\r'
            } else {
                pendingLine.append(char)
            }
        }
    }

    suspend fun end() {
        if (pendingLine.isNotEmpty()) decodeLine()
        flush()
    }

    private suspend fun decodeLine() {
        if (pendingLine.isEmpty()) {
            flush()
            return
        }
        val line = pendingLine.toString()
        pendingLine.clear()
        raw.add(line)
        if (line.startsWith(':')) return
        val field = line.substringBefore(':')
        val value = line.substringAfter(':', "").removePrefix(" ")
        when (field) {
            "event" -> name = value
            "data" -> data.add(value)
        }
    }

    private suspend fun flush() {
        if (!name.isNullOrEmpty() || data.isNotEmpty()) {
            emit(SseEvent(data.joinToString("\n"), name, raw.toList()))
        }
        name = null
        data.clear()
        raw.clear()
    }
}

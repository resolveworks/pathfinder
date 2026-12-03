package works.resolve.pathfinder.ai.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.pathfinder.ai.ThinkingContent
import works.resolve.pathfinder.ai.ToolCall
import works.resolve.pathfinder.ai.utils.lenientJson
import works.resolve.pathfinder.ai.utils.strictDouble
import works.resolve.pathfinder.ai.utils.string
import works.resolve.pathfinder.ai.utils.trimJsWhitespace

internal val OPENAI_COMPLETIONS_REASONING_FIELDS =
    listOf("reasoning_content", "reasoning", "reasoning_text")

// The three thinkingSignature shapes are persisted: a field name, a details array,
// or a Copilot object with an optional reasoning field alongside the opaque value.
internal sealed interface CompletionsThinkingSignature {
    class Field(val field: String) : CompletionsThinkingSignature
    class Details(val details: JsonArray) : CompletionsThinkingSignature
    class Opaque(val field: String?, val opaque: String) : CompletionsThinkingSignature
}

internal fun encodeThinkingSignature(signature: CompletionsThinkingSignature): String =
    when (signature) {
        is CompletionsThinkingSignature.Field -> signature.field

        is CompletionsThinkingSignature.Details -> signature.details.toString()

        is CompletionsThinkingSignature.Opaque -> buildJsonObject {
            signature.field?.let { put("field", it) }
            put("reasoning_opaque", signature.opaque)
        }.toString()
    }

internal fun decodeThinkingSignature(signature: String?): CompletionsThinkingSignature? =
    when (signature?.firstOrNull()) {
        '[' -> (parseJson(signature) as? JsonArray)
            ?.takeIf {
                it.isNotEmpty() &&
                    it.all { detail -> detail is JsonObject && isReasoningDetail(detail) }
            }
            ?.let { CompletionsThinkingSignature.Details(it) }

        '{' -> (parseJson(signature) as? JsonObject)?.let { obj ->
            val opaque = obj.string("reasoning_opaque")?.takeIf { it.isNotEmpty() }
            val field = obj.string("field")
            if (opaque != null &&
                ("field" !in obj || field in OPENAI_COMPLETIONS_REASONING_FIELDS)
            ) {
                CompletionsThinkingSignature.Opaque(field, opaque)
            } else {
                null
            }
        }

        else -> signature?.takeIf { it in OPENAI_COMPLETIONS_REASONING_FIELDS }
            ?.let { CompletionsThinkingSignature.Field(it) }
    }

private fun parseJson(text: String): JsonElement? = try {
    lenientJson.parseToJsonElement(text)
} catch (_: IllegalArgumentException) {
    null
}

private fun hasValidCommonReasoningDetailFields(detail: JsonObject): Boolean =
    ("id" !in detail || detail["id"] is JsonNull || detail.string("id") != null) &&
        ("format" !in detail || detail.string("format") != null) &&
        ("index" !in detail || detail.strictDouble("index") != null)

private fun isReasoningDetail(detail: JsonObject): Boolean =
    hasValidCommonReasoningDetailFields(detail) && when (detail.string("type")) {
        "reasoning.summary" -> detail.string("summary") != null

        "reasoning.encrypted" -> detail.string("data") != null

        "reasoning.text" -> detail.string("text") != null &&
            (
                "signature" !in detail || detail["signature"] is JsonNull ||
                    detail.string("signature") != null
                )

        else -> false
    }

internal fun parseOpenAiReasoningDetail(raw: JsonElement): JsonObject? {
    val detail = raw as? JsonObject ?: return null
    if (isReasoningDetail(detail)) return detail
    // A provider can send the signature in a later delta without repeating the text.
    return if (detail.string("type") == "reasoning.text" &&
        ("text" !in detail || detail["text"] is JsonNull) &&
        !detail.string("signature").isNullOrEmpty() &&
        hasValidCommonReasoningDetailFields(detail)
    ) {
        JsonObject(detail + ("text" to JsonPrimitive("")))
    } else {
        null
    }
}

internal fun appendOpenAiReasoningDetail(details: MutableList<JsonObject>, detail: JsonObject) {
    val lastDetail = details.lastOrNull()
    val type = detail.string("type")
    val textField = when (type) {
        "reasoning.text" -> "text"
        "reasoning.summary" -> "summary"
        else -> null
    }
    val index = detail.strictDouble("index")
    val lastIndex = lastDetail.strictDouble("index")
    if (lastDetail == null || textField == null || lastDetail.string("type") != type ||
        (index != null && lastIndex != null && index != lastIndex)
    ) {
        details.add(detail)
        return
    }

    val merged = lastDetail.toMutableMap()
    merged[textField] = JsonPrimitive(lastDetail.string(textField)!! + detail.string(textField)!!)
    if (type == "reasoning.text" && lastDetail.string("signature").isNullOrEmpty() &&
        !detail.string("signature").isNullOrEmpty()
    ) {
        merged["signature"] = detail.getValue("signature")
    }
    // Missing common metadata can arrive on a later delta. Preserve explicit null
    // from that delta, but omit a field if the later delta did not supply it.
    for (field in listOf("id", "format", "index")) {
        val missing = lastDetail[field] == null || lastDetail[field] is JsonNull ||
            (field == "format" && lastDetail.string(field).isNullOrEmpty())
        if (missing) detail[field]?.let { merged[field] = it } ?: merged.remove(field)
    }
    details[details.lastIndex] = JsonObject(merged)
}

private fun decodeLegacyToolCallReasoningDetail(signature: String?): JsonObject? {
    if (signature?.startsWith('{') != true) return null
    val parsed = parseJson(signature) as? JsonObject ?: return null
    return parsed.takeIf {
        it.string("type") == "reasoning.encrypted" &&
            !it.string("id").isNullOrEmpty() && !it.string("data").isNullOrEmpty() &&
            isReasoningDetail(it)
    }
}

internal fun resolveReasoningReplay(
    thinkingBlocks: List<ThinkingContent>,
    toolCalls: List<ToolCall>
): CompletionsThinkingSignature? {
    val signatures = thinkingBlocks.map { decodeThinkingSignature(it.thinkingSignature) }
    signatures.firstOrNull { it is CompletionsThinkingSignature.Details }?.let { return it }
    val legacy = toolCalls.mapNotNull { decodeLegacyToolCallReasoningDetail(it.thoughtSignature) }
    if (legacy.isNotEmpty()) return CompletionsThinkingSignature.Details(JsonArray(legacy))
    signatures.lastOrNull { it is CompletionsThinkingSignature.Opaque }?.let { return it }
    val firstWithText = thinkingBlocks.indexOfFirst { trimJsWhitespace(it.thinking).isNotEmpty() }
    return signatures.getOrNull(firstWithText) as? CompletionsThinkingSignature.Field
}

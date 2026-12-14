package works.resolve.pathfinder.ui.chat

import android.graphics.ImageDecoder
import android.icu.number.Notation
import android.icu.number.NumberFormatter
import android.icu.number.Precision
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.model.State
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import works.resolve.pathfinder.R
import works.resolve.pathfinder.ai.ImageContent
import works.resolve.pathfinder.ai.StopReason
import works.resolve.pathfinder.ai.TextContent
import works.resolve.pathfinder.ai.ToolResultMessage
import works.resolve.pathfinder.ai.utils.arr
import works.resolve.pathfinder.ai.utils.int
import works.resolve.pathfinder.ai.utils.string
import works.resolve.pathfinder.ai.utils.truthyString
import works.resolve.pathfinder.tools.webfetch.TextFormat
import works.resolve.pathfinder.tools.webfetch.WebFetchTool
import works.resolve.pathfinder.tools.websearch.WebSearchTool
import works.resolve.pathfinder.ui.openInCustomTab

internal fun ChatUiState.toolRow(key: ToolResultNavKey): TranscriptRow.Tool? =
    messages.firstOrNull { it.id == key.rowId } as? TranscriptRow.Tool

private val TranscriptRow.Tool.source
    get() = (result?.details as? JsonObject).string("url")?.toHttpUrlOrNull()

internal val TranscriptRow.Tool.readerTitle: String
    get() = source?.host ?: headline

internal val TranscriptRow.Tool.headline: String
    get() = when (call.name) {
        WebSearchTool.NAME -> call.arguments.truthyString("query")
        WebFetchTool.NAME -> call.arguments.truthyString("url")?.substringAfter("://")
        else -> null
    } ?: call.name

@Composable
internal fun ToolCallChip(row: TranscriptRow.Tool, onOpenTool: (String) -> Unit) {
    val failure = when {
        row.assistantFailure == StopReason.ABORTED -> R.string.tool_status_interrupted

        row.assistantFailure == StopReason.ERROR || row.result?.isError == true ->
            R.string.tool_status_failed

        else -> null
    }
    AssistChip(
        onClick = { onOpenTool(row.id) },
        enabled = row.result != null,
        leadingIcon = {
            val size = Modifier.size(AssistChipDefaults.IconSize)
            if (row.call.name == WebSearchTool.NAME) {
                Icon(Icons.Default.Search, stringResource(R.string.tool_search), size)
            } else {
                Icon(
                    painterResource(R.drawable.ic_language),
                    stringResource(R.string.tool_fetch),
                    size
                )
            }
        },
        label = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    row.headline,
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val summary =
                    failure?.let { stringResource(it) } ?: row.result?.let { toolSummary(it) }
                if (summary != null) {
                    Text(
                        " · $summary",
                        color = if (failure == null) {
                            Color.Unspecified
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        trailingIcon = if (row.running) {
            {
                CircularProgressIndicator(
                    Modifier.size(AssistChipDefaults.IconSize),
                    strokeWidth = 2.dp
                )
            }
        } else {
            null
        }
    )
}

@Composable
private fun toolSummary(result: ToolResultMessage): String {
    val details = result.details as? JsonObject
    val count = details.arr("results")?.size
    val chars = details.int("charCount")
    return when {
        count == 0 -> stringResource(R.string.tool_no_results)

        count != null -> pluralStringResource(R.plurals.tool_summary_results, count, count)

        result.content.any { it is ImageContent } -> stringResource(R.string.tool_image)

        chars == 0 -> stringResource(R.string.tool_no_content)

        chars != null -> {
            val locale = LocalConfiguration.current.locales[0]
            val compact = remember(chars, locale) {
                NumberFormatter.withLocale(locale).notation(Notation.compactShort())
                    .precision(Precision.maxFraction(1)).format(chars).toString()
            }
            pluralStringResource(R.plurals.tool_summary_chars, chars, compact)
        }

        else -> stringResource(R.string.tool_unavailable)
    }
}

@Composable
internal fun OpenSourceAction(row: TranscriptRow.Tool) {
    val source = row.source ?: return
    val context = LocalContext.current
    IconButton(onClick = { context.openInCustomTab(source.toString()) }) {
        Icon(painterResource(R.drawable.ic_open_in_new), stringResource(R.string.tool_open_source))
    }
}

@Composable
internal fun ToolResultScreen(row: TranscriptRow.Tool?) {
    val result = row?.result
    val details = result?.details as? JsonObject
    val results = details.arr("results")
    val image = result?.content?.firstNotNullOfOrNull { it as? ImageContent }
    val context = LocalContext.current
    val links = remember(context) {
        object : UriHandler {
            override fun openUri(uri: String) {
                uri.toHttpUrlOrNull()?.let { context.openInCustomTab(it.toString()) }
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides links) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                when {
                    result == null -> Text(stringResource(R.string.tool_unavailable))

                    result.isError -> Text(
                        result.content.textContent(),
                        color = MaterialTheme.colorScheme.error
                    )

                    results != null -> SearchResults(results)

                    image != null -> FetchedImage(image, row.readerTitle)

                    details.int("charCount") == 0 -> Text(stringResource(R.string.tool_no_content))

                    else -> FetchedDocument(result)
                }
            }
        }
    }
}

@Composable
private fun SearchResults(results: JsonArray) {
    val links = LocalUriHandler.current
    if (results.isEmpty()) Text(stringResource(R.string.tool_no_results))
    for (item in results) {
        val hit = item as? JsonObject ?: continue
        val url = hit.string("url") ?: continue
        val source = url.toHttpUrlOrNull()
        Column(
            Modifier.fillMaxWidth().clickable(enabled = source != null) { links.openUri(url) }
        ) {
            Text(hit.string("title") ?: url, style = MaterialTheme.typography.titleMedium)
            Text(
                source?.host ?: url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            hit.string("snippet")?.let { Text(it) }
        }
    }
}

@Composable
private fun FetchedDocument(result: ToolResultMessage) {
    val details = result.details as? JsonObject
    val body = remember(result) { result.fetchedBody() }
    if (body == null) {
        Text(stringResource(R.string.tool_unavailable))
        return
    }
    details.truthyString("title")?.let {
        Text(it, style = MaterialTheme.typography.titleLarge)
    }
    when (details.string("format")) {
        TextFormat.MARKDOWN.name -> FetchedMarkdown(body)

        TextFormat.PREFORMATTED.name -> Text(
            body,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium
        )

        else -> Text(body)
    }
}

internal fun ToolResultMessage.fetchedBody(): String? {
    val start = (details as? JsonObject).int("bodyStart") ?: return null
    val text = (content.firstOrNull() as? TextContent)?.text ?: return null
    return if (start in 0..text.length) text.substring(start) else null
}

@Composable
private fun FetchedMarkdown(body: String) {
    val state by produceState<State?>(null, body) {
        value = withContext(Dispatchers.Default) { parseTranscriptMarkdown(body) }
    }
    state?.let { TranscriptMarkdown(it) } ?: CircularProgressIndicator()
}

@Composable
private fun FetchedImage(image: ImageContent, description: String) {
    val decoded by produceState<Result<ImageBitmap>?>(null, image) {
        value = withContext(Dispatchers.Default) {
            try {
                val bytes = Base64.getDecoder().decode(image.data)
                val source = ImageDecoder.createSource(bytes)
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    // A small compressed file can still expand to a very large bitmap.
                    val longest = maxOf(info.size.width, info.size.height)
                    decoder.setTargetSampleSize((longest - 1) / 2048 + 1)
                }
                Result.success(bitmap.asImageBitmap())
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: IllegalArgumentException) {
                Result.failure(e)
            }
        }
    }
    decoded?.fold(
        onSuccess = { Image(it, description, Modifier.fillMaxWidth()) },
        onFailure = {
            Text(stringResource(R.string.tool_image_error), color = MaterialTheme.colorScheme.error)
        }
    ) ?: CircularProgressIndicator()
}

package works.resolve.pathfinder.codingagent.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import works.resolve.pathfinder.agent.QueueMode
import works.resolve.pathfinder.agent.queueModeFromWire
import works.resolve.pathfinder.ai.Model
import works.resolve.pathfinder.ai.ModelThinkingLevel
import works.resolve.pathfinder.ai.modelThinkingLevelFromWire
import works.resolve.pathfinder.ai.utils.DEFAULT_MAX_AGENT_RETRY_DELAY_MS
import works.resolve.pathfinder.ai.utils.MAX_SAFE_INTEGER
import works.resolve.pathfinder.ai.utils.boolean
import works.resolve.pathfinder.ai.utils.int
import works.resolve.pathfinder.ai.utils.long
import works.resolve.pathfinder.ai.utils.obj
import works.resolve.pathfinder.ai.utils.str
import works.resolve.pathfinder.ai.utils.strOrNull
import works.resolve.pathfinder.ai.utils.strictDoubleOrNull
import works.resolve.pathfinder.codingagent.core.compaction.CompactionSettings as ResolvedCompactionSettings
import works.resolve.pathfinder.codingagent.core.compaction.DEFAULT_COMPACTION_SETTINGS
import works.resolve.pathfinder.codingagent.core.utils.stripBom

/**
 * Divergences from pi's `Settings`: one global scope only (no project scope,
 * trust, or migration of legacy fields), and just the fields pathfinder uses.
 * Fields pi owns that this type doesn't model stay untouched in storage.
 *
 * Thinking levels and queue modes are typed, so an unknown stored value reads
 * as absent from the typed getters where pi returns the raw string; because only modified
 * fields (and, for `modelThinkingLevels`, only modified entries) are ever
 * persisted, unknown stored values still round-trip until explicitly
 * overwritten. `retry` is held resolved (absent stored keys default at read,
 * like pi); per-key persistence keeps the stored optionals untouched.
 */
data class Settings(
    val defaultProvider: String? = null,
    val defaultModel: String? = null,
    val defaultThinkingLevel: ModelThinkingLevel? = null,
    /** Per-model thinking overrides keyed by "provider/modelId". */
    val modelThinkingLevels: Map<String, ModelThinkingLevel>? = null,
    val enabledModels: List<String>? = null,
    val compaction: CompactionSettings? = null,
    val branchSummary: BranchSummarySettings? = null,
    val retry: RetrySettings? = null,
    val steeringMode: QueueMode? = null,
    val followUpMode: QueueMode? = null
)

/** pi's CompactionModelOverride: per-model token budgets keyed by "provider/modelId". */
data class CompactionModelOverride(
    val reserveTokens: Long? = null,
    val keepRecentTokens: Long? = null
)

/** Keep raw budgets so an invalid value fails only when its matching field is read. */
@ConsistentCopyVisibility
data class CompactionSettings internal constructor(internal val values: JsonObject) {
    constructor(
        enabled: Boolean? = null,
        reserveTokens: Long? = null,
        keepRecentTokens: Long? = null,
        modelOverrides: Map<String, CompactionModelOverride>? = null
    ) : this(
        buildJsonObject {
            enabled?.let { put("enabled", it) }
            reserveTokens?.let { put("reserveTokens", it) }
            keepRecentTokens?.let { put("keepRecentTokens", it) }
            modelOverrides?.let { overrides ->
                put(
                    "modelOverrides",
                    JsonObject(
                        overrides.mapValues { (_, override) ->
                            buildJsonObject {
                                override.reserveTokens?.let { put("reserveTokens", it) }
                                override.keepRecentTokens?.let { put("keepRecentTokens", it) }
                            }
                        }
                    )
                )
            }
        }
    )
}

/** pi's `BranchSummarySettings`: the raw optional stored shape. */
data class BranchSummarySettings(val reserveTokens: Long? = null, val skipPrompt: Boolean? = null)

/** pi's `getBranchSummarySettings` return shape: budgets with defaults applied. */
data class ResolvedBranchSummarySettings(val reserveTokens: Long, val skipPrompt: Boolean)

/**
 * Atomic read-modify-write access to persisted settings content.
 *
 * [withLock] reads the current raw content (null when nothing is stored),
 * applies [transform], and writes the returned content back only when it is
 * non-null. The whole operation is serialized, so a transform always observes
 * and replaces the latest stored value. Divergence from pi's synchronous
 * `SettingsStorage`: locking is suspendable instead of a blocking file lock;
 * cancellation propagates unchanged.
 */
interface SettingsStorage {
    suspend fun withLock(transform: (current: String?) -> String?)
}

class InMemorySettingsStorage(private var content: String? = null) : SettingsStorage {
    private val mutex = Mutex()

    override suspend fun withLock(transform: (String?) -> String?) = mutex.withLock {
        val next = transform(content)
        if (next != null) {
            content = next
        }
    }
}

private val prettyJson = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
}

private fun encodeSettings(settings: Settings): JsonObject = JsonObject(
    buildMap {
        settings.defaultProvider?.let { put("defaultProvider", JsonPrimitive(it)) }
        settings.defaultModel?.let { put("defaultModel", JsonPrimitive(it)) }
        settings.defaultThinkingLevel?.let { put("defaultThinkingLevel", JsonPrimitive(it.wire)) }
        settings.modelThinkingLevels?.let { levels ->
            put(
                "modelThinkingLevels",
                JsonObject(
                    levels.mapValues { (_, level) ->
                        JsonPrimitive(level.wire)
                    }
                )
            )
        }
        settings.enabledModels?.let { put("enabledModels", JsonArray(it.map(::JsonPrimitive))) }
        settings.compaction?.let { put("compaction", it.values) }
        settings.branchSummary?.let { put("branchSummary", encodeBranchSummary(it)) }
        settings.retry?.let { put("retry", encodeRetry(it)) }
        settings.steeringMode?.let { put("steeringMode", JsonPrimitive(it.wire)) }
        settings.followUpMode?.let { put("followUpMode", JsonPrimitive(it.wire)) }
    }
)

/** The stored shape of one top-level field; null when the field is absent. */
private fun encodeField(settings: Settings, field: String): JsonElement? = when (field) {
    "defaultProvider" -> settings.defaultProvider?.let(::JsonPrimitive)

    "defaultModel" -> settings.defaultModel?.let(::JsonPrimitive)

    "defaultThinkingLevel" -> settings.defaultThinkingLevel?.let { JsonPrimitive(it.wire) }

    "modelThinkingLevels" -> settings.modelThinkingLevels?.let { levels ->
        JsonObject(levels.mapValues { (_, level) -> JsonPrimitive(level.wire) })
    }

    "enabledModels" -> settings.enabledModels?.let { JsonArray(it.map(::JsonPrimitive)) }

    "compaction" -> settings.compaction?.values

    "branchSummary" -> settings.branchSummary?.let(::encodeBranchSummary)

    "retry" -> settings.retry?.let(::encodeRetry)

    "steeringMode" -> settings.steeringMode?.let { JsonPrimitive(it.wire) }

    "followUpMode" -> settings.followUpMode?.let { JsonPrimitive(it.wire) }

    else -> throw IllegalStateException("Unknown settings field: $field")
}

private fun encodeBranchSummary(branchSummary: BranchSummarySettings): JsonObject = JsonObject(
    buildMap {
        branchSummary.reserveTokens?.let { put("reserveTokens", JsonPrimitive(it)) }
        branchSummary.skipPrompt?.let { put("skipPrompt", JsonPrimitive(it)) }
    }
)

private fun encodeRetry(retry: RetrySettings): JsonObject = JsonObject(
    mapOf(
        "enabled" to JsonPrimitive(retry.enabled),
        "maxRetries" to JsonPrimitive(retry.maxRetries),
        "baseDelayMs" to JsonPrimitive(retry.baseDelayMs),
        "maxAgentDelayMs" to JsonPrimitive(retry.maxAgentDelayMs)
    )
)

/**
 * Tolerant decode: unknown fields and non-object roots yield defaults, and
 * thinking-level or queue-mode values that don't map to a known value read as
 * absent (the stored strings survive saves). Retry is decoded resolved;
 * per-key persistence keeps the stored optionals untouched.
 */
private fun decodeSettings(content: String): Settings {
    val obj = Json.parseToJsonElement(stripBom(content)) as? JsonObject ?: return Settings()
    return Settings(
        defaultProvider = obj.str("defaultProvider"),
        defaultModel = obj.str("defaultModel"),
        defaultThinkingLevel = obj.str("defaultThinkingLevel")?.let(::modelThinkingLevelFromWire),
        modelThinkingLevels = (obj["modelThinkingLevels"] as? JsonObject)?.let(
            ::decodeModelThinkingLevels
        ),
        enabledModels = (obj["enabledModels"] as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.content
        },
        compaction = obj.obj("compaction")?.let(::CompactionSettings),
        branchSummary = (obj["branchSummary"] as? JsonObject)?.let(::decodeBranchSummary),
        retry = (obj["retry"] as? JsonObject)?.let(::decodeRetry),
        steeringMode = obj.str("steeringMode")?.let(::queueModeFromWire),
        followUpMode = obj.str("followUpMode")?.let(::queueModeFromWire)
    )
}

private fun decodeModelThinkingLevels(obj: JsonObject): Map<String, ModelThinkingLevel> = buildMap {
    for ((key, value) in obj) {
        (value as? JsonPrimitive)?.content?.let(::modelThinkingLevelFromWire)?.let { put(key, it) }
    }
}

private fun decodeBranchSummary(obj: JsonObject) = BranchSummarySettings(
    reserveTokens = obj.long("reserveTokens"),
    skipPrompt = obj.boolean("skipPrompt")
)

private fun decodeRetry(obj: JsonObject) = RetrySettings(
    enabled = obj.boolean("enabled") ?: true,
    maxRetries = obj.int("maxRetries") ?: 3,
    baseDelayMs = obj.long("baseDelayMs") ?: 2000,
    maxAgentDelayMs = obj.long("maxAgentDelayMs") ?: DEFAULT_MAX_AGENT_RETRY_DELAY_MS
)

private fun JsonElement?.compactionTokenValue(setting: String): Long? {
    if (this == null) return null
    val number = strictDoubleOrNull()
    if (number == null || number !in 0.0..MAX_SAFE_INTEGER.toDouble() ||
        number % 1.0 != 0.0
    ) {
        throw IllegalStateException(
            "Invalid $setting setting: ${strOrNull() ?: this}. Expected a non-negative safe integer."
        )
    }
    return number.toLong()
}

/**
 * pi's `SettingsManager`, reduced to a single global scope. Divergences:
 * suspendable setters apply each mutation and its storage write atomically
 * under one mutex (pi mutates in memory synchronously and queues the write;
 * its `reload` drains that queue first, which the mutex provides here), and
 * only fields modified during the session are merged into stored content —
 * for nested objects and `modelThinkingLevels`, only the individually
 * modified entries — so externally stored fields, entries, and unknown keys
 * survive saves. Persisted JSON shapes match pi's: absent optionals are
 * omitted, never materialized.
 */
class SettingsManager private constructor(
    private val storage: SettingsStorage,
    initialSettings: Settings,
    initialError: Throwable?
) {
    private var settings = initialSettings
    private var loadError = initialError
    private val errors = mutableListOf<Throwable>().apply { initialError?.let(::add) }
    private val mutex = Mutex()
    private val modifiedFields = mutableSetOf<String>()
    private val modifiedNestedFields = mutableMapOf<String, MutableSet<String>>()
    private val removedNestedFields = mutableMapOf<String, MutableSet<String>>()

    companion object {
        suspend fun fromStorage(storage: SettingsStorage): SettingsManager {
            val (loaded, error) = tryLoad(storage)
            return SettingsManager(storage, loaded, error)
        }

        suspend fun inMemory(settings: Settings = Settings()): SettingsManager {
            val storage = InMemorySettingsStorage()
            storage.withLock { encodeSettings(settings).toString() }
            return fromStorage(storage)
        }

        private suspend fun tryLoad(storage: SettingsStorage): Pair<Settings, Throwable?> {
            // pi's loadFromStorage treats empty content like nothing stored.
            val content = readContent(storage)
            if (content == null || content.isEmpty()) {
                return Settings() to null
            }
            return try {
                decodeSettings(content) to null
            } catch (e: Exception) {
                Settings() to e
            }
        }

        private suspend fun readContent(storage: SettingsStorage): String? {
            var content: String? = null
            storage.withLock { current ->
                content = current
                null
            }
            return content
        }
    }

    suspend fun reload() {
        mutex.withLock {
            val (loaded, error) = tryLoad(storage)
            if (error == null) {
                settings = loaded
                loadError = null
            } else {
                loadError = error
                errors.add(error)
            }
            modifiedFields.clear()
            modifiedNestedFields.clear()
            removedNestedFields.clear()
        }
    }

    fun drainErrors(): List<Throwable> {
        val drained = errors.toList()
        errors.clear()
        return drained
    }

    fun getSettings(): Settings = settings

    fun getDefaultProvider(): String? = settings.defaultProvider

    fun getDefaultModel(): String? = settings.defaultModel

    suspend fun setDefaultProvider(provider: String) {
        mutateFields("defaultProvider") { it.copy(defaultProvider = provider) }
    }

    suspend fun setDefaultModel(modelId: String) {
        mutateFields("defaultModel") { it.copy(defaultModel = modelId) }
    }

    /** Atomic: provider and model are persisted in a single read-modify-write. */
    suspend fun setDefaultModelAndProvider(provider: String, modelId: String) {
        mutateFields("defaultProvider", "defaultModel") {
            it.copy(defaultProvider = provider, defaultModel = modelId)
        }
    }

    fun getDefaultThinkingLevel(): ModelThinkingLevel? = settings.defaultThinkingLevel

    suspend fun setDefaultThinkingLevel(level: ModelThinkingLevel) {
        mutateFields("defaultThinkingLevel") { it.copy(defaultThinkingLevel = level) }
    }

    fun getModelThinkingLevel(provider: String, modelId: String): ModelThinkingLevel? =
        settings.modelThinkingLevels?.get("$provider/$modelId")

    fun getAllModelThinkingLevels(): Map<String, ModelThinkingLevel> =
        settings.modelThinkingLevels?.toMap() ?: emptyMap()

    suspend fun setModelThinkingLevel(
        provider: String,
        modelId: String,
        level: ModelThinkingLevel
    ) {
        mutateNestedKey("modelThinkingLevels", "$provider/$modelId") { s ->
            s.copy(
                modelThinkingLevels = (s.modelThinkingLevels ?: emptyMap()) +
                    ("$provider/$modelId" to level)
            )
        }
    }

    suspend fun removeModelThinkingLevel(provider: String, modelId: String) {
        mutex.withLock {
            val current = settings.modelThinkingLevels ?: return@withLock
            settings =
                settings.copy(
                    modelThinkingLevels = (current - "$provider/$modelId").ifEmpty {
                        null
                    }
                )
            markNestedRemoved("modelThinkingLevels", "$provider/$modelId")
            persist()
        }
    }

    fun getEnabledModels(): List<String>? = settings.enabledModels?.toList()

    suspend fun setEnabledModels(patterns: List<String>?) {
        mutateFields("enabledModels") { it.copy(enabledModels = patterns?.toList()) }
    }

    fun getCompactionEnabled(): Boolean = settings.compaction?.values.boolean("enabled")
        ?: DEFAULT_COMPACTION_SETTINGS.enabled

    suspend fun setCompactionEnabled(enabled: Boolean) {
        mutateNestedKey("compaction", "enabled") { s ->
            val values = s.compaction?.values.orEmpty() + ("enabled" to JsonPrimitive(enabled))
            s.copy(compaction = CompactionSettings(JsonObject(values)))
        }
    }

    fun getCompactionReserveTokens(model: Model? = null): Long =
        getCompactionTokenSetting("reserveTokens", model)
            ?: DEFAULT_COMPACTION_SETTINGS.reserveTokens.toLong()

    fun getCompactionKeepRecentTokens(model: Model? = null): Long =
        getCompactionTokenSetting("keepRecentTokens", model)
            ?: DEFAULT_COMPACTION_SETTINGS.keepRecentTokens.toLong()

    private fun getCompactionTokenSetting(field: String, model: Model?): Long? {
        val compaction = settings.compaction?.values
        val ordinary = compaction?.get(field).compactionTokenValue("compaction.$field")
        val modelKey = model?.let { "${it.provider}/${it.id}" } ?: return ordinary
        val entry = compaction.obj("modelOverrides")?.get(modelKey) ?: return ordinary
        val setting = "compaction.modelOverrides[\"$modelKey\"]"
        if (entry !is JsonObject) {
            throw IllegalStateException(
                "Invalid $setting setting: ${entry.strOrNull() ?: entry}. Expected an object."
            )
        }
        return entry[field].compactionTokenValue("$setting.$field") ?: ordinary
    }

    fun getCompactionSettings(model: Model? = null): ResolvedCompactionSettings =
        ResolvedCompactionSettings(
            enabled = getCompactionEnabled(),
            reserveTokens = resolvedCompactionBudget(
                "reserveTokens",
                getCompactionReserveTokens(model)
            ),
            keepRecentTokens = resolvedCompactionBudget(
                "keepRecentTokens",
                getCompactionKeepRecentTokens(model)
            )
        )

    /**
     * Divergence: resolved budgets are Int because the compaction arithmetic
     * consuming them is; a pi-valid value beyond Int range throws here rather
     * than truncate ([getCompactionReserveTokens]/[getCompactionKeepRecentTokens]
     * return the full value).
     */
    private fun resolvedCompactionBudget(field: String, value: Long): Int {
        check(value <= Int.MAX_VALUE) {
            "compaction.$field setting $value exceeds the Int range of the resolved compaction budget."
        }
        return value.toInt()
    }

    fun getBranchSummarySettings(): ResolvedBranchSummarySettings = ResolvedBranchSummarySettings(
        reserveTokens = settings.branchSummary?.reserveTokens ?: 16384L,
        skipPrompt = settings.branchSummary?.skipPrompt ?: false
    )

    fun getBranchSummarySkipPrompt(): Boolean = settings.branchSummary?.skipPrompt ?: false

    fun getRetrySettings(): RetrySettings = settings.retry ?: RetrySettings()

    fun getSteeringMode(): QueueMode = settings.steeringMode ?: QueueMode.ONE_AT_A_TIME

    suspend fun setSteeringMode(mode: QueueMode) {
        mutateFields("steeringMode") { it.copy(steeringMode = mode) }
    }

    fun getFollowUpMode(): QueueMode = settings.followUpMode ?: QueueMode.ONE_AT_A_TIME

    suspend fun setFollowUpMode(mode: QueueMode) {
        mutateFields("followUpMode") { it.copy(followUpMode = mode) }
    }

    suspend fun setRetryEnabled(enabled: Boolean) {
        mutateNestedKey("retry", "enabled") { s ->
            s.copy(retry = (s.retry ?: RetrySettings()).copy(enabled = enabled))
        }
    }

    private suspend fun mutateFields(vararg fields: String, transform: (Settings) -> Settings) {
        mutex.withLock {
            settings = transform(settings)
            modifiedFields.addAll(fields)
            persist()
        }
    }

    private suspend fun mutateNestedKey(
        field: String,
        nestedKey: String,
        transform: (Settings) -> Settings
    ) {
        mutex.withLock {
            settings = transform(settings)
            markNestedModified(field, nestedKey)
            persist()
        }
    }

    private fun markNestedModified(field: String, nestedKey: String) {
        modifiedFields.add(field)
        modifiedNestedFields.getOrPut(field) { mutableSetOf() }.add(nestedKey)
    }

    private fun markNestedRemoved(field: String, nestedKey: String) {
        modifiedFields.add(field)
        removedNestedFields.getOrPut(field) { mutableSetOf() }.add(nestedKey)
    }

    /**
     * Merge only the fields modified since the last successful persist into
     * the stored content, so externally added or edited fields survive. A
     * whole field whose value is null is removed; a nested field merges only
     * its modified (or removed) entries into the stored object, and an object
     * left empty by removals is dropped. Marks survive a failed write so the
     * next persist retries it (pi retains them when its queued write fails).
     *
     * Like pi's `save()`, nothing is written while the last load failed, so
     * an unreadable settings file is never clobbered.
     */
    private suspend fun persist() {
        if (loadError != null) {
            return
        }
        try {
            storage.withLock { current ->
                // pi's persistScopedSettings treats empty stored content as
                // an empty object rather than failing to parse.
                val base = current?.takeIf { it.isNotEmpty() }?.let {
                    Json.parseToJsonElement(stripBom(it)) as? JsonObject
                } ?: JsonObject(emptyMap())
                val merged = base.toMutableMap()
                for (field in modifiedFields) {
                    val nestedModified = modifiedNestedFields[field]
                    val nestedRemoved = removedNestedFields[field]
                    if (nestedModified == null && nestedRemoved == null) {
                        val value = encodeField(settings, field)
                        if (value == null) {
                            merged.remove(field)
                        } else {
                            merged[field] = value
                        }
                        continue
                    }
                    val nested = (base[field] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
                    val encoded = encodeField(settings, field) as? JsonObject
                    for (key in nestedModified.orEmpty()) {
                        val value = encoded?.get(key)
                        if (value == null) {
                            nested.remove(key)
                        } else {
                            nested[key] = value
                        }
                    }
                    for (key in nestedRemoved.orEmpty()) {
                        nested.remove(key)
                    }
                    if (nested.isEmpty()) {
                        merged.remove(field)
                    } else {
                        merged[field] = JsonObject(nested)
                    }
                }
                prettyJson.encodeToString(JsonObject(merged))
            }
            modifiedFields.clear()
            modifiedNestedFields.clear()
            removedNestedFields.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errors.add(e)
        }
    }
}

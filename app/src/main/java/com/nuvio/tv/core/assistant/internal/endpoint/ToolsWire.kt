@file:OptIn(ExperimentalTime::class)

package com.nuvio.tv.core.assistant.internal.endpoint

import com.nuvio.tv.core.assistant.api.ApplyCall
import com.nuvio.tv.core.assistant.api.CollectionPreview
import com.nuvio.tv.core.assistant.api.CollectionTabPreview
import com.nuvio.tv.core.assistant.api.ToolCallResponse
import com.nuvio.tv.core.assistant.api.ToolCard
import com.nuvio.tv.core.assistant.api.ToolKind
import com.nuvio.tv.core.assistant.api.ToolManifest
import com.nuvio.tv.core.assistant.api.ToolsError
import com.nuvio.tv.core.assistant.connection.api.AssistantFunctionTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Pure decoding of `/api/assistant/tools` bodies (contract: nuvio-web `endpoint.ts`, side-session note
 * `assistant-tools-endpoint-contract.md`). No I/O: every shape is tested without the network.
 */
internal object ToolsWire {
    val json = Json { ignoreUnknownKeys = true; isLenient = false }

    fun manifest(body: String): ToolManifest? = runCatching {
        val root = json.parseToJsonElement(body) as JsonObject
        val namespace = root["namespace"] as? JsonObject ?: return null
        val tools = (namespace["tools"] as? JsonArray).orEmpty().mapNotNull { element ->
            val tool = element as? JsonObject ?: return@mapNotNull null
            val name = tool.str("name") ?: return@mapNotNull null
            AssistantFunctionTool(
                name = name,
                description = tool.str("description").orEmpty(),
                parameters = tool["parameters"] as? JsonObject ?: JsonObject(emptyMap()),
                strict = (tool["strict"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }
        val kinds = (root["kinds"] as? JsonObject).orEmpty().mapNotNull { (name, kind) ->
            kind(( kind as? JsonPrimitive)?.contentOrNull)?.let { name to it }
        }.toMap()
        ToolManifest(tools = tools, rules = root.str("rules").orEmpty(), kinds = kinds, version = root.str("version").orEmpty())
    }.getOrNull()

    fun callResponse(body: String): ToolCallResponse? = runCatching {
        val root = json.parseToJsonElement(body) as JsonObject
        val error = root["error"] as? JsonObject
        ToolCallResponse(
            tool = root.str("tool") ?: return null,
            kind = kind(root.str("kind")) ?: return null,
            isError = (root["is_error"] as? JsonPrimitive)?.booleanOrNull ?: (error != null),
            modelOutput = root.str("model_output").orEmpty(),
            output = root["output"] as? JsonObject,
            errorCode = error?.str("code"),
            retryAfterSeconds = (error?.get("retry_after_s") as? JsonPrimitive)?.intOrNull,
            card = (root["card"] as? JsonObject)?.let(::card),
        )
    }.getOrNull()

    /** An HTTP refusal (`{ "error": { "code", "message" } }`) as a typed [ToolsError]. */
    fun httpError(status: Int, body: String, retryAfterHeader: String?): ToolsError {
        val code = runCatching { ((json.parseToJsonElement(body) as JsonObject)["error"] as JsonObject).str("code") }.getOrNull()
        return when {
            status == 401 -> ToolsError.NotSignedInToTuvora
            status == 429 -> ToolsError.RateLimited(retryAfterHeader?.trim()?.toIntOrNull())
            status == 403 && (code == "confirm_invalid" || code == "confirm_required") -> ToolsError.ConfirmRefused(code)
            status == 404 || status >= 500 -> ToolsError.Unavailable(status)
            else -> ToolsError.BadRequest(status, code)
        }
    }

    private fun card(card: JsonObject): ToolCard? = when (card.str("kind")) {
        "preview" -> {
            val apply = (card["apply"] as? JsonObject)?.let(::applyCall)
            ToolCard.Preview(
                preview = card["preview"] as? JsonObject ?: JsonObject(emptyMap()),
                apply = apply,
                destructive = ((card["apply"] as? JsonObject)?.get("destructive") as? JsonPrimitive)?.booleanOrNull ?: false,
                stale = (card["stale"] as? JsonPrimitive)?.booleanOrNull ?: false,
                collections = (card["collections"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::collection) },
            )
        }
        "done" -> ToolCard.Done(
            result = card["result"] as? JsonObject ?: JsonObject(emptyMap()),
            undo = (card["undo"] as? JsonObject)?.let(::applyCall),
        )
        else -> null
    }

    private fun applyCall(apply: JsonObject): ApplyCall? {
        val tool = apply.str("tool") ?: return null
        val confirm = apply.str("confirm") ?: return null
        val arguments = apply["arguments"] as? JsonObject ?: return null
        val expires = apply.str("expires_at")?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }
            ?: return null
        return ApplyCall(tool = tool, argumentsJson = json.encodeToString(JsonObject.serializer(), arguments), confirm = confirm, expiresAtMs = expires)
    }

    private fun collection(c: JsonObject): CollectionPreview? = CollectionPreview(
        id = c.str("id") ?: return null,
        title = c.str("title").orEmpty(),
        isNew = (c["is_new"] as? JsonPrimitive)?.booleanOrNull ?: false,
        tabs = (c["tabs"] as? JsonArray).orEmpty().mapNotNull { element ->
            val tab = element as? JsonObject ?: return@mapNotNull null
            CollectionTabPreview(
                id = tab.str("id").orEmpty(),
                title = tab.str("title").orEmpty(),
                coverImageUrl = tab.str("cover_image_url"),
                coverEmoji = tab.str("cover_emoji"),
                coverRendersOnApply = (tab["cover_renders_on_apply"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        },
    )

    fun kind(value: String?): ToolKind? = when (value) {
        "read" -> ToolKind.READ
        "preview" -> ToolKind.PREVIEW
        "apply" -> ToolKind.APPLY
        else -> null
    }

    /** The POST body. [argumentsJson] is sent as the JSON object it is, never re-encoded as a string. */
    fun requestBody(tool: String, argumentsJson: String, confirm: String?): String {
        val arguments = runCatching { json.parseToJsonElement(argumentsJson) as JsonObject }.getOrElse { JsonObject(emptyMap()) }
        val fields = linkedMapOf<String, JsonElement>("tool" to JsonPrimitive(tool), "arguments" to arguments)
        if (confirm != null) fields["confirm"] = JsonPrimitive(confirm)
        return json.encodeToString(JsonObject.serializer(), JsonObject(fields))
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

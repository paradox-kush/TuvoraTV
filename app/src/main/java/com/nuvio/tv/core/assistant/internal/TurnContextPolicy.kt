package com.nuvio.tv.core.assistant.internal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Facts the device already knows, so the model never has to ask for them (live check 2026-12-05, gap 2: it asked
 * "What country?" then "Which profile?"). [profileNumber] is the active Tuvora profile (the server's `profile`, which
 * is the app's profile index); [regionCode] is this device's country (ISO 3166-1 alpha-2, which the server accepts
 * for `region` / `country`).
 */
data class TurnContext(
    val profileNumber: Int?,
    val profileName: String?,
    val regionCode: String?,
)

/**
 * Puts [TurnContext] into the request: one short block in the instructions, and the same values filled into server
 * tool calls that left them out. Pure.
 *
 * Filling never overrides what the model sent: when the person names another profile, the model passes that
 * profile's number and it is kept.
 */
object TurnContextPolicy {
    private val json = Json { ignoreUnknownKeys = true }

    fun instructionsBlock(ctx: TurnContext): String = buildString {
        append("# This device\n")
        when {
            ctx.profileNumber != null && !ctx.profileName.isNullOrBlank() ->
                append("The person is using the profile \"${clean(ctx.profileName)}\" (profile number ${ctx.profileNumber}). ")
            ctx.profileNumber != null -> append("The person is using profile number ${ctx.profileNumber}. ")
            else -> Unit
        }
        ctx.regionCode?.let { append("This device is in country $it. ") }
        append(
            "Tuvora tools use this profile and country automatically: never ask which profile or which country. " +
                "Ask about a profile only when the person names a different one; then pass that profile's number.",
        )
    }

    /**
     * [argumentsJson] with `profile`, `region` and (for a services lookup) `country` filled from [ctx] when the tool's
     * [parameters] schema takes them and the model left them out. Unparseable arguments pass through unchanged (the
     * server answers them with `invalid_arguments`).
     */
    fun fillServerArgs(argumentsJson: String, parameters: JsonObject?, ctx: TurnContext): String {
        val args = runCatching { json.parseToJsonElement(argumentsJson.ifBlank { "{}" }) as? JsonObject }.getOrNull()
            ?: return argumentsJson
        val props = parameters?.get("properties") as? JsonObject ?: return argumentsJson
        val filled = LinkedHashMap(args)
        var changed = false
        fun absent(key: String) = filled[key] == null || filled[key].toString() == "null"
        if ("profile" in props && absent("profile") && ctx.profileNumber != null) {
            filled["profile"] = JsonPrimitive(ctx.profileNumber); changed = true
        }
        if ("region" in props && absent("region") && ctx.regionCode != null) {
            filled["region"] = JsonPrimitive(ctx.regionCode); changed = true
        }
        val kind = (filled["kind"] as? JsonPrimitive)?.content
        if ("country" in props && absent("country") && ctx.regionCode != null && kind == "services") {
            filled["country"] = JsonPrimitive(ctx.regionCode); changed = true
        }
        return if (!changed) argumentsJson else JsonObject(filled).toString()
    }

    /** ISO 3166-1 alpha-2 from a platform locale's country, or null for anything else ("", "419", "XX"…). */
    fun regionFromLocale(country: String?): String? =
        country?.trim()?.uppercase()?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } && it != "ZZ" && it != "XX" }

    /** A profile name is the user's data inside our instructions: no quotes or line breaks that could reshape them. */
    private fun clean(name: String): String = name.replace(Regex("[\"\\r\\n]"), " ").trim().take(40)
}

package com.nuvio.tv.core.assistant.connection.api

/** How a device got its ChatGPT connection: the `assistant_connected.method` vocabulary (shared with the KMP apps). */
enum class ConnectMethod(val key: String) {
    /** A device's own browser sign-in. A TV never runs one; kept so the vocabulary matches the other apps. */
    SignIn("sign_in"),

    /** This TV took a record a phone or Desktop signed in for it ("Connect a TV"). */
    TvPairing("tv_pairing"),
}

/**
 * `assistant_connected` {platform, method} (12-10), hand-ported from the KMP `AssistantConnectedTelemetry`: sent each
 * time a device stores a ChatGPT connection, so connected plans can be counted per platform. Enumerations only: never
 * the email, account, client id or a token, and there is no parameter that could carry one.
 */
object AssistantConnectedTelemetry {
    const val EVENT = "assistant_connected"
    const val PLATFORM = "android_tv"

    fun props(platform: String, method: ConnectMethod): Map<String, Any> = mapOf("platform" to platform, "method" to method.key)

    /** The connection's `onConnected`: [emit] is PostHog's capture in production. Never throws into a connection. */
    fun reporter(platform: String, emit: (String, Map<String, Any>) -> Unit): (ConnectMethod) -> Unit = { method ->
        runCatching { emit(EVENT, props(platform, method)) }
    }
}

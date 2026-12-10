package com.nuvio.tv.ui.screens.assistant

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.assistant.api.AssistantHostPort
import com.nuvio.tv.core.assistant.api.AssistantProfile
import com.nuvio.tv.core.assistant.api.TuvoraSessionPort
import com.nuvio.tv.core.assistant.connection.internal.ConnectionPlatform
import com.nuvio.tv.core.assistant.connection.internal.DefaultChatGptConnection
import com.nuvio.tv.core.assistant.internal.AssistantEntryPolicy
import com.nuvio.tv.core.assistant.internal.chat.AssistantChatController
import com.nuvio.tv.core.assistant.internal.endpoint.KtorAssistantTools
import com.nuvio.tv.core.assistant.internal.pairing.TvPairingController
import com.nuvio.tv.core.assistant.platform.JcaAuthCrypto
import com.nuvio.tv.core.assistant.platform.JcaJwsVerifier
import com.nuvio.tv.core.assistant.platform.JcaPairingCrypto
import com.nuvio.tv.core.assistant.platform.KeystoreChatGptCredentialStore
import com.nuvio.tv.core.assistant.connection.api.AssistantConnectedTelemetry
import com.nuvio.tv.core.assistant.platform.PostHogConnectedTelemetry
import com.nuvio.tv.core.assistant.platform.PostHogPairingTelemetry
import com.nuvio.tv.core.assistant.platform.PrefsAssistantPrefs
import com.nuvio.tv.core.assistant.platform.PrefsChatHistoryStore
import com.nuvio.tv.core.assistant.platform.PrefsSiwcInstallStore
import com.nuvio.tv.core.assistant.platform.SupabasePairingRelay
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.auth.currentDeviceClientMetadata
import com.nuvio.tv.core.contracts.AssistantEntry
import com.nuvio.tv.core.network.SyncBackendSupabaseProvider
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.AuthState
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.time.LocalTime
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The composition of "Ask" on Android TV: the ChatGPT connection on this TV's Keystore-sealed store, Tuvora's tools
 * over the app's own session, the chat controller, and a fresh pairing controller per visit to the connect screen.
 * Nothing is built until the first [open] (no Keystore read and no network at app start).
 *
 * Differences from Desktop's `AssistantFeature` (all surface-driven, named in the hand-over note):
 *  - links (Manage usage, See ChatGPT plans, a web source) are handed to a phone as a QR code: no browser here;
 *  - device-side tools (title database, watch progress, stored guide) are not wired yet: `deviceTools = null`;
 *  - `refreshSurface` is not wired: the change reaches this TV through Realtime sync instead of a one-off pull.
 */
@Singleton
class AssistantEntryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profileManager: ProfileManager,
    private val authManager: AuthManager,
    private val supabase: SyncBackendSupabaseProvider,
) : AssistantEntry {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handOff = MutableStateFlow<String?>(null)
    private val controller = MutableStateFlow<AssistantChatController?>(null)

    /** Set by [Host] (the shell's navigation); the controller calls it after the panel closed. */
    @Volatile private var signInNavigator: (() -> Unit)? = null

    private val activeProfile: StateFlow<AssistantProfile?> =
        combine(profileManager.profiles, profileManager.activeProfileId) { profiles, id ->
            profiles.firstOrNull { it.id == id }?.takeUnless { it.isKids }?.let { AssistantProfile(it.id.toString(), it.name) }
        }.stateIn(scope, SharingStarted.Eagerly, null)

    override val available: StateFlow<Boolean> =
        combine(profileManager.profiles, profileManager.activeProfileId) { profiles, id ->
            AssistantEntryPolicy.available(profiles.firstOrNull { it.id == id }?.isKids, BuildConfig.SELF_HOSTED)
        }.stateIn(scope, SharingStarted.Eagerly, false)

    init {
        // A switch to a kid's profile closes an open panel: kids have no assistant.
        scope.launch { available.collect { if (!it) controller.value?.close() } }
    }

    private val http: HttpClient by lazy { HttpClient(OkHttp) { install(HttpTimeout) } }

    private val connection by lazy {
        DefaultChatGptConnection(
            ConnectionPlatform(
                http = http,
                credentials = KeystoreChatGptCredentialStore(context),
                install = PrefsSiwcInstallStore(context),
                crypto = JcaAuthCrypto,
                jws = JcaJwsVerifier,
                nowEpochSeconds = { System.currentTimeMillis() / 1000L },
            ),
            onConnected = AssistantConnectedTelemetry.reporter(AssistantConnectedTelemetry.PLATFORM, PostHogConnectedTelemetry::emit),
        )
    }

    private val host = object : AssistantHostPort {
        override val activeProfile: StateFlow<AssistantProfile?> get() = this@AssistantEntryImpl.activeProfile

        // Not wired on TV yet: the applied change arrives through Realtime sync (a named gap, not a silent no-op).
        override fun refreshSurface(surface: String) = Unit

        override fun openInBrowser(url: String) {
            handOff.value = url
        }

        override fun isSignedInToTuvora(): Boolean = authManager.authState.value is AuthState.FullAccount

        override fun regionCode(): String? = Locale.getDefault().country.takeIf { it.length == 2 }
    }

    private val session = object : TuvoraSessionPort {
        override suspend fun accessToken(): String? {
            if (authManager.authState.value !is AuthState.FullAccount) return null
            return runCatching { supabase.auth.currentAccessTokenOrNull() }.getOrNull()?.takeIf { it.isNotBlank() }
        }

        // The tools endpoint answered 401: one serialized refresh through the app's own session code.
        override suspend fun refresh(): Boolean =
            authManager.refreshSessionIfJwtExpired(IllegalStateException("JWT expired (assistant tools 401)"))

        override fun webBaseUrl(): String = WEB_BASE_URL
    }

    private fun chat(): AssistantChatController = controller.value ?: AssistantChatController(
        connection = connection,
        tools = KtorAssistantTools(http, session),
        history = PrefsChatHistoryStore(context),
        host = host,
        scope = scope,
        nowMs = System::currentTimeMillis,
        hourOfDay = { LocalTime.now().hour },
        newChatId = { UUID.randomUUID().toString() },
        prefs = PrefsAssistantPrefs(context),
        onSignIn = { signInNavigator?.invoke() },
    ).also { controller.value = it }

    private fun newPairing(): TvPairingController = TvPairingController(
        relay = SupabasePairingRelay(supabase),
        crypto = JcaPairingCrypto(),
        connection = connection,
        telemetry = PostHogPairingTelemetry,
        tvLabel = { currentDeviceClientMetadata(context).deviceName },
        nowMs = SystemClock::elapsedRealtime,
        scope = scope,
        onConnected = { email -> controller.value?.pairingDelivered(email) },
        onNeedsTuvoraAccount = { controller.value?.tuvoraAccountRequired() },
    )

    override fun open() {
        if (!available.value) return
        chat().open()
    }

    @Composable
    override fun Host(onOpenTitle: (type: String, id: String, name: String) -> Unit, onSignIn: () -> Unit) {
        SideEffect { signInNavigator = onSignIn }
        val chat by controller.collectAsState()
        val current = chat ?: return
        val state by current.state.collectAsState()
        val url by handOff.collectAsState()
        AssistantPanelHost(
            state = state,
            controller = current,
            newPairing = ::newPairing,
            pairingClock = SystemClock::elapsedRealtime,
            handOffUrl = url,
            onHandOffClosed = { handOff.value = null },
            nowMs = System::currentTimeMillis,
            onOpenTitle = onOpenTitle,
        )
    }

    private companion object {
        /** Tuvora's hosted web app, where `/api/assistant/tools` lives (as `ProviderSetupApi.PRODUCTION_BASE`). */
        const val WEB_BASE_URL = "https://tuvora.co"
    }
}

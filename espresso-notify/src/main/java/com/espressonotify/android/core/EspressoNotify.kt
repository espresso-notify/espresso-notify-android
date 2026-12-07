package com.espressonotify.android.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.RestrictTo
import com.espressonotify.android.attest.GoogleIntegrityTokenSource
import com.espressonotify.android.attest.PlayIntegrityStandardProvider
import com.espressonotify.android.attest.firebaseProjectNumber
import com.espressonotify.android.device.DeviceChangeWatcher
import com.espressonotify.android.device.DeviceErase
import com.espressonotify.android.device.DeviceEraseGate
import com.espressonotify.android.device.DeviceIdentityManager
import com.espressonotify.android.device.DeviceIdentityRequests
import com.espressonotify.android.device.DeviceInfoCollector
import com.espressonotify.android.device.DeviceRegistrar
import com.espressonotify.android.device.IdentityStateMachine
import com.espressonotify.android.device.IdentityTokenRenewal
import com.espressonotify.android.events.ConsentBuffer
import com.espressonotify.android.events.EventQueue
import com.espressonotify.android.events.EventQueueDrain
import com.espressonotify.android.events.EventQueueWorker
import com.espressonotify.android.events.QueueDrainTrigger
import com.espressonotify.android.events.QueuedUserEntries
import com.espressonotify.android.events.conversionNotificationId
import com.espressonotify.android.events.isValidCustomEventName
import com.espressonotify.android.events.EventTracker
import com.espressonotify.android.messaging.FcmProvider
import com.espressonotify.android.messaging.FcmTokenDeleter
import com.espressonotify.android.messaging.FcmTokenGetter
import com.espressonotify.android.messaging.FirebaseFcmTokenDeleter
import com.espressonotify.android.messaging.FirebaseFcmTokenGetter
import com.espressonotify.android.messaging.TokenRotationHandler
import com.espressonotify.android.notifications.CategoryManager
import com.espressonotify.android.notifications.ChannelManager
import com.espressonotify.android.notifications.EspressoForegroundObserver
import com.espressonotify.android.notifications.EspressoForegroundPresentation
import com.espressonotify.android.notifications.LifecycleRecorder
import com.espressonotify.android.notifications.PermissionManager
import com.espressonotify.android.security.EspressoPinning
import com.espressonotify.android.security.KeystoreRequestSigner
import com.espressonotify.android.storage.SecureStore
import com.espressonotify.android.storage.SharedPreferencesSecureStore
import com.espressonotify.android.transport.HttpTransport
import com.espressonotify.android.transport.RequestSigner
import com.espressonotify.android.transport.RetryPolicy
import com.espressonotify.android.transport.Transport
import com.espressonotify.android.transport.withRetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

// =============================================================================
// Public config + enums
// =============================================================================

/**
 * Identifies the status of the push notification permission. Mirrors RN `PermissionStatus`
 * (`index.ts:7`).
 */
public enum class PermissionStatus {
    /** The user allowed notifications (below Android 13 the permission is always granted). */
    GRANTED,

    /** The user, or the system settings, refused notifications. */
    DENIED,

    /** The app has not asked yet. */
    UNDETERMINED,
}

/**
 * The user a device is registered with: the id the app knows them by and, optionally, their display name.
 *
 * @property externalId The user's id in the app. Never empty.
 * @property name       Display name; shown in the dashboard when set.
 * @property identityToken The proof that [externalId] is who the app says: a signed token (a JWT, ES256) that the app's own
 *                      backend mints with the private key of the project, with [externalId] as its subject (never in the
 *                      app). Required by a project that verifies identity; ignored by one that does not. Sent as
 *                      `identity_token`. When the server says it expired, [EspressoConfig.identityTokenProvider] is asked for a
 *                      new one, once.
 */
public class DeviceUser(public val externalId: String, public val name: String? = null, public val identityToken: String? = null)

/**
 * What the offline queue holds (NSDK-04 AC8).
 *
 * @property pending Events waiting to be sent.
 * @property dropped Events the queue gave up on since the process started: over its cap, older than 3 days, or refused by the
 *                   server for good (a 4xx other than 408 and 429).
 */
public class QueueStats(public val pending: Int, public val dropped: Int)

/** Push provider. Android always uses FCM (D2) — there is no APNs path on Android. */
public enum class Provider {
    /** Firebase Cloud Messaging, the only push provider of Android. */
    FCM,
}

/** SDK log verbosity, ordered from least to most verbose. */
public enum class LogLevel {
    /** Nothing is logged. */
    NONE,

    /** Failures only. */
    ERROR,

    /** Failures and things that look wrong. */
    WARN,

    /** What the SDK does at each step, without data. */
    INFO,

    /** Everything the SDK logs. */
    VERBOSE,
}

/**
 * Immutable configuration for [EspressoNotify.initialize].
 *
 * @property projectId       Public project key (`pk_...`). **Never** a secret key (`sk_...`) —
 *                            validated by [EspressoNotify.validateProjectId] before any network call.
 * @property baseUrl         API base URL (scheme + host, no trailing slash). Defaults to
 *                            [com.espressonotify.android.BuildConfig.DEFAULT_API_URL].
 * @property autoTrack       Whether the SDK auto-tracks lifecycle/session events. Default `true`.
 * @property provider        Push provider. Android is FCM-only (D2); default [Provider.FCM].
 * @property requireConsent  When `true`, mutating operations no-op until
 *                            `setConsentGiven(true)` is called (D13 / AND-29 / #886).
 * @property logLevel        SDK-internal log verbosity. Default [LogLevel.ERROR].
 * @property pins             Optional TLS certificate pins (SHA-256 SPKI base64, no `sha256/`
 *                            prefix) for [EspressoPinning] (AND-20 / #834). Supply ≥2 pins
 *                            (leaf + backup) for rotation resilience. An empty list (default)
 *                            leaves the SDK in default-trust mode. Pins are applied during
 *                            [EspressoNotify.initialize] before any network call is made. Never throws —
 *                            a malformed pin falls back to default-trust and invokes [onError].
 * @property pinHost          Hostname to pin (default: [EspressoPinning.DEFAULT_HOST]). Used only
 *                            when [pins] is non-empty.
 * @property includeSubdomains Also pin the subdomains of [pinHost] with the same [pins] (`**.host`); with [requirePinning] a request to
 *                            a subdomain of [pinHost] is accepted as pinned. Default `false`: only [pinHost] itself.
 * @property requirePinning   When `true`, the SDK sends nothing while certificate pinning is not active for [pinHost]: a request
 *                            fails with an `IOException` (the offline queue keeps its event) and never reaches the network.
 *                            Pass the [pins] of your API host to use it. Default `false` (NSDK-07 AC10).
 * @property signingEnabled   When `true`, all requests carry ECDSA-P256 request signing headers
 *                            (`X-KM-*`) via [KeystoreRequestSigner] (AND-23 / #837). The key is
 *                            generated in the Android Keystore on first use (StrongBox preferred;
 *                            TEE fallback). The public key is sent to the backend on
 *                            [Devices.register], which is signed with it; a register that cannot
 *                            be signed goes unsigned, any other request is not sent. The
 *                            attestation calls are not signed. Default `false` (signing opt-in).
 * @property onError         Optional sink for errors from silent/best-effort operations
 *                            (track*, recordLifecycle, registerCategories) and from framework
 *                            callbacks that must never re-throw (D18). Never invoked for
 *                            THROW operations (register/identify/unregister/updateMetadata) —
 *                            those surface failures via thrown exceptions to the caller instead.
 * @property handleDeepLinks  When `true`, the SDK opens the `url` of a push when the user taps the notification (not an
 *                            action button), after the [EspressoNotify.onNotificationOpened] listeners ran. Only links the
 *                            [deepLinkAllowList] allows open, and never `javascript:`, `data:`, `file:`, `vbscript:`,
 *                            `blob:`, `about:`, `intent:` or `content:`. Default `false`: nothing opens and the listeners
 *                            still get the `url`. Only a tap the SDK can prove it made opens a link: every
 *                            notification the SDK draws for a data-only push (all pushes to native Android tokens) carries
 *                            a private tag, and a tap whose Intent has none or a wrong one (another app started the
 *                            Activity with forged extras, or the system drew a legacy push with a `notification` block) is
 *                            reported to the listeners as `verified = false` and opens nothing. A link the host app handles
 *                            (its own scheme or App Links) is sent to the host app's own package.
 * @property deepLinkAllowList Where [handleDeepLinks] may send the app. Each entry is a scheme (`"myapp://"`), which allows
 *                            every link of it, or a scheme with a host and an optional port (`"https://shop.example.com"`,
 *                            `"myapp://offers"`), which allows the links to exactly that host. An entry of another shape
 *                            is ignored. Default: empty, so nothing opens.
 * @property identityTokenProvider Gives the SDK a new identity token when the server says the one it holds expired. The SDK calls
 *                            it with the external id of the user and expects the signed token (a JWT, ES256) your server mints
 *                            for that user. It is called once for a call that got 401 `identity_token_expired`, and the call is
 *                            sent again once with the result; calls of one user that expire together share one provider call.
 *                            Without it, or when it throws or returns an empty string, the error of the call reaches your app.
 *                            Leave `null` when the project does not verify identity.
 * @property foregroundPresentation How a push shows while the app is open: heads-up banner, entry in the shade, sound and
 *                            launcher badge. Default: all four on, as on iOS. In the background a push always shows in full.
 *                            With `banner` and `list` both off, a push that arrives while the app is open is not drawn.
 * @property clearBadgeOnOpen Sets the badge of the SDK's notifications to 0 when the app comes to the foreground and when the
 *                            user opens a notification of the SDK. Default `true`. Pass `false` to keep the badge for your own
 *                            counting ([EspressoNotify.setBadgeCount]). The launcher decides whether it shows a number at all.
 * @property clearNotificationsOnOpen Also removes, at the same two moments, the notifications the SDK posted (never those of
 *                            your own app). Default `false`.
 * @property attestAfterRegister When `true`, the SDK runs [EspressoNotify.attest] on its own once after a registration succeeded,
 *                            without delaying it: [Devices.register] returns first. It runs only while the SDK may talk to the
 *                            server (not disabled, consent given when required) and once per process; a failure never throws, it
 *                            logs one warning with the fixed code `attestation_failed` and the next registration tries again.
 *                            Default `false`: attestation stays a manual call. A project in Enforce mode needs `true`.
 * @property wrapperSdk       For SDKs that wrap this one (the Flutter plugin passes `"flutter"`); an app never sets it. It names the
 *                            wrapper in the `sdk` field of the registration, so the server knows which SDK registered the token.
 *                            `null` (default) keeps `android-native`; a value this SDK does not know is ignored and logged once.
 */
public data class EspressoConfig(
    val projectId: String,
    val baseUrl: String = com.espressonotify.android.BuildConfig.DEFAULT_API_URL,
    val autoTrack: Boolean = true,
    val provider: Provider = Provider.FCM,
    val requireConsent: Boolean = false,
    val logLevel: LogLevel = LogLevel.ERROR,
    val pins: List<String> = emptyList(),
    val pinHost: String = EspressoPinning.DEFAULT_HOST,
    val requirePinning: Boolean = false,
    val signingEnabled: Boolean = false,
    val onError: ((Throwable) -> Unit)? = null,
    val handleDeepLinks: Boolean = false,
    val deepLinkAllowList: List<String> = emptyList(),
    val identityTokenProvider: (suspend (externalId: String) -> String)? = null,
    val foregroundPresentation: EspressoForegroundPresentation = EspressoForegroundPresentation(),
    val clearBadgeOnOpen: Boolean = true,
    val clearNotificationsOnOpen: Boolean = false,
    val includeSubdomains: Boolean = false,
    val attestAfterRegister: Boolean = false,
    val wrapperSdk: String? = null,
)

// =============================================================================
// Devices facade
// =============================================================================

/** A language tag as the server stores it: BCP-47 letters, digits and hyphens, at most 16 characters. */
private val EXPLICIT_LANGUAGE = Regex("^[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8})*$")

/**
 * The tag [Devices.setLanguage] keeps: `_` read as `-`, spaces trimmed. `null` and an empty text mean no choice (null);
 * anything that is not a language tag is a mistake of the app and throws.
 */
internal fun explicitLanguage(value: String?): String? {
    val tag = value?.trim()?.replace('_', '-') ?: return null
    if (tag.isEmpty()) return null
    require(tag.length <= 16 && EXPLICIT_LANGUAGE.matches(tag)) {
        "[espresso-notify] setLanguage: '$value' is not a language tag (a BCP-47 text of at most 16 characters, such as 'pt-BR')."
    }
    return tag
}

/**
 * Device-scoped operations exposed via [EspressoNotify.devices].
 *
 * ### Throw vs silent (SH-5)
 * - [register], [identify], [unregister], [updateMetadata] are `suspend` and **THROW** on
 *   any failure (`index.ts:1074-1078`) — mutations that affect identity/registration must
 *   surface errors to the caller.
 * - [trackOpen], [trackClick], [recordLifecycle] and [EspressoNotify.trackConversion] are **silent**
 *   fire-and-forget — they never throw; failures are routed to [EspressoConfig.onError].
 * - [registerCategories] is `suspend` but **silent** best-effort (never throws).
 */
public interface Devices {

    /**
     * Registers (or re-registers) the device with the backend as an Android native token. **Throws** on failure.
     *
     * @param user     The user to link to the device in the same call. Without it the device keeps the user it already has,
     *                 else it stays anonymous. A user other than the one the device has makes the call a switch of user, which
     *                 fails closed as [identify] describes.
     * @param metadata Device metadata stored with the token (the server accepts up to 4096 bytes serialized).
     */
    public suspend fun register(user: DeviceUser? = null, metadata: Map<String, Any?>? = null)

    /**
     * Sets the language the app lets the person choose, such as `"pt-BR"` or `"es"`, and sends it to the server as the `language`
     * of the device and of its user. It is the only way `language` is written: the SDK never fills it with the language of the
     * device, which travels apart in `metadata.locale`.
     *
     * A device this process already registered, and that no [unregister] or [EspressoNotify.forgetDevice] followed, is registered
     * again at once, with the same metadata, the user the SDK holds now and the token kept for that user; before that, the choice
     * goes with the next [register]. `null` (or an empty text) forgets the choice: later registrations carry no `language` and the
     * server fills it from `metadata.locale`. The SDK keeps the choice on the device (in its encrypted store, only while it may talk
     * to the server), so it survives a restart; [EspressoNotify.forgetDevice] and `wipeLocalData` erase it with the rest. While
     * the SDK is disabled or waits for consent the choice is held in memory and nothing is sent or written. **Throws** on a failure
     * of the registration, and [IllegalArgumentException] on a text that is not a language tag (the SDK logs one warning, never
     * with the text, and keeps the previous choice).
     *
     * The time zone is never set by the app: it comes from the device, and the SDK registers the device again once when the
     * device changes it.
     *
     * @param language A BCP-47 tag of at most 16 characters (letters, digits and `-`; `_` is read as `-`), or `null`.
     */
    public suspend fun setLanguage(language: String?)

    /**
     * Links the device to a named user. **Throws** on failure.
     *
     * Calling it again for the user the device already has does nothing, unless [metadata] is given: it is then sent so the
     * server merges it into the user's own.
     *
     * Calling it for another user than the one the device has is a switch of user, one request when it succeeds. The events
     * still pending are sent first, once, and the ones that could not be sent are deleted: they are never credited to the new
     * user. When the switch fails, for any reason (the server, the network, a refused argument, missing consent or a disabled
     * SDK), the previous user is signed out on the device as by [unregister], the SDK asks the server to detach the device from
     * them, and this call throws its own error. If the server could not be reached for that, the SDK tries again at the next
     * start of the app or the next [identify]. The same applies to a [register] that carries another user.
     *
     * @param identityToken The signed token that proves the user's identity, for a project that verifies it, see
     *                     [DeviceUser.identityToken]. A wrong or missing token makes the server answer 403
     *                     `identity_verification_failed` (or 400 when it is missing); an expired one is renewed once through
     *                     [EspressoConfig.identityTokenProvider].
     * @throws IllegalArgumentException before any request when [metadata] is over 4096 bytes serialized.
     */
    public suspend fun identify(
        externalId: String,
        name: String? = null,
        metadata: Map<String, Any?>? = null,
        identityToken: String? = null,
    )

    /** Anonymizes the device (detaches the linked user). **Throws** on failure. */
    public suspend fun unregister()

    /** Replaces the device's stored metadata object. **Throws** on failure. */
    public suspend fun updateMetadata(metadata: Map<String, Any?>)

    /** Records that the user opened a notification. Silent, fire-and-forget. */
    public fun trackOpen(notificationId: Long)

    /**
     * Records that the user tapped an action button: one `clicked` event that carries the button's [actionId] as `action_id`.
     * Silent, fire-and-forget. An [actionId] the server would refuse (empty, over 64 characters, a control character) is left
     * out and the click still counts. A tap on the body of the notification is [trackOpen], not this.
     */
    public fun trackClick(notificationId: Long, actionId: String? = null)

    /**
     * Records an influenced-open (app_opened) event for backend correlation (AND-17 / #831).
     *
     * Sends `{ "notification_id": 0, "event": "app_opened", "push_token": "<token>" }` to
     * `POST /v1/notifications/track`. The backend correlates via push_token against recent
     * deliveries within the last 30 minutes (#722). Sentinel `notification_id: 0` is the
     * SH-4 convention. Client never computes the correlation window. Silent, fire-and-forget.
     */
    public fun trackAppOpened()

    /**
     * Records a token lifecycle change.
     *
     * ⚠️ The public parameter is named [type] for RN-API parity, but it is serialized as
     * the JSON key `kind` (the backend's `RecordLifecycleRequest.Kind`, `binding:"required"`).
     * Valid values: `"permission"` | `"subscription"` | `"identity"`. Silent — never throws.
     */
    public fun recordLifecycle(type: String, from: String?, to: String?)

    /**
     * Fetches and caches notification categories (GET /v1/notifications/categories).
     * `suspend` but silent best-effort — never throws.
     */
    public suspend fun registerCategories()
}

// =============================================================================
// Espresso — public singleton facade
// =============================================================================

/**
 * Espresso Notify SDK — public entry point.
 *
 *  - [initialize] validates [EspressoConfig.projectId] (throws on `sk_`, warns on non-`pk_`)
 *    and wires every internal collaborator (transport, store, device registrar/identity
 *    manager, FCM token rotation, permission/foreground observer).
 *  - [devices] exposes the [Devices] facade for register/identify/unregister/updateMetadata/
 *    track-events/recordLifecycle/registerCategories.
 *  - [destroy] tears the SDK down so a host app (or a test) can re-[initialize] cleanly.
 *
 * `BuildConfig` constants ([com.espressonotify.android.BuildConfig.DEFAULT_API_URL],
 * [com.espressonotify.android.BuildConfig.SDK_VERSION]) are generated by AGP `buildConfigField`
 * entries in `espresso-notify/build.gradle.kts` (AND-4 / #818).
 */
public object EspressoNotify {

    /**
     * SDK version string, sent on every request as `X-Espresso-SDK: android/<version>`.
     *
     * It is defined once, as `espressoSdkVersion` in `gradle.properties`, which `build.gradle.kts` hands to the generated
     * `BuildConfig.SDK_VERSION` and to the Maven version; `SdkVersionTest` asserts the two agree.
     */
    @JvmField
    public val version: String = com.espressonotify.android.BuildConfig.SDK_VERSION

    /**
     * The application context, kept from [initialize] for what the SDK does outside a call of the app (opening a link,
     * showing a notification for a message delegated by the app's own service). `null` before [initialize] and after [destroy].
     */
    @Volatile
    internal var applicationContext: Context? = null
        private set

    /**
     * Where the FCM token comes from. Firebase in production; a unit test swaps it, because Firebase cannot start under
     * Robolectric without a `google-services.json`.
     */
    @Volatile
    internal var fcmTokenGetter: FcmTokenGetter = FirebaseFcmTokenGetter

    /**
     * Where the deletion of the FCM token goes: Firebase in production; a unit test swaps it. The SDK deletes the token when the
     * server confirmed the erase of the device (`wipeLocalData`, `forgetDevice`), so the next register starts a new device with a
     * new token.
     */
    @Volatile
    internal var fcmTokenDeleter: FcmTokenDeleter = FirebaseFcmTokenDeleter

    /**
     * The retry policy the initializer that takes a test scope wires into `register` and `identify`: a single try, unless a test
     * sets another (a policy that does not sleep). Production initialization always uses [RetryPolicy.Default]. Cleared by
     * [destroy].
     */
    @Volatile
    internal var testRetryPolicy: RetryPolicy? = null

    /**
     * A request signer a test sets to see which requests carry the signature of the foreground transport (Robolectric has no
     * Android Keystore for the real one). Used instead of the Keystore signer when set; cleared by [destroy].
     */
    @Volatile
    internal var testRequestSigner: RequestSigner? = null

    /**
     * The Play Integrity provider a test gives `attest()` (a unit test has no Google Play): used instead of the real one when
     * set; cleared by [destroy].
     */
    @Volatile
    internal var testPlayIntegrity: com.espressonotify.android.attest.PlayIntegrityStandardProvider? = null

    /**
     * The signing key a test gives the Keystore signer, which has no Keystore to take it from in Robolectric: a signer with no
     * key fails closed and sends nothing. Cleared by [destroy].
     */
    @Volatile
    internal var testSigningKey: (() -> java.security.PrivateKey?)? = null

    /** The public half of [testSigningKey], which `register` sends as `signing_public_key`. Cleared by [destroy]. */
    @Volatile
    internal var testSigningPublicKey: (() -> java.security.PublicKey?)? = null

    /**
     * What a test runs in place of the deletion of the Keystore key `espresso_signing_key` (Robolectric has no Keystore): the SDK
     * drops the key when the server confirmed the erase of the device. Cleared by [destroy].
     */
    @Volatile
    internal var testDeleteSigningKey: (() -> Unit)? = null

    /** Drops the signing key: the key of the device that was erased on the server has no use, and the next device makes its own. */
    internal fun dropSigningKey() {
        val test = testDeleteSigningKey
        if (test != null) runCatching { test() } else com.espressonotify.android.security.deleteSigningKey()
    }

    /** Guards [initialize] so a second call is a no-op (idempotent). */
    private val started = AtomicBoolean(false)

    /** Test seam: an SDK started with an injected scope uses the durable queue, as an app does; cleared by [destroy]. */
    @Volatile
    internal var testDurableQueue: Boolean = false

    /**
     * The active configuration, or `null` before [initialize] / after [destroy].
     *
     * `@Volatile` for cross-thread visibility — [initialize] may be called from any thread,
     * while framework callbacks (FCM service, lifecycle observer) read it from the main
     * thread or background dispatchers.
     */
    @Volatile
    internal var config: EspressoConfig? = null
        private set

    /** Internal collaborators wired by [initialize]. `null` before init / after [destroy]. */
    @Volatile
    private var internals: Internals? = null

    /**
     * The [Devices] facade.
     *
     * Before [initialize] (or after [destroy]) this returns [NotInitializedDevices] — a
     * safe no-op/throwing facade — rather than `null`, so callers never hit an NPE even if
     * they call `EspressoNotify.devices` before wiring the SDK (AI-10).
     */
    public val devices: Devices
        get() = internals?.devices ?: NotInitializedDevices

    /**
     * The internal [SecureStore], for SDK-internal collaborators only (e.g.
     * [com.espressonotify.android.messaging.EspressoMessagingService.onNewToken] reading/writing
     * the last-seen push token during FCM token rotation). `null` before [initialize].
     */
    @get:RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    internal val internalStore: SecureStore?
        get() = internals?.store

    /**
     * The internal [Transport], for SDK-internal collaborators only. `null` before
     * [initialize].
     */
    @get:RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    internal val internalTransport: Transport?
        get() = internals?.transport

    /**
     * The internal [CoroutineScope] (SupervisorJob + IO) shared by all SDK-internal
     * background work (track*, lifecycle, token rotation). `null` before [initialize].
     * Cancelled by [destroy].
     */
    @get:RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    internal val internalScope: CoroutineScope?
        get() = internals?.scope

    /**
     * The internal [CategoryManager], for SDK-internal collaborators only (e.g.
     * [com.espressonotify.android.notifications.NotificationFactory.post] applying cached category
     * actions — AND-13 / #827). `null` before [initialize].
     */
    @get:RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    internal val internalCategoryManager: CategoryManager?
        get() = internals?.categoryManager

    /**
     * The internal [EventTracker], for SDK-internal collaborators that live outside the
     * [Internals] graph (e.g. [EspressoDismissReceiver] and
     * [com.espressonotify.android.messaging.EspressoMessagingService.onMessageReceived]) and need
     * to fire silent track events without going through the public [Devices] facade.
     * `null` before [initialize] / after [destroy].
     *
     * AND-16 / #830: used to wire trackReceived() and trackDismissed().
     */
    @get:RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    internal val internalEventTracker: com.espressonotify.android.events.EventTracker?
        get() = internals?.eventTracker

    /**
     * Whether the SDK may talk to the server now: it is initialized, not disabled and, when the app requires consent, consent was
     * given. The queue worker sends nothing while it is `false` (NSDK-06 AC2).
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    internal fun internalMayCommunicate(): Boolean = internals?.mayCommunicate() ?: false

    /**
     * The handler of an FCM token rotation, wired with the SDK's transport, store, device fields, signing key and consent gate
     * (NSDK-03 AC2). `null` before [initialize] / after [destroy].
     */
    @get:RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    internal val internalTokenRotationHandler: com.espressonotify.android.messaging.TokenRotationHandler?
        get() = internals?.tokenRotationHandler()

    /**
     * Consent gate for SDK-internal collaborators that bypass the [Devices] facade
     * (e.g. [com.espressonotify.android.notifications.EspressoDismissReceiver] and
     * [com.espressonotify.android.messaging.EspressoMessagingService.onMessageReceived]).
     *
     * Executes [op] immediately when consent is not required or has already been given;
     * otherwise buffers it (FIFO, bounded to 100 entries) for replay on
     * [setConsentGiven(true)].
     *
     * When called before [initialize] (internals is null) the SDK is not yet active so
     * [op] is silently dropped — the same behaviour as calling track* on
     * [NotInitializedDevices].
     *
     * AND-29 / #886: ensures trackReceived() and trackDismissed() honour the consent gate
     * even when triggered by OS callbacks (FCM service / BroadcastReceiver) that have no
     * access to [Devices].
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    internal fun internalGateOrBuffer(op: () -> Unit) {
        internals?.gateOrBuffer(op)
    }

    /**
     * The [EspressoForegroundObserver] registered when [EspressoConfig.autoTrack] is `true`,
     * or `null` when autoTrack is `false` (AND-18 / #832).
     *
     * Test-only: allows AND-18 tests to drive the observer's [EspressoForegroundObserver.onStart]
     * directly without needing to spin up [ProcessLifecycleOwner].
     *
     * `null` when autoTrack=false, before [initialize], or after [destroy].
     */
    @get:RestrictTo(RestrictTo.Scope.TESTS)
    internal val internalForegroundObserver: com.espressonotify.android.notifications.EspressoForegroundObserver?
        get() = internals?.foregroundObserverOrNull

    /**
     * Validates and stores [config], then wires every internal collaborator.
     *
     * Idempotent: once [initialize] has succeeded, subsequent calls are a no-op (the first
     * config wins) until [destroy] is called. Validation ([validateProjectId]) still runs
     * synchronously on every call so a second call with an invalid key still throws —
     * validation is cheap and callers should not be surprised by a swallowed throw.
     *
     * @param context Android context. The application context is captured internally
     *                ([Context.getApplicationContext]) to avoid leaking an Activity.
     * @param config  Immutable SDK configuration.
     * @throws IllegalArgumentException if [EspressoConfig.projectId] is a secret key (`sk_`)
     *         or empty (see [validateProjectId]), or if [EspressoConfig.baseUrl] is not `https` in an app that is not
     *         debuggable (NSDK-07 AC10).
     */
    public fun initialize(context: Context, config: EspressoConfig) {
        validateProjectId(config.projectId, config.logLevel)
        validateBaseUrl(config.baseUrl, isDebuggable(context))

        if (!started.compareAndSet(false, true)) return

        this.config = config
        applicationContext = context.applicationContext
        internals = Internals.create(context.applicationContext, config)
        EspressoLogger.sdkLog(LogLevel.INFO, "EspressoNotify", "initialized, version $version")
    }

    /**
     * Test-only overload that accepts an injected [CoroutineScope].
     *
     * Use this from `@Before` test setup to pass a [kotlinx.coroutines.test.TestScope]
     * (backed by [kotlinx.coroutines.test.UnconfinedTestDispatcher]) so that fire-and-forget
     * `scope.launch {}` calls inside [EventTracker] and [LifecycleRecorder] run eagerly on the
     * calling coroutine — eliminating the real-thread timing race that makes DF-5/DF-6/DF-7
     * structurally reliant on MockWebServer's default timeout rather than deterministic
     * coroutine completion.
     *
     * Internal: the tests of this module reach it, an app cannot (NSDK-08 AC9).
     */
    internal fun initialize(context: Context, config: EspressoConfig, testScope: CoroutineScope) {
        validateProjectId(config.projectId, config.logLevel)
        validateBaseUrl(config.baseUrl, isDebuggable(context))

        if (!started.compareAndSet(false, true)) return

        this.config = config
        applicationContext = context.applicationContext
        internals = Internals.create(context.applicationContext, config, testScope, retry = testRetryPolicy ?: RetryPolicy.None)
        EspressoLogger.sdkLog(LogLevel.INFO, "EspressoNotify", "initialized, version $version")
    }

    /**
     * Calls [listener] for every tap on a notification of the SDK or on one of its action buttons, with the id, the payload,
     * the `url`, the `actionId` (`null` for a tap on the notification itself) and the text typed into a text-input action
     * (NSDK-05 AC1, AC3). Returns a handle: `close()` removes the listener.
     *
     * A tap on the notification is delivered when the app hands the Activity's Intent to
     * [com.espressonotify.android.notifications.NotificationTapHandler.handle] (`onCreate` and `onNewIntent`); a tap on an
     * action button is delivered by the SDK's own receiver. A tap that happened while no listener existed (the one that
     * launched the app) is delivered once, to the first listener registered. A listener's exceptions are swallowed: they
     * never reach the tracking. To let the SDK also open the `url`, see [EspressoConfig.handleDeepLinks].
     *
     * Safe to call before [initialize].
     */
    public fun onNotificationOpened(listener: com.espressonotify.android.notifications.NotificationOpenedListener): AutoCloseable =
        com.espressonotify.android.notifications.NotificationOpenDispatcher.register(listener)

    /**
     * Calls [listener] for every silent push: a data-only push with neither title nor body. The SDK posts no notification for
     * it and reports no `received`; the app gets the notification id and the data map. Returns a handle: `close()` removes
     * the listener.
     *
     * A silent push that arrives while no listener is registered (the push started the process before the app registered one)
     * is kept in memory, at most 10 of them for at most 60 s, and handed in arrival order to the first listener registered;
     * a listener registered later gets none of them. A message id is delivered once; nothing is written to disk, so delivery
     * is best effort. A listener's exceptions are swallowed and logged with the code `silent_listener_error`.
     *
     * Safe to call before [initialize].
     */
    public fun onSilentPush(listener: com.espressonotify.android.notifications.SilentPushListener): AutoCloseable =
        com.espressonotify.android.notifications.SilentPushDispatcher.register(listener)

    /**
     * Decides, push by push, how a visible push shows while the app is in the foreground. [hook] is called synchronously for
     * each such push, before it is posted, with its id, title, body and data; the options it returns replace
     * [EspressoConfig.foregroundPresentation] for that push, and `null` suppresses it (nothing is posted, `received` is still
     * reported once). A hook that throws leaves the default in force and logs `foreground_hook_error` once. In the
     * background the hook is not called and the push shows in full.
     *
     * One hook at a time: a new call replaces the old one. Returns a handle: `close()` removes the hook and restores the
     * default. Safe to call before [initialize].
     */
    public fun onForegroundNotification(
        hook: (com.espressonotify.android.notifications.EspressoForegroundNotification) -> com.espressonotify.android.notifications.EspressoForegroundPresentation?,
    ): AutoCloseable = com.espressonotify.android.notifications.ForegroundHook.register(hook)

    /**
     * Sets the number the SDK's notifications carry (`Notification.setNumber`), which a launcher that shows a count on the app
     * icon reads. The notifications already in the shade are updated silently. Best effort: Android has no API for the icon
     * itself, so a launcher that only draws a dot, or sums the notifications, shows no number. A negative [count] is ignored
     * and one warning is logged; `0` clears it. Only the notifications of the SDK are touched, never those of your app.
     * Never throws.
     */
    public fun setBadgeCount(count: Int) {
        com.espressonotify.android.notifications.BadgeController.setCount(applicationContext, count)
    }

    /** Sets the badge of the SDK's notifications to 0, the same as `setBadgeCount(0)`. Never throws. */
    public fun clearBadge() {
        com.espressonotify.android.notifications.BadgeController.clear(applicationContext)
    }

    /**
     * Creates a notification channel of your app, so a push can name it with `channel_id` (Android 8 and up; below it there are
     * no channels and the call does nothing). A channel that exists is never changed: a second call with the same [id] and other
     * settings leaves the first channel as it is, because the person owns its importance, sound and name once it is created.
     * To ship other settings, use a new id (for example `alerts_v2`). A push that names a channel the device does not have is
     * shown on the SDK's default channel.
     *
     * Safe to call before [initialize]. Never throws.
     *
     * @param id          The channel id, as a push names it in `channel_id`. Blank is refused.
     * @param name        The name the person sees in the settings of the app. Blank is refused.
     * @param importance  One of the `NotificationManager.IMPORTANCE_*` constants.
     * @param description The text under the name in the settings of the app, or `null`.
     * @return `true` when this call created the channel; `false` when it already existed or nothing was created.
     */
    @JvmOverloads
    public fun createChannel(context: Context, id: String, name: String, importance: Int, description: String? = null): Boolean =
        ChannelManager.createChannel(context, id, name, importance, description)

    /**
     * For an app that has its own `FirebaseMessagingService`: call it from `onMessageReceived` to let the SDK show the push
     * and report `received` (NSDK-03 AC11, G-S10). It shows what the backend sent (title, body, image, action buttons,
     * channel), stays silent for a push with neither title nor body, and reads the `notification` block of a push sent to a
     * token registered by the React Native SDK.
     *
     * ```kotlin
     * class AppMessagingService : FirebaseMessagingService() {
     *     override fun onMessageReceived(message: RemoteMessage) {
     *         if (!EspressoNotify.onMessageReceived(message)) { /* the app's own pushes */ }
     *     }
     *     override fun onNewToken(token: String) { EspressoNotify.onNewToken(token) }
     * }
     * ```
     * The app must also remove the SDK's own service from the merged manifest
     * (`<service android:name="com.espressonotify.android.messaging.EspressoMessagingService" tools:node="remove" />`),
     * or FCM may deliver the same message to both.
     *
     * Never throws. Needs [initialize] to have run (it has not in a process FCM woke before `Application.onCreate`: the
     * message is then not handled).
     *
     * @return `true` when the message is an Espresso push (it carries a notification id), shown or silent; `false` when it
     *         is not, or the SDK is not initialized: the app handles it.
     */
    public fun onMessageReceived(message: com.google.firebase.messaging.RemoteMessage): Boolean =
        try {
            val context = applicationContext
            if (context == null) {
                EspressoLogger.sdkLog(LogLevel.WARN, "EspressoNotify", "a message was not handled: call EspressoNotify.initialize first")
                false
            } else {
                com.espressonotify.android.messaging.EspressoMessagingDelegate.onMessageReceived(context, message)
            }
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
            false
        }

    /**
     * For an app that has its own `FirebaseMessagingService`: call it from `onNewToken` so the SDK registers the new token
     * (and reaps the old one) with the backend (NSDK-03 AC11, G-S10). A no-op before [initialize]. Never throws.
     */
    public fun onNewToken(token: String) {
        try {
            com.espressonotify.android.messaging.EspressoMessagingDelegate.onNewToken(token)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * The status of the notification permission: [PermissionStatus.GRANTED], [PermissionStatus.DENIED] when the user was asked
     * and refused, [PermissionStatus.UNDETERMINED] when never asked (NSDK-05 AC4). Below Android 13 there is no runtime
     * permission and the status is always GRANTED. [PermissionStatus.UNDETERMINED] before [initialize].
     */
    public fun permissionStatus(): PermissionStatus {
        val context = applicationContext ?: return PermissionStatus.UNDETERMINED
        return try {
            PermissionApi.status(context, PermissionApi.storeFor(context))
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
            PermissionStatus.UNDETERMINED
        }
    }

    /**
     * Asks the user for the notification permission (POST_NOTIFICATIONS on Android 13 and up) and reports the answer to
     * [onResult]. It can be called at any moment of the [activity]'s life. When the system does not ask (below Android 13, an
     * app that targets below 33, or the permission is already granted) [onResult] is called at once with the current status.
     * Never throws.
     */
    @JvmOverloads
    public fun requestPermission(activity: androidx.activity.ComponentActivity, onResult: ((PermissionStatus) -> Unit)? = null) {
        try {
            PermissionApi.request(activity, PermissionApi.storeFor(activity), onResult)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * [requestPermission] for an activity that is not a `ComponentActivity`, such as the default activity of a Flutter app. The
     * prompt goes through `Activity.requestPermissions`, so the host must forward the result of its own
     * `onRequestPermissionsResult` to [onRequestPermissionsResult] (a framework that owns the activity, such as the Flutter
     * plugin, does it for the app). [onResult] gets the status when the answer arrives, or at once when the system does not ask.
     * A second call while a prompt is on screen waits for that prompt. Never throws.
     */
    @JvmOverloads
    public fun requestPermission(activity: android.app.Activity, onResult: ((PermissionStatus) -> Unit)? = null) {
        try {
            PermissionApi.requestWithActivity(activity, PermissionApi.storeFor(activity), onResult)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * Hands the SDK the result of a prompt that [requestPermission] showed for a plain `Activity`: call it from
     * `onRequestPermissionsResult` with the same arguments. It remembers that the user was asked, so a refusal reads
     * [PermissionStatus.DENIED] and never [PermissionStatus.UNDETERMINED], and tells the callback of the request. Returns `true`
     * when the result was the answer to this SDK's prompt, `false` for any other request code. Never throws.
     */
    public fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray): Boolean {
        return try {
            PermissionApi.onActivityResult(requestCode, permissions, grantResults)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
            false
        }
    }

    /** Opens the system screen where the user turns the notifications of this app on or off. Never throws. */
    public fun openNotificationSettings(context: Context) {
        PermissionApi.openSettings(context)
    }

    /**
     * Reports a business event of your app ("signed_up", "order.completed") to Espresso Notify. It drives journeys (event
     * triggers, waits and goals) and is never counted on a notification (NSDK-04 AC8). The name is 1 to 64 letters, digits, `_`,
     * `.`, `:` or `-`, starting with a letter or a digit; the six names of the delivery lifecycle (`opened`, `clicked`,
     * `received`, `dismissed`, `converted`, `app_opened`) are refused. An invalid name sends nothing and reaches
     * [EspressoConfig.onError] as an [IllegalArgumentException].
     *
     * The event is queued with a unique `event_id`, so a retry after a lost answer does not count twice. Silent: it never throws,
     * like the other track calls. Safe to call before [initialize] (it does nothing).
     */
    public fun trackEvent(name: String) {
        try {
            internals?.trackEvent(name)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * Reports that the user did what a notification was sent for (bought, signed up): the `converted` event, which adds to the
     * conversion count of notification [notificationId]. It carries no amount: the server ignores one, and revenue is reported
     * from your server with the secret key on `POST /v1/conversions` (a secret key never goes into an app). The id is the
     * numeric id of the notification, a positive integer in digits; anything else sends nothing and reaches
     * [EspressoConfig.onError] as an [IllegalArgumentException]. Silent: it never throws.
     */
    public fun trackConversion(notificationId: String) {
        try {
            internals?.trackConversion(notificationId)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * Reports that notification [notificationId] reached the device: the `received` event. The SDK already reports it for every
     * push it draws itself, so call this only for a push your app handles on its own (with [EspressoConfig.autoTrack] off, or a
     * message the SDK did not draw). It is reliable only for a data-only message sent with high priority; Doze and App Standby
     * may delay delivery, so the count can fall short. Silent: it never throws, waits in the offline queue when the network
     * fails, and sends nothing while the SDK is disabled or waits for consent. Safe to call before [initialize] (it does nothing).
     */
    public fun trackReceived(notificationId: Long) {
        try {
            internals?.trackReceived(notificationId)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * Reports that the user dismissed notification [notificationId] (swiped it away or cleared the shade): the `dismissed`
     * event. The SDK already reports it for every notification it draws, so call this only for a notification your app handles
     * on its own. A tap is [Devices.trackOpen], not this. Silent: it never throws, waits in the offline queue when the network
     * fails, and sends nothing while the SDK is disabled or waits for consent. Safe to call before [initialize] (it does nothing).
     */
    public fun trackDismissed(notificationId: Long) {
        try {
            internals?.trackDismissed(notificationId)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * Sends the events the offline queue holds now, whatever their wait (a backoff or a spread), and returns when the pass ends.
     * Events the server cannot take stay queued with their wait; the ones it refuses for good are dropped. It sends nothing
     * while the SDK is disabled or waits for consent, or while a switch of user is under way. Never throws; a no-op before [initialize].
     */
    public suspend fun flush() {
        val i = internals ?: return
        val context = applicationContext ?: return
        try {
            i.flush(context)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * How many events wait in the offline queue and how many it gave up on ([QueueStats]). Reads the queue file, so it runs on
     * the IO dispatcher. Zero events before [initialize]. Never throws.
     */
    public suspend fun queueStats(): QueueStats {
        val context = applicationContext ?: return QueueStats(0, 0)
        return try {
            kotlinx.coroutines.withContext(Dispatchers.IO) { QueueStats(com.espressonotify.android.events.EventQueue(context).size(), com.espressonotify.android.events.EventQueue.dropped()) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
            QueueStats(0, 0)
        }
    }

    /**
     * The notification preferences of the user of this device: for each category the user opted out of (or back into), the
     * category identifier and `true` when opted out (NSDK-06 AC1, `POST /v1/preferences/query`). The server only answers for a
     * device that is linked to that user, so identify the device (or register it with a user) first.
     *
     * [externalId] is optional: without it the call uses the user of the device. [identityToken] is the signed token that proves
     * the user, for a project that verifies identity; without it the SDK sends the token it kept for the user, and when the server
     * says it expired it asks [EspressoConfig.identityTokenProvider] for a new one, once. **Throws** on any failure, like the other
     * calls that change or read the identity: [IllegalStateException] when the SDK is not initialized, is disabled, waits for
     * consent, has no push token or no user to ask for; a typed [com.espressonotify.android.transport.EspressoHttpException] for
     * an answer that is not 2xx (such as 403 `device_mismatch`).
     */
    public suspend fun getPreferences(externalId: String? = null, identityToken: String? = null): Map<String, Boolean> =
        (internals ?: throw notInitialized("getPreferences")).preferences.get(externalId, identityToken)

    /**
     * Writes the notification preferences of the user of this device (NSDK-06 AC1, `POST /v1/preferences`): a category mapped to
     * `true` stops receiving sends of that category, `false` puts the user back in it. 1 to 50 preferences per call, each
     * category identifier 1 to 64 UTF-8 bytes; anything else throws [IllegalArgumentException] before the call. Returns how many
     * preferences the server updated. [externalId], [identityToken] and the failures are those of [getPreferences].
     */
    public suspend fun setPreferences(preferences: Map<String, Boolean>, externalId: String? = null, identityToken: String? = null): Int =
        (internals ?: throw notInitialized("setPreferences")).preferences.set(preferences, externalId, identityToken)

    /**
     * Proves to the backend that this is the genuine app on a genuine device (NSDK-07 AC5): it asks the server for a challenge,
     * gets a Play Integrity standard token whose `requestHash` is the SHA-256 of the challenge and the device id, and sends it
     * with `provider: "play-integrity-standard"`. Register the device first. Needs Google Play services and the Firebase
     * project of the app linked to it in the Play Console; the project must have its Android package and Google service
     * account saved in the dashboard.
     *
     * **Throws** on any failure, like the other calls that change the identity: [IllegalStateException] when the SDK is not
     * initialized, disabled, waiting for consent or has no push token; [com.espressonotify.android.attest.AttestationUnavailableException]
     * (an [IllegalStateException]) when this device cannot attest now, before anything is sent, so the project's
     * `attestation_mode` decides what the next request meets (`soft` accepts and flags it, `hard` refuses it); a typed
     * [com.espressonotify.android.transport.EspressoHttpException] for an answer that is not 2xx (such as 401
     * `attestation_failed` or 503 `attestation_provider_unavailable`).
     *
     * @return the [com.espressonotify.android.attest.AttestationResult] the server answered.
     */
    public suspend fun attest(): com.espressonotify.android.attest.AttestationResult =
        (internals ?: throw notInitialized("attest")).attestation.attest()

    private fun notInitialized(operation: String) = IllegalStateException(
        "[espresso-notify] EspressoNotify.initialize(context, config) must be called before $operation()",
    )

    /**
     * Turns the SDK back on after [disableSDK], also after the app restarted, and clears the stored opt-out. It registers a push
     * token that FCM handed over meanwhile. Consent is not given again: with `requireConsent` the app still calls
     * [setConsentGiven] (`true`). Safe to call before [initialize] and when the SDK is not disabled. Never throws (D18).
     */
    public fun enableSDK() {
        try {
            internals?.enable()
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * Sets the user's GDPR/LGPD consent status (AND-29 / #886 / D13).
     *
     * When [given] is `true`:
     *  - All buffered operations (track*, recordLifecycle, register, identify, etc.) that
     *    were queued while [EspressoConfig.requireConsent] was `true` and consent was absent
     *    are replayed in order on the caller thread (via the SDK's internal scope).
     *  - The consent flag is persisted to [SecureStore] (`"consent_given"` key) so it
     *    survives process death and is read back on the next [initialize].
     *  - Subsequent calls flow through normally without buffering.
     *  - A push token that FCM handed over while consent was missing is registered now, in the same session (it was held in
     *    memory only, never stored or sent before).
     *
     * When [given] is `false` and [EspressoConfig.requireConsent] is `true`:
     *  - The SDK returns to the gated (buffering) state.
     *  - The persisted consent flag is removed from [SecureStore].
     *
     * Safe to call before [initialize] (no-op). Never throws (D18).
     */
    public fun setConsentGiven(given: Boolean) {
        try {
            internals?.setConsentGiven(given)
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * Returns a diagnostic snapshot of SDK state — for support/debugging only.
     *
     * **Never exposes [EspressoConfig.projectId]** (or any other secret-shaped value) —
     * only coarse-grained booleans/enums (AI-12). The keys start with the shared set of `sdk-parity/constants.json`
     * (`capabilities.keys`), the one the iOS and React Native reports carry too: `initialized`, `provider`, `autoTrack`,
     * `requireConsent`, `consentGiven`, `logLevel`, `pinningActive` (certificate pinning is on), `signingEnabled`
     * (`EspressoConfig.signingEnabled`) and `sdkVersion` ([version]).
     */
    public fun capabilities(): Map<String, Any?> {
        val cfg = config
        val consentGivenNow = internals?.consentGiven?.get() ?: false
        return mapOf(
            "initialized" to (cfg != null),
            "provider" to (cfg?.provider?.name ?: Provider.FCM.name),
            "autoTrack" to (cfg?.autoTrack ?: false),
            "requireConsent" to (cfg?.requireConsent ?: false),
            "consentGiven" to consentGivenNow,
            "logLevel" to (cfg?.logLevel?.name ?: LogLevel.ERROR.name),
            "pinningActive" to EspressoPinning.hasPinning(),
            "signingEnabled" to (cfg?.signingEnabled ?: false),
            "sdkVersion" to version,
        )
    }

    /**
     * Stops all data collection and sending — equivalent to revoking consent and blocking
     * all future SDK operations silently (AND-30 / #887 / D13).
     *
     * After this call:
     *  - All buffered/pending track* and lifecycle calls are dropped.
     *  - Subsequent calls on [EspressoNotify.devices] are silently no-oped (no throws, no network).
     *  - The SDK remains "initialized" (so callers do not get NPEs) but is inert until [enableSDK].
     *  - The choice is stored (encrypted) and holds after the app restarts: nothing is sent, not even the queue of an earlier
     *    launch, and the calls that change the device throw, until [enableSDK]. An erase ([wipeLocalData], [forgetDevice]) keeps it.
     *  - A push token FCM hands over while the SDK is off is held in memory and registered by [enableSDK].
     *
     * Internally delegates to [setConsentGiven(false)] to revoke consent and sets the
     * SDK-disabled flag so even non-consent-gated paths (e.g. autoTrack=false callers that
     * never opted into requireConsent) are blocked.
     *
     * Safe to call before [initialize] (no-op). Never throws (D18).
     */
    public fun disableSDK() {
        try {
            internals?.disable()
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * Clears what the SDK stored for the user on the phone at once, then erases the device on the server in one request
     * (AND-30 / #887 / D13, NPA-54).
     *
     * Clears at once:
     *  - The [SecureStore] keys of the user: `signing_secret`, `external_id` and its name and identity proof, `perm_status`,
     *    `categories`, `consent_given`. The stored `device_id` and `push_token` stay, with the Keystore signing key (see below).
     *  - The [com.espressonotify.android.events.EventQueue] durable file (all pending offline events), and the scheduled drain.
     *  - What the running SDK holds in memory: the identified user, the consent, the operations that waited for consent
     *    (NSDK-06 AC3: no identity, token or queued event stays on the device).
     *
     * Then it makes ONE attempt to erase the device on the server: `DELETE /v1/devices` with the old `device_id` only, signed with
     * the current key when [EspressoConfig.signingEnabled] is on, and with the identity token the SDK held for the old user (read
     * before the wipe, kept in memory for this call and never stored or logged). It never sends the erase a second time: not at the
     * next [initialize], not before a register.
     *
     *  - When the server answers 204, or 404 `not_found`, the SDK drops the signing key, the device id and the push token and
     *    deletes the FCM token, and the next register starts a new device with a new id, key and token.
     *  - Any other answer, a timeout or no network leaves the device id, the signing key and the push token as they are and logs
     *    one warning: the device is still on the server. Remove it from your backend with the secret key (`DELETE /v1/devices`) or
     *    in the dashboard.
     *
     * The call returns at once and never throws; the erase runs on the SDK's scope, so a register called right after it goes out
     * after the answer. The opt-out of [disableSDK] is kept. For an erase that must fail loudly, call [forgetDevice]. Before
     * [initialize] there is no transport, so only the local data goes (the device id and the signing key with it).
     *
     * Safe to call before or after [initialize]. Never throws (D18).
     *
     * @param context Android context — used to resolve the EventQueue file path and the
     *                SharedPreferences backing store. Application context is captured internally.
     */
    public fun wipeLocalData(context: Context) {
        try {
            val appContext = context.applicationContext
            val i = internals
            // What the wipe is about to lose and the erase needs, read first: the identity token lives in memory for that call only.
            val held = i?.heldBeforeWipe()
            wipeLocalFiles(appContext)
            if (i != null && held != null) {
                i.wipeLocalData(held)
            } else {
                // No transport before initialize: nothing to erase on the server, so the id goes with its key.
                dropSigningKey()
            }
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /**
     * The local files and stores of the SDK: the [SecureStore], the event queue and its scheduled drain. The state the running SDK
     * holds in memory is cleared through [Internals.eraseLocalState], which also writes back what an erase keeps.
     */
    private fun wipeLocalFiles(appContext: Context) {
        // Wipe SecureStore (EncryptedSharedPreferences + fallback plain prefs).
        com.espressonotify.android.storage.SharedPreferencesSecureStore(appContext).wipe()
        // Clear the EventQueue durable file.
        com.espressonotify.android.events.EventQueue(appContext).clear()
        // A drain of the queue that was already scheduled has nothing left to send.
        runCatching { androidx.work.WorkManager.getInstance(appContext).cancelAllWorkByTag(com.espressonotify.android.events.EventQueueWorker.TAG) }
    }

    /**
     * GDPR Art.17 / LGPD Art.18-VI right-to-erasure: hard-deletes the device record on the
     * backend and then wipes all local SDK data (AND-30 / #887 / SH-14 / D13).
     *
     * Steps:
     *  1. Calls `DELETE /v1/devices` with `push_token` and/or `device_id` in the body.
     *  2. On success (204, or 404), clears the local storage and the event queue, and drops the signing key, the device id and the
     *     push token (the FCM token is deleted too): the server deleted the key it held for the id, so the next register starts a
     *     new device. It sends no second erase.
     *
     * **Throws** on any non-2xx response other than 404 (per SH-5 contract for erasure operations —
     * failures must surface to the caller so they can inform the user), and then clears nothing. A 404 means the server
     * no longer knows the device: the local data is still cleared (NSDK-03 AC8).
     *
     * Safe to call before [initialize] — will skip the network call (no-op local wipe only)
     * since there is no active transport.
     *
     * @param context Android context — used for the local cleanup, as in [wipeLocalData].
     * @param identityToken The signed token that proves the user's identity, for a project that verifies it (see
     *                     [DeviceUser.identityToken]): sent as `identity_token`; without it the SDK sends the token it kept for the
     *                     user, and a project that verifies identity answers 400 or 403 when there is none. An expired one is
     *                     renewed once through [EspressoConfig.identityTokenProvider].
     * @param externalId   The user to ask the provider for. Without it, the identified user. Pass it when the app restarted and
     *                     the SDK has no identified user to renew the token for.
     * @throws com.espressonotify.android.transport.EspressoHttpException if the backend returns a non-2xx status code other than 404.
     */
    public suspend fun forgetDevice(context: Context, identityToken: String? = null, externalId: String? = null) {
        val i = internals
        if (i == null) {
            // Not initialized — at minimum wipe local data.
            wipeLocalData(context)
            return
        }
        i.forgetDevice(identityToken, externalId)
        // The erase answered 204 or 404: the local half of the wipe and the confirmed branch, never the keep branch and never a
        // second erase (the server deleted the key row of the id, so a kept id and key would be refused on the next register).
        try {
            wipeLocalFiles(context.applicationContext)
            i.eraseLocalState()
            i.dropDevice()
        } catch (t: Throwable) {
            EspressoLogger.reportError("EspressoNotify", t, config?.onError)
        }
    }

    /** Returns when the erase attempt of a [wipeLocalData] that is under way has its answer; a test waits on it. */
    internal suspend fun settleDeviceErase() {
        internals?.settleDeviceErase()
    }

    /** Returns when the attempt that releases an unlink mark, started at initialize or when the gates opened, has its answer. */
    internal suspend fun settleUnlink() {
        internals?.settleUnlink()
    }

    /**
     * Tears down the SDK: unregisters the foreground observer, cancels the internal
     * coroutine scope, and clears [config]/internal collaborators so a subsequent
     * [initialize] re-wires everything from scratch.
     *
     * Safe to call before [initialize] (no-op) and safe to call multiple times.
     */
    public fun destroy() {
        internals?.destroy()
        internals = null
        config = null
        applicationContext = null
        testRetryPolicy = null
        testRequestSigner = null
        testSigningKey = null
        testSigningPublicKey = null
        testDeleteSigningKey = null
        testPlayIntegrity = null
        testDurableQueue = false
        EspressoPinning.resetPolicy()
        com.espressonotify.android.notifications.NotificationOpenDispatcher.clear()
        com.espressonotify.android.notifications.SilentPushDispatcher.clear()
        com.espressonotify.android.notifications.ForegroundHook.clear()
        com.espressonotify.android.notifications.BadgeController.reset()
        started.set(false)
    }

    /**
     * Resets all singleton state, for test isolation only.
     *
     * Equivalent to [destroy] but explicitly named for test `@Before`/`@After` hooks so
     * production call sites never need to reach for "reset" semantics. It also forgets what lives as long as the process (the
     * start check of the unlink mark, a user switch under way), so the next [initialize] is a new run of the app.
     */
    internal fun reset() {
        destroy()
        PermissionApi.resetPending()
        com.espressonotify.android.device.IdentityStateMachine.armStartUp()
        com.espressonotify.android.events.EventQueue.resetSwitch()
    }

    /**
     * Validates a candidate `projectId` before any network call.
     *
     * Mirrors `validateProjectId` (`index.ts:874-886`, RN SDK symbol):
     *  - Empty/blank → **throws** (a blank key can never be a valid `pk_`).
     *  - Starts with `pk_` → always **passes** (a confirmed public key is never treated as
     *    secret-shaped, even if it happens to contain the substring `secret` — e.g. a
     *    randomly-generated suffix). No further checks are applied once `pk_` is confirmed.
     *  - Otherwise, starts with `sk_` (the secret-key prefix and format: `sk_<mode>_` and the bare `sk_`) → **throws** — a
     *    secret key must never be embedded in a client/native binary. The word `secret` elsewhere in a key is not a reason to refuse it.
     *  - Otherwise (not empty, not `sk_`, not `pk_`-prefixed) → **warns** via
     *    the SDK logger (at [LogLevel.WARN]) but does not throw — unusual but not necessarily invalid (e.g. a
     *    differently-prefixed key scheme in a future API version).
     *
     * @throws IllegalArgumentException on empty or secret-shaped input.
     */
    /**
     * Refuses a [baseUrl] that is not `https` unless the app is [debuggable] (NSDK-07 AC10): a release build never sends the
     * project key, the push token or the identity over plain `http`.
     *
     * @throws IllegalArgumentException in a release build when [baseUrl] does not start with `https://`.
     */
    internal fun validateBaseUrl(baseUrl: String, debuggable: Boolean) {
        if (!debuggable && !baseUrl.startsWith("https://", ignoreCase = true)) {
            throw IllegalArgumentException(
                "[espresso-notify] invalid baseUrl: it must use https in a release build (plain http is allowed only in a debuggable app).",
            )
        }
    }

    /** Whether the app that hosts the SDK is debuggable (the `debuggable` flag of its manifest): the only place plain `http` may be used. */
    internal fun isDebuggable(context: Context): Boolean =
        (context.applicationContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    internal fun validateProjectId(id: String, logLevel: LogLevel = LogLevel.ERROR) {
        if (id.isBlank()) {
            throw IllegalArgumentException(
                "[espresso-notify] invalid projectId: projectId must not be empty. Use the public key (pk_...).",
            )
        }
        // A confirmed pk_ key is never secret-shaped, regardless of its suffix contents.
        if (id.startsWith("pk_")) return

        if (id.startsWith("sk_")) {
            throw IllegalArgumentException(
                "[espresso-notify] invalid projectId: this is a secret key (sk_). A secret key belongs on your server, never in an app. " +
                    "Use the public key (pk_) instead: copy it in the dashboard, under your project, API keys.",
            )
        }
        EspressoLogger.log(LogLevel.WARN, "EspressoNotify", "projectId does not start with pk_: unusual for a client SDK", logLevel)
    }
}

// =============================================================================
// Internals — wires every collaborator behind the public facade
// =============================================================================

/**
 * Holds every internal collaborator created by [EspressoNotify.initialize] and implements
 * [Devices] by delegating to them.
 *
 * Extracted from [EspressoNotify] so the singleton object itself stays a thin facade and so
 * [destroy] has a single owner of teardown (cancel the scope, unregister observers).
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal class Internals private constructor(
    private val config: EspressoConfig,
    internal val store: SecureStore,
    internal val transport: Transport,
    internal val scope: CoroutineScope,
    // AND-18: tracks whether `scope` was SDK-created (should be cancelled on destroy) vs
    // externally injected by tests (must NOT be cancelled — the test owns its lifecycle).
    private val ownedScope: Boolean,
    private val registrar: DeviceRegistrar,
    private val identityManager: DeviceIdentityManager,
    // Renews an expired identity token once for every call that carries it (JWT-25); shared with the manager, the preferences,
    // the erasure and the token rotation, so calls of one user that expire together share one provider call.
    private val identityTokens: IdentityTokenRenewal,
    // AND-19: full identity state machine — orchestrates identify/unregister/lifecycle.
    // identityStateMachine.identify() and .logout() replace the bare DeviceIdentityManager
    // delegation for DevicesImpl.identify() and DevicesImpl.unregister() so that lifecycle
    // events are actually emitted (was dead code — identityManager never fired lifecycle).
    private val identityStateMachine: IdentityStateMachine,
    private val deviceInfoCollector: DeviceInfoCollector,
    private val playIntegrity: PlayIntegrityStandardProvider,
    // True in production: the Play Integrity provider is prepared in the background once the SDK may communicate.
    private val prepareIntegrityInBackground: Boolean = false,
    private val lifecycleRecorder: LifecycleRecorder,
    internal val eventTracker: EventTracker,
    internal val categoryManager: CategoryManager,
    // AND-18: null when autoTrack=false; non-null when autoTrack=true (registered at init).
    internal val foregroundObserverOrNull: EspressoForegroundObserver?,
    // NSDK-04 AC3: replays the queue at start and at each foreground; independent of autoTrack.
    private val queueDrainTrigger: QueueDrainTrigger,
    private val fcmProvider: FcmProvider,
    // AND-29: consent state. Initialized from SecureStore at create() time.
    internal val consentGiven: AtomicBoolean,
    // AND-29: the calls held while consent is missing; a user switch deletes the previous user's (NPA-58).
    private val consentBuffer: ConsentBuffer,
    // AND-23: optional request signer — non-null when config.signingEnabled = true. Lazy: the device id and the Keystore key
    // are made when the first request is signed, not at initialize, because a device that waits for consent keeps nothing.
    private val signer: Lazy<KeystoreRequestSigner>? = null,
    // NSDK-03 AC5: how register and identify retry a failure that can pass.
    private val retry: RetryPolicy = RetryPolicy.Default,
    // AND-30: set by disableSDK(); shared with the foreground observer, which is built before this instance.
    internal val sdkDisabled: AtomicBoolean = AtomicBoolean(false),
) {

    /** The push token FCM handed over while the SDK was disabled or waited for consent; in memory only, registered by [enable] or [setConsentGiven]. */
    private val heldToken = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /**
     * The language the app chose with [Devices.setLanguage], normalized, or null while it chose none. It is the only value the
     * top-level `language` of a registration ever carries: the language of the device goes in `metadata.locale`
     * (`i18n/sdk-locale-contract.json`). Restored from the encrypted store at start (it is written only while the SDK may talk
     * to the server); a registration that carries none leaves the server to fill the language from `metadata.locale`.
     */
    private val chosenLanguage = java.util.concurrent.atomic.AtomicReference<String?>(
        runCatching { explicitLanguage(store.get(KEY_LANGUAGE)) }.getOrNull(),
    )

    /**
     * The app metadata of the last [Devices.register] this process made and the server accepted: from then on
     * [Devices.setLanguage] registers the device again at once with it. The user is not kept here: the new registration
     * carries the one the SDK holds now ([DeviceIdentityManager.currentExternalId], with the token kept for it). Emptied by
     * `unregister`, [forgetDevice] and [eraseLocalState], so no registration follows a logout until the app calls `register`.
     */
    private val lastRegistration = java.util.concurrent.atomic.AtomicReference<LastRegistration?>(null)

    /** NPA-19: the device id an attestation after register succeeded for in this process (a logout makes a new id) / one is running now. */
    private val attestedDevice = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val attesting = AtomicBoolean(false)

    /** The one erase attempt of `wipeLocalData` that is under way: a register waits for its answer (AD-298). */
    private val eraseGate = DeviceEraseGate()

    /** [timezone] and [locale] are the ones of the device that this registration sent (NPA-49). */
    private class LastRegistration(val metadata: Map<String, Any?>?, val timezone: String, val locale: String)

    init {
        // A switch that fails signs the user out like a logout: no registration follows it until the app calls register again.
        identityStateMachine.onUserCleared = { lastRegistration.set(null) }
    }

    /** Tells the SDK once per change of the time zone or locale of the device (NPA-49); created after the SDK is wired. */
    private var deviceChangeWatcher: DeviceChangeWatcher? = null

    /**
     * Writes the language the app chose to the encrypted store, or removes it, only while the SDK may talk to the server: with consent
     * missing or the SDK disabled it keeps nothing, and the choice stays in memory until a later registration writes it.
     */
    private fun persistLanguage() {
        if (!mayCommunicate()) return
        val tag = chosenLanguage.get()
        if (tag != null) store.put(KEY_LANGUAGE, tag) else store.remove(KEY_LANGUAGE)
    }

    /**
     * The device changed its time zone, or its locale while the app chose no language (NPA-49): the device registers again once with
     * the same metadata, the user the SDK holds now and what the device has now. Nothing is sent while the SDK is disabled or waits for
     * consent, for a device this process did not register (or that was logged out), or when the zone and the locale are the ones the
     * last registration sent. A failure is only logged: the next registration carries the new values.
     */
    internal suspend fun onDeviceSettingsChanged() {
        val last = lastRegistration.get() ?: return
        if (!mayCommunicate()) return
        val now = deviceInfoCollector.collect()
        val timeZoneChanged = now.timezone != last.timezone
        val localeChanged = chosenLanguage.get() == null && now.language != last.locale
        if (!timeZoneChanged && !localeChanged) return
        try {
            devices.register(user = null, metadata = last.metadata)
        } catch (t: kotlinx.coroutines.CancellationException) {
            throw t
        } catch (t: Throwable) {
            EspressoLogger.sdkLog(LogLevel.INFO, "Devices", "time zone or locale resend failed; the next registration carries it (${EspressoLogger.describe(t)})")
        }
    }

    /** Starts watching the time zone and locale of the device; the registration it triggers goes through [onDeviceSettingsChanged]. */
    private fun startDeviceChangeWatcher(context: Context, debounceMs: Long) {
        deviceChangeWatcher = DeviceChangeWatcher(context, scope, debounceMs) { onDeviceSettingsChanged() }.also { it.start() }
    }

    val devices: Devices = DevicesImpl()

    /** The preferences calls of the facade (NSDK-06 AC1); they obey the same gate as register and identify. */
    val preferences: PreferencesApi = PreferencesApi(
        transport = transport,
        store = store,
        currentExternalId = { identityManager.currentExternalId },
        checkAllowed = ::checkAllowed,
        identityTokens = identityTokens,
    )

    /** `EspressoNotify.attest()` (NSDK-07 AC5); it obeys the same gate as register and identify. */
    val attestation: AttestationApi = AttestationApi(
        transport = transport,
        store = store,
        provider = playIntegrity,
        deviceId = { deviceInfoCollector.deviceId() },
        checkAllowed = ::checkAllowed,
    )

    /**
     * Guards the calls that throw (register, identify, unregister, updateMetadata, the preferences) against the two blocked
     * states: the SDK disabled by [disable], and consent required but not given. Throws [IllegalStateException] with a message
     * that names an existing method.
     */
    internal fun checkAllowed(operation: String) {
        if (sdkDisabled.get()) {
            throw IllegalStateException(
                "[espresso-notify] SDK is disabled — call EspressoNotify.enableSDK() before $operation()",
            )
        }
        if (config.requireConsent && !consentGiven.get()) {
            throw IllegalStateException(
                "[espresso-notify] Consent required before $operation() — call EspressoNotify.setConsentGiven(true) first",
            )
        }
    }

    /**
     * Updates the consent state for this [Internals] instance (AND-29 / #886).
     *
     * When [given] is `true`:
     *  1. Persists `"true"` to SecureStore under [KEY_CONSENT_GIVEN].
     *  2. Sets [consentGiven] to `true`.
     *  3. Drains [consentBuffer] in FIFO order — each buffered lambda is invoked on the
     *     caller thread synchronously.
     *
     * When [given] is `false`:
     *  1. Removes the persisted key from SecureStore.
     *  2. Sets [consentGiven] to `false` (future calls are buffered again).
     *  Note: the buffer is NOT cleared when consent is revoked — existing buffered calls
     *  remain and will be replayed on the next `setConsentGiven(true)`, unless a user switch deleted them meanwhile.
     *
     * Never throws (D18).
     */
    fun setConsentGiven(given: Boolean) {
        try {
            if (given) {
                store.putCommit(KEY_CONSENT_GIVEN, "true")
                consentGiven.set(true)
                // A language chosen while consent was missing is written now that the SDK may talk to the server.
                persistLanguage()
                if (prepareIntegrityInBackground && !sdkDisabled.get()) playIntegrity.warmUp(scope)
                // An unlink mark that waited for consent gets its attempt (NPA-57).
                identityStateMachine.attemptAtStartUp(scope)
                // A token that arrived before consent is registered now, in the same session (NSDK-03 AC3).
                registerHeldToken()
                // Drain the buffer in FIFO order.
                while (true) {
                    val op = consentBuffer.poll() ?: break
                    try { op() } catch (_: Throwable) { /* silent — D18 */ }
                }
            } else {
                store.remove(KEY_CONSENT_GIVEN)
                consentGiven.set(false)
                // With consent withdrawn the SDK keeps nothing: the choice stays in memory until consent is given again.
                store.remove(KEY_LANGUAGE)
            }
        } catch (_: Throwable) {
            // D18: never propagate
        }
    }

    /**
     * Enqueues [op] in the consent buffer if consent is required and not yet given,
     * or executes [op] immediately if the SDK should allow it through.
     *
     * Short-circuits silently when [sdkDisabled] is set (AND-30 / #887).
     *
     * The buffer is bounded to [CONSENT_BUFFER_MAX] entries. Excess entries are silently
     * dropped (oldest-first policy: new entries are dropped when the cap is reached).
     */
    internal fun gateOrBuffer(op: () -> Unit) {
        // AND-30: disableSDK() sets this flag — all ops are silently dropped.
        if (sdkDisabled.get()) return

        if (!config.requireConsent || consentGiven.get()) {
            op()
        } else {
            // If cap reached: silently drop (spec: "bounded, max 100 entries per type").
            consentBuffer.add(op)
        }
    }

    /**
     * Disables the SDK — sets [sdkDisabled] so all future gateOrBuffer calls are dropped
     * silently. Also revokes consent (AND-30 / #887 / D13). Never throws (D18).
     */
    fun disable() {
        try {
            sdkDisabled.set(true)
            // Kept in the encrypted store: the SDK stays off after a restart, and an erase does not lift it.
            store.putCommit(SecureStore.KEY_SDK_DISABLED, "true")
            // Also revoke consent so the persisted flag is cleared.
            if (config.requireConsent) {
                setConsentGiven(false)
            }
        } catch (_: Throwable) {
            // D18: never propagate
        }
    }

    /** `EspressoNotify.trackEvent`: validates the name, then queues the event through the consent gate. */
    internal fun trackEvent(name: String) {
        if (!isValidCustomEventName(name)) {
            EspressoLogger.reportError(
                "EspressoNotify",
                IllegalArgumentException(
                    "[espresso-notify] trackEvent: \"$name\" is not a valid event name and was not sent. Use 1 to 64 letters, digits, " +
                        "\"_\", \".\", \":\" or \"-\", starting with a letter or a digit, and not one of opened, clicked, received, " +
                        "dismissed, converted or app_opened.",
                ),
                config.onError,
            )
            return
        }
        gateOrBuffer { eventTracker.trackEvent(name) }
    }

    /** `EspressoNotify.trackConversion`: validates the id, then queues the `converted` event through the consent gate. */
    internal fun trackConversion(notificationId: String) {
        val id = conversionNotificationId(notificationId)
        if (id == null) {
            EspressoLogger.reportError(
                "EspressoNotify",
                IllegalArgumentException(
                    "[espresso-notify] trackConversion: \"$notificationId\" is not a notification id and was not sent. " +
                        "Pass the numeric id of the notification (a positive integer in digits).",
                ),
                config.onError,
            )
            return
        }
        gateOrBuffer { eventTracker.trackConverted(id) }
    }

    /** `EspressoNotify.trackReceived`: queues the `received` event through the consent gate. */
    internal fun trackReceived(notificationId: Long) {
        gateOrBuffer { eventTracker.trackReceived(notificationId) }
    }

    /** `EspressoNotify.trackDismissed`: queues the `dismissed` event through the consent gate. */
    internal fun trackDismissed(notificationId: Long) {
        gateOrBuffer { eventTracker.trackDismissed(notificationId) }
    }

    /** `EspressoNotify.flush`: one forced pass over the queue through the foreground transport; nothing while the SDK may not talk. */
    internal suspend fun flush(context: Context) {
        if (!mayCommunicate()) return
        EventQueueDrain(EventQueue(context), transport, currentToken = { store.get("push_token") }).run(force = true)
    }

    /** Whether the SDK may talk to the server now: it is not disabled and, when the app requires consent, consent was given. */
    internal fun mayCommunicate(): Boolean = !sdkDisabled.get() && (!config.requireConsent || consentGiven.get())

    /** A token rotation handler wired like `register()`: same device fields and signing key, the SDK's consent gate. */
    internal fun tokenRotationHandler(): TokenRotationHandler = TokenRotationHandler(
        transport = transport,
        store = store,
        lifecycleRecorder = lifecycleRecorder,
        onError = config.onError,
        deviceInfo = { deviceInfoCollector.collect() },
        signingPublicKey = { signer?.value?.getPublicKeyBase64() },
        isAllowed = ::mayCommunicate,
        // A token that arrives while the SDK is disabled or waits for consent is held, in memory only and not stored; enable() or
        // setConsentGiven(true) registers it in the same session.
        onBlocked = { token -> heldToken.set(token) },
        retry = retry,
        identityTokens = identityTokens,
        language = { chosenLanguage.get() },
        sdkMarker = DeviceRegistrar.markerFor(config.wrapperSdk),
    )

    /**
     * What a wipe reads before it clears anything: the device id and the push token it keeps until the server confirms the erase,
     * the identity token the SDK holds for the old user (in memory, or the entry of the store) and the unlink mark of a user
     * switch, which only an answer of the server ends (NPA-57). The token is for the one erase request: it is never written to the
     * store, the queue or a log.
     */
    internal class HeldBeforeWipe(val deviceId: String?, val pushToken: String?, val identityToken: String?, val unlinkPending: String?)

    internal fun heldBeforeWipe(): HeldBeforeWipe {
        val user = identityManager.currentExternalId
        val identityToken = user?.let { identityTokens.token(it) }?.takeIf { it.isNotEmpty() }
            ?: store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN)?.takeIf { it.isNotEmpty() }
        return HeldBeforeWipe(
            deviceId = store.get(DeviceInfoCollector.KEY_DEVICE_ID)?.takeIf { it.isNotEmpty() },
            pushToken = store.get(DeviceRegistrar.KEY_PUSH_TOKEN)?.takeIf { it.isNotEmpty() },
            identityToken = identityToken,
            unlinkPending = store.get(SecureStore.KEY_UNLINK_PENDING),
        )
    }

    /**
     * The erase of the device that `wipeLocalData` makes after the local files went (NPA-54, AD-298): the user data goes at once and
     * the device id and the push token stay (a device that never registered has none: everything goes); then ONE `DELETE /v1/devices` runs on the SDK scope. The answer decides: 204 or 404
     * `not_found` drops the key, the id and the token ([dropDevice]); anything else keeps them and logs one warning.
     */
    internal fun wipeLocalData(held: HeldBeforeWipe) {
        val deviceId = held.deviceId
        val marked = held.unlinkPending?.let { mapOf(SecureStore.KEY_UNLINK_PENDING to it) }.orEmpty()
        if (deviceId == null) {
            // No device id: this install never registered, so there is nothing to erase on the server and nothing to keep.
            eraseLocalState(keeping = marked)
            if (signer != null) EspressoNotify.dropSigningKey()
            return
        }
        val kept = buildMap {
            put(DeviceInfoCollector.KEY_DEVICE_ID, deviceId)
            held.pushToken?.let { put(DeviceRegistrar.KEY_PUSH_TOKEN, it) }
            putAll(marked)
        }
        eraseLocalState(keeping = kept)
        val identityToken = held.identityToken
        eraseGate.run(scope) {
            if (DeviceErase.send(transport, deviceId, identityToken)) {
                dropDevice()
            } else {
                EspressoLogger.sdkLog(LogLevel.WARN, "Devices", DeviceErase.NOT_CONFIRMED_WARNING)
            }
        }
    }

    /** Returns when the erase attempt of a `wipeLocalData` that is under way has its answer. */
    internal suspend fun settleDeviceErase() = eraseGate.settled()

    /** Returns when the unlink attempt started at initialize, or when the gates opened, has its answer. */
    internal suspend fun settleUnlink() = identityStateMachine.settleStartUp()

    /**
     * The confirmed branch (AD-298), shared by a confirmed `wipeLocalData` and a `forgetDevice` whose erase answered 204 or 404: the
     * server deleted the key it held for the id, so the signing key, the device id and the stored push token go, and the FCM token
     * too, and the next register starts a new device with a new id, key and token. Never throws.
     */
    internal suspend fun dropDevice() {
        // The id is read, generated and written under this monitor; a register that asks for it next gets a new one.
        synchronized(deviceInfoCollector) {
            store.remove(DeviceInfoCollector.KEY_DEVICE_ID)
            store.remove(DeviceRegistrar.KEY_PUSH_TOKEN)
        }
        // The erase reached every row of the device: no token of it is linked to a user any more (NPA-57).
        identityManager.unlinkMark.clear()
        if (signer != null) EspressoNotify.dropSigningKey()
        fcmProvider.deleteToken()
    }

    /**
     * Drops what this instance holds in memory after the local data was wiped: the identified user, the consent and the
     * operations that waited for it. The store is wiped again through this instance's own handle, so no cached value survives.
     *
     * @param keeping Entries written back after the wipe: the device id and the push token a `wipeLocalData` keeps until the
     *                server confirms the erase of the device, and the unlink mark of a user switch.
     */
    internal fun eraseLocalState(keeping: Map<String, String> = emptyMap()) {
        identityManager.forgetLocal()
        lastRegistration.set(null)
        chosenLanguage.set(null)
        consentGiven.set(false)
        consentBuffer.clear()
        heldToken.set(null)
        // The opt-out of disableSDK() is not data about the user: an erase keeps it. The store keeps it in its own file; this
        // handle may hold an older copy of that file, so the flag is written again from the state of the running SDK.
        val optedOut = sdkDisabled.get()
        // Under the monitor of the id, so a register that asks for it meanwhile never makes a second one beside the kept one.
        synchronized(deviceInfoCollector) {
            store.wipe()
            if (optedOut) store.putCommit(SecureStore.KEY_SDK_DISABLED, "true")
            keeping.forEach { (key, value) -> store.putCommit(key, value) }
        }
    }

    /**
     * Undoes [disable]: operations flow again and the stored opt-out is cleared. Consent, which [disable] revoked, stays revoked.
     * A push token that FCM handed over while the SDK was off is registered now. Never throws (D18).
     */
    fun enable() {
        sdkDisabled.set(false)
        store.putCommit(SecureStore.KEY_SDK_DISABLED, "false")
        persistLanguage()
        identityStateMachine.attemptAtStartUp(scope)
        registerHeldToken()
    }

    /**
     * Registers the push token that arrived while the SDK was blocked, once the SDK may talk again. Nothing happens when no token
     * was held. If the SDK is still blocked (for example enabled but still waiting for consent) the rotation holds it again.
     */
    private fun registerHeldToken() {
        val held = heldToken.getAndSet(null) ?: return
        scope.launch {
            try {
                tokenRotationHandler().onNewToken(held)
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: Throwable) {
                EspressoLogger.reportError("EspressoNotify", t, config.onError)
            }
        }
    }

    /**
     * Sends `DELETE /v1/devices` to hard-delete this device's records on the backend (SH-14 / AND-30 / #887 / GDPR Art.17),
     * with the [identityToken] when the project verifies identities. **Throws** on a failure other than 404 (erasure
     * failures must surface to the caller per the SH-5 contract); a 404 means the server no longer knows the device, so the
     * caller goes on to clear the local data (NSDK-03 AC8). The identity the SDK holds in memory is dropped either way.
     */
    internal suspend fun forgetDevice(identityToken: String? = null, externalId: String? = null) {
        DeviceIdentityRequests.forget(transport, store, identityToken, externalId, identityTokens)
        identityManager.forgetLocal()
        lastRegistration.set(null)
        chosenLanguage.set(null)
        store.remove(KEY_LANGUAGE)
    }

    companion object {
        /** SecureStore key for the language the app chose with [Devices.setLanguage] (NPA-16). */
        internal const val KEY_LANGUAGE = "explicit_language"

        /** SecureStore key for persisted consent status (AND-29 / #886). */
        internal const val KEY_CONSENT_GIVEN = "consent_given"

        /** Maximum buffered consent operations per type (bounded buffer per spec). */
        internal const val CONSENT_BUFFER_MAX = 100

        /**
         * Builds a fully-wired [Internals] instance for [context] + [config].
         *
         * Construction order matters only insofar as later collaborators depend on
         * earlier ones (e.g. [DeviceIdentityManager] reads the push token that
         * [DeviceRegistrar] persists) — there is no hidden global state beyond what is
         * passed explicitly here.
         *
         * @param testScope When non-null (test-only), used instead of the default
         *   [CoroutineScope](SupervisorJob + Dispatchers.IO). Allows tests to inject a
         *   [kotlinx.coroutines.test.TestScope] so fire-and-forget launches run eagerly,
         *   eliminating the real-thread timing race in DF-5/DF-6/DF-7.
         */
        fun create(
            context: Context,
            config: EspressoConfig,
            testScope: CoroutineScope? = null,
            retry: RetryPolicy = RetryPolicy.Default,
            deviceChangeDebounceMs: Long = DeviceChangeWatcher.DEBOUNCE_MS,
        ): Internals {
            val onError = config.onError

            val store: SecureStore = SharedPreferencesSecureStore(context)
            // Track ownership: when testScope is injected the test owns the scope lifecycle;
            // only cancel on destroy when we created the scope ourselves.
            val ownedScope: Boolean = testScope == null
            val scope: CoroutineScope = testScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)

            // AND-20: configure certificate pinning BEFORE constructing the transport so
            // every outbound network call (register, identify, track, queue worker) uses the
            // pinned OkHttpClient. Never throws (D18) — malformed pins fall back to default-trust.
            // Called unconditionally so that a destroy() + re-initialize(no pins) correctly
            // clears any prior pinned client (instead of leaving stale pinning active).
            EspressoPinning.applyPolicy(pins = config.pins, host = config.pinHost, requirePinning = config.requirePinning, allowCleartext = EspressoNotify.isDebuggable(context), includeSubdomains = config.includeSubdomains)

            // DeviceInfoCollector is created before the transport so we can call deviceId()
            // for the KeystoreRequestSigner. The device_id is generated-once and persisted;
            // subsequent calls to collect() return the same stable UUID.
            val deviceInfoCollector = DeviceInfoCollector(context = context, store = store)

            // AND-23: create request signer only when opt-in flag is set (default: false).
            // The signer uses the stable device_id so canonical strings match the registered key. It is made on first use:
            // asking for the device id here would store one at initialize, before the user gave consent (NSDK-06 AC2).
            val signer: Lazy<KeystoreRequestSigner>? = if (config.signingEnabled) {
                lazy { KeystoreRequestSigner(store = store, deviceId = { deviceInfoCollector.deviceId() }, privateKeyProvider = EspressoNotify.testSigningKey, publicKeyProvider = EspressoNotify.testSigningPublicKey) }
            } else null

            val transport: Transport = HttpTransport(
                baseUrl = config.baseUrl,
                projectId = config.projectId,
                client = EspressoPinning.current(),
                clientSource = EspressoPinning::current,
                signer = EspressoNotify.testRequestSigner ?: signer?.let { lazySigner ->
                    RequestSigner { method, path, query, body, builder -> lazySigner.value.sign(method, path, query, body, builder) }
                },
            )

            if (config.wrapperSdk != null && config.wrapperSdk !in DeviceRegistrar.WRAPPER_MARKERS) {
                EspressoLogger.sdkLog(LogLevel.WARN, "EspressoNotify", "wrapperSdk is not a wrapper this SDK knows, so the registration keeps the android-native marker")
            }
            val registrar = DeviceRegistrar(transport = transport, store = store, sdkMarker = DeviceRegistrar.markerFor(config.wrapperSdk))
            // JWT-25: one renewal for every call that carries the identity token.
            val identityTokens = IdentityTokenRenewal.create(config.identityTokenProvider, store)
            val identityManager = DeviceIdentityManager(transport = transport, store = store, identityTokens = identityTokens)
            // AND-22: production path uses durable EventQueue + WorkManager.
            // Test path (testScope != null): context=null → direct transport, no WorkManager dependency.
            val eventTracker = EventTracker(transport = transport, store = store, scope = scope, onError = onError, context = if (testScope != null && !EspressoNotify.testDurableQueue) null else context)
            // NSDK-04 AC9: the device lifecycle events take the same queue as the track events (signed, with an event_id).
            val lifecycleRecorder = LifecycleRecorder(transport = transport, store = store, onError = onError, queued = eventTracker::trackLifecycle)
            val categoryManager = CategoryManager(transport = transport, store = store, onError = onError)
            val fcmProvider = FcmProvider(tokenGetter = EspressoNotify.fcmTokenGetter, tokenDeleter = EspressoNotify.fcmTokenDeleter, onError = onError)

            // AND-29: read persisted consent from store. If requireConsent=false this is
            // irrelevant (gateOrBuffer always passes through), but we read it unconditionally
            // so the state is accurate for capabilities() reporting.
            val consentGiven = AtomicBoolean(store.get(KEY_CONSENT_GIVEN) == "true")
            // NSDK-06: disableSDK() survives a restart; only enableSDK() lifts it.
            val sdkDisabled = AtomicBoolean(store.get(SecureStore.KEY_SDK_DISABLED) == "true")
            // The foreground duties (app_opened, permission changes), the queue drains and the unlink attempts send and store
            // nothing while the SDK is disabled or waits for consent (NSDK-06 AC2).
            val isConsentGranted: () -> Boolean = { !sdkDisabled.get() && (!config.requireConsent || consentGiven.get()) }
            val consentBuffer = ConsentBuffer(CONSENT_BUFFER_MAX)

            // AND-19: IdentityStateMachine is the authoritative owner of identify/logout state
            // transitions and lifecycle event emission. It delegates raw HTTP calls to identityManager. A logout keeps the
            // device id and the signing key (NSDK-07 AC2), so the token needs no new registration.
            // NPA-17, NPA-58: before another user is linked, the pending events go once while the token is still the previous
            // user's, and what is left of them is deleted.
            val identityStateMachine = IdentityStateMachine(
                identityManager = identityManager,
                lifecycleRecorder = lifecycleRecorder,
                entries = QueuedUserEntries(
                    context = context,
                    transport = transport,
                    currentToken = { store.get(DeviceRegistrar.KEY_PUSH_TOKEN) },
                    awaitWrites = eventTracker::awaitWrites,
                    consentBuffer = consentBuffer,
                    resume = { if (isConsentGranted() && EventQueue(context).size() > 0) EventQueueWorker.enqueue(context) },
                ),
                retry = retry,
                mayCommunicate = isConsentGranted,
            )

            // AND-11 step 7: ensure default channel is registered at SDK init time on API 26+
            // so the channel exists before the first FCM message arrives, even on a cold install
            // where onMessageReceived fires before the host app fully initialises.
            ChannelManager.ensure(context)

            // AND-18: gate foreground observer behind autoTrack flag.
            // autoTrack=false → no app_opened/permission-change auto-tracking; manual track* still work.
            // autoTrack=true (default) → register observer with ProcessLifecycleOwner.
            val foregroundObserverOrNull: EspressoForegroundObserver? = if (config.autoTrack) {
                val permissionManager = PermissionManager(context)
                EspressoForegroundObserver(
                    permissionStatusProvider = {
                        val wasAsked = store.contains(PermissionManager.KEY_PERMISSION_ASKED)
                        when (permissionManager.getPermissionStatus(wasAsked)) {
                            com.espressonotify.android.core.PermissionStatus.GRANTED -> PermissionStatus.GRANTED
                            com.espressonotify.android.core.PermissionStatus.DENIED -> PermissionStatus.DENIED
                            com.espressonotify.android.core.PermissionStatus.UNDETERMINED -> PermissionStatus.UNDETERMINED
                        }
                    },
                    store = store,
                    recorder = lifecycleRecorder,
                    eventTracker = eventTracker, // AND-17: fires app_opened on each foreground session
                    isConsentGranted = isConsentGranted, // AND-29: gate trackAppOpened by consent
                    onError = onError,
                    coroutineScope = scope,
                    onForeground = { com.espressonotify.android.notifications.BadgeController.onOpen(context) }, // NPA-06
                ).also { observer ->
                    // ProcessLifecycleOwner.addObserver() requires the main thread (D18 / AND-18).
                    // If initialize() is called from a background thread (e.g. a WorkManager task),
                    // post the registration to the main looper instead of crashing.
                    // The try/catch satisfies D18: never propagate from an OS-callback entrypoint.
                    try {
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            observer.register()
                        } else {
                            Handler(Looper.getMainLooper()).post {
                                try {
                                    observer.register()
                                } catch (t: Throwable) {
                                    EspressoLogger.reportError("EspressoNotify", t, onError)
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        EspressoLogger.reportError("EspressoNotify", t, onError)
                    }
                }
            } else {
                // autoTrack=false: skip observer registration entirely.
                null
            }

            // NSDK-04 AC3: replay the persisted queue now and each time the app comes to the foreground. Nothing is scheduled
            // while the queue is empty, the SDK is disabled or consent is missing. ProcessLifecycleOwner.addObserver needs the
            // main thread (D18: a failure to register is reported, never thrown).
            val queueDrainTrigger = QueueDrainTrigger(context = context, scope = scope, mayCommunicate = isConsentGranted)
            queueDrainTrigger.drainNow()
            try {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    queueDrainTrigger.register()
                } else {
                    Handler(Looper.getMainLooper()).post {
                        try { queueDrainTrigger.register() } catch (t: Throwable) { EspressoLogger.reportError("EspressoNotify", t, onError) }
                    }
                }
            } catch (t: Throwable) {
                EspressoLogger.reportError("EspressoNotify", t, onError)
            }

            // NSDK-07 AC5: the Play Integrity token provider is prepared at start so the first attest() does not wait for it. It
            // asks Google Play, not the API, and still only when the SDK may communicate (no consent, no request: NSDK-06 AC2).
            // A unit test (an injected scope) prepares nothing on its own.
            val playIntegrity = EspressoNotify.testPlayIntegrity ?: PlayIntegrityStandardProvider(
                source = GoogleIntegrityTokenSource(context),
                cloudProjectNumber = { firebaseProjectNumber() },
            )
            if (testScope == null && isConsentGranted()) playIntegrity.warmUp(scope)

            val created = Internals(
                config = config,
                store = store,
                transport = transport,
                scope = scope,
                ownedScope = ownedScope,
                registrar = registrar,
                identityManager = identityManager,
                identityTokens = identityTokens,
                identityStateMachine = identityStateMachine,
                deviceInfoCollector = deviceInfoCollector,
                playIntegrity = playIntegrity,
                prepareIntegrityInBackground = testScope == null,
                lifecycleRecorder = lifecycleRecorder,
                eventTracker = eventTracker,
                categoryManager = categoryManager,
                foregroundObserverOrNull = foregroundObserverOrNull,
                queueDrainTrigger = queueDrainTrigger,
                fcmProvider = fcmProvider,
                consentGiven = consentGiven,
                consentBuffer = consentBuffer,
                signer = signer,
                retry = retry,
                sdkDisabled = sdkDisabled,
            )
            created.startDeviceChangeWatcher(context, deviceChangeDebounceMs)
            // NPA-57: a switch the last run did not finish signs the user out, and the marked token is released once.
            identityStateMachine.signOutInterruptedSwitch()
            identityStateMachine.attemptAtStartUp(scope)
            return created
        }
    }

    /**
     * Tears down this instance: unregisters the foreground observer (if any), cancels [scope]
     * if SDK-owned (production). When a test scope was injected, the test owns its lifecycle —
     * cancelling it here would abort the [runTest] block itself and cause a
     * [kotlinx.coroutines.JobCancellationException].
     */
    fun destroy() {
        foregroundObserverOrNull?.destroy()
        queueDrainTrigger.unregister()
        deviceChangeWatcher?.stop()
        if (ownedScope) scope.cancel()
    }

    // -------------------------------------------------------------------------
    // Devices implementation — delegates to the wired collaborators
    // -------------------------------------------------------------------------

    private inner class DevicesImpl : Devices {

        /**
         * Guards all suspend mutation methods against two blocked states (AND-29 / AND-30):
         *  1. SDK disabled via [disableSDK] — all mutations are rejected regardless of consent.
         *  2. Consent required but not yet given — mutations must not proceed until
         *     [setConsentGiven](true) is called (GDPR / LGPD opt-in gate).
         *
         * Called at the very top of [register], [identify], [unregister], and [updateMetadata]
         * before any collaborator is touched.
         *
         * @throws IllegalStateException in either blocked state with an actionable message.
         */
        private fun checkMutationAllowed(operation: String) = checkAllowed(operation)

        override suspend fun register(user: DeviceUser?, metadata: Map<String, Any?>?) {
            // NPA-57: a register of another user than the one linked is a switch, so the state machine reads the gate itself,
            // after it detected the switch.
            identityStateMachine.register(
                externalId = user?.externalId,
                gate = { checkMutationAllowed("register") },
                pushToken = {
                    // A wipeLocalData that is erasing the device on the server answers first: this register goes out under the
                    // id, the key and the token that answer leaves. Nothing waits when no wipe is under way.
                    eraseGate.settled()
                    fcmProvider.getToken()
                },
                send = { token -> sendRegister(token, user, metadata) },
            )
            persistLanguage()
            EspressoLogger.sdkLog(LogLevel.INFO, "Devices", "device registered")
            attestAfterRegister()
        }

        /** The register request of [token], with its retries, and what the SDK keeps once the server accepted it. */
        private suspend fun sendRegister(token: String, user: DeviceUser?, metadata: Map<String, Any?>?) {
            val deviceInfo = deviceInfoCollector.collect()
            // AND-23: when signing is enabled, include the ECDSA public key so the backend
            // can verify subsequent signed requests. The key is lazily generated in the
            // Android Keystore on first call (StrongBox → TEE fallback).
            // The key is made here, before the request is signed with it: the server checks the first register of a new device
            // against the key in its body. With no key the body carries none and the register goes unsigned.
            val signingPublicKey = signer?.value?.let { s ->
                runCatching { s.getPublicKeyBase64() }.onFailure {
                    EspressoLogger.sdkLog(LogLevel.WARN, "Devices", "the signing key is unavailable, registering without it (${EspressoLogger.describe(it)})")
                }.getOrNull()
            }
            // The proof belongs to the user it was given for: the app's own, or the one the device already has.
            val userId = user?.externalId ?: identityManager.currentExternalId
            val givenToken = if (user != null) user.identityToken else store.get(DeviceIdentityManager.KEY_IDENTITY_TOKEN)
            // A network error, a 408, a 429 or a 5xx is tried again with back-off, up to six tries (NSDK-03 AC5, PAR-47); a 401
            // identity_token_expired is renewed once through the provider and the call is sent again once (JWT-25).
            identityTokens.run(userId, givenToken) { sent ->
                withRetry(retry) {
                    registrar.register(
                        pushToken = token,
                        deviceInfo = deviceInfo,
                        provider = "fcm",
                        userExternalId = userId,
                        userName = user?.name,
                        metadata = metadata,
                        signingPublicKey = signingPublicKey,
                        signingKeyType = if (signingPublicKey != null) "ecdsa_p256" else null,
                        identityToken = sent,
                        language = chosenLanguage.get(),
                    )
                }
            }
            // The server linked the device to the user in that call: from now on the SDK knows it too (React Native does the same).
            user?.let { identityManager.adopt(it.externalId, it.name, identityTokens.token(it.externalId)) }
            lastRegistration.set(LastRegistration(metadata, deviceInfo.timezone, deviceInfo.language))
        }

        /**
         * NPA-19: with [EspressoConfig.attestAfterRegister], proves the device once after a registration, off the caller's path.
         * Nothing runs while the SDK is disabled or waits for consent, or once an attestation already succeeded in this process for this device id.
         * A failure is one warning with a fixed code, never thrown and never with the text of the error.
         */
        private fun attestAfterRegister() {
            if (!config.attestAfterRegister || !mayCommunicate()) return
            val device = deviceInfoCollector.deviceId()
            if (attestedDevice.get() == device || !attesting.compareAndSet(false, true)) return
            scope.launch {
                try {
                    attestation.attest()
                    attestedDevice.set(device)
                } catch (t: kotlinx.coroutines.CancellationException) {
                    throw t
                } catch (t: Throwable) {
                    EspressoLogger.sdkLog(LogLevel.WARN, "Devices", "attestation_failed")
                } finally {
                    attesting.set(false)
                }
            }
        }

        override suspend fun setLanguage(language: String?) {
            val next = try {
                explicitLanguage(language)
            } catch (e: IllegalArgumentException) {
                // One warning, never with the text the app passed; the previous choice stays.
                EspressoLogger.sdkLog(LogLevel.WARN, "Devices", "setLanguage refused: not a BCP-47 language tag; the previous choice stays")
                throw e
            }
            val changed = next != chosenLanguage.getAndSet(next)
            persistLanguage()
            val last = lastRegistration.get()
            // Only a choice that changed, a real tag and a device this process already registered send anything; before that the choice
            // goes with the next register. A device whose SDK is disabled or waits for consent keeps the choice and sends nothing.
            if (!changed || next == null || last == null || !mayCommunicate()) return
            // The registration carries the user the SDK holds now (never the one of an earlier register) and the token kept for it.
            register(user = null, metadata = last.metadata)
        }

        override suspend fun identify(externalId: String, name: String?, metadata: Map<String, Any?>?, identityToken: String?) {
            // AND-19: delegate to the full state machine so lifecycle events are emitted.
            // identityStateMachine.identify() handles debounce, the user switch (fail closed, NPA-57), the retry of the request
            // (NSDK-03 AC5, PAR-47) and recordLifecycle("identity", from, to) internally. It reads the gate itself, after it
            // detected a switch.
            identityStateMachine.identify(
                externalId = externalId,
                name = name,
                metadata = metadata,
                identityToken = identityToken,
                gate = { checkMutationAllowed("identify") },
            )
            EspressoLogger.sdkLog(LogLevel.INFO, "Devices", "user identified")
        }

        override suspend fun unregister() {
            checkMutationAllowed("unregister")
            // AND-19: delegate to the state machine so UUID rotation + re-register + lifecycle
            // all fire in the correct order (spec lines 967-968 / D17 anonymisation).
            lastRegistration.set(null)
            identityStateMachine.logout()
            EspressoLogger.sdkLog(LogLevel.INFO, "Devices", "user logged out")
        }

        override suspend fun updateMetadata(metadata: Map<String, Any?>) {
            checkMutationAllowed("updateMetadata")
            identityManager.updateMetadata(metadata)
        }

        override fun trackOpen(notificationId: Long) {
            gateOrBuffer { eventTracker.trackOpen(notificationId) }
        }

        override fun trackClick(notificationId: Long, actionId: String?) {
            gateOrBuffer { eventTracker.trackClick(notificationId, actionId) }
        }

        override fun trackAppOpened() {
            gateOrBuffer { eventTracker.trackAppOpened() }
        }

        override fun recordLifecycle(type: String, from: String?, to: String?) {
            // Public param is named `type` for RN parity; LifecycleRecorder serializes it
            // under the JSON key "kind" (backend binding:"required" — see Devices KDoc).
            gateOrBuffer {
                eventTracker.noteWrite(
                    scope.launch {
                        lifecycleRecorder.recordLifecycle(kind = type, from = from, to = to)
                    },
                )
            }
        }

        override suspend fun registerCategories() {
            // A request and a cache write: neither happens while the SDK is disabled or waits for consent (NSDK-06 AC2).
            if (!mayCommunicate()) return
            categoryManager.registerCategories()
        }
    }
}

// =============================================================================
// NotInitializedDevices — safe facade before initialize() / after destroy()
// =============================================================================

/**
 * Safe [Devices] implementation returned by [EspressoNotify.devices] before [EspressoNotify.initialize]
 * has been called (or after [EspressoNotify.destroy]).
 *
 * THROW operations throw a clear [IllegalStateException] (never an NPE) so callers get an
 * actionable error message. Silent operations are true no-ops (no exception, matching their
 * SH-5 "never throw" contract even when called too early).
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal object NotInitializedDevices : Devices {

    private fun notInitialized(): Nothing = throw IllegalStateException(
        "[espresso-notify] EspressoNotify.initialize(context, config) must be called before using EspressoNotify.devices",
    )

    override suspend fun register(user: DeviceUser?, metadata: Map<String, Any?>?) = notInitialized()
    override suspend fun setLanguage(language: String?) = notInitialized()
    override suspend fun identify(externalId: String, name: String?, metadata: Map<String, Any?>?, identityToken: String?) = notInitialized()
    override suspend fun unregister() = notInitialized()
    override suspend fun updateMetadata(metadata: Map<String, Any?>) = notInitialized()

    // Silent operations never throw, even before initialize — they are simply no-ops.
    override fun trackOpen(notificationId: Long) = Unit
    override fun trackClick(notificationId: Long, actionId: String?) = Unit
    override fun trackAppOpened() = Unit
    override fun recordLifecycle(type: String, from: String?, to: String?) = Unit
    override suspend fun registerCategories() = Unit
}

package com.espressonotify.android.security

import com.espressonotify.android.core.EspressoLogger
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import okhttp3.CertificatePinner
import okhttp3.ConnectionSpec
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * TLS certificate pinning manager (AND-20 / #834 — native analog of #808).
 *
 * ## Design
 * Holds a single **shared** [OkHttpClient] that is rebuilt on every [configure] or
 * [disablePinning] call. The client is consumed by:
 *  - `HttpTransport` (via [current])
 *  - `EventQueueWorker` / `SigningInterceptor` (AND-22/23) — same instance
 *
 * ## Pin format (cross-platform)
 * The public API accepts **base64 SPKI-SHA256 without the `sha256/` prefix** so that a
 * single list of pins works on both Android and iOS (#864). The prefix is added internally
 * before passing to [CertificatePinner]. As a tolerance measure, any pin that already
 * carries the prefix has it stripped and re-added (no double-prefix).
 *
 * ## Never-throw contract (D18)
 * [configure], [enableEspressoPinning], and [disablePinning] are **never-throw** at the
 * call site: malformed pins or Keystore errors are absorbed by [runCatching] and fall back
 * to a plain default-trust client.  A mismatched pin surfaces as [javax.net.ssl.SSLPeerUnverifiedException]
 * on the *request* (not at config time) — the transport/queue treat that as a retryable
 * network error, never a 4xx drop.
 *
 * ## Pin mismatch posture
 * OkHttp raises [javax.net.ssl.SSLPeerUnverifiedException] at request time. The
 * transport maps this as a network error (retryable). **Do not** swallow the exception
 * as a success; **do not** treat it as a terminal 4xx drop.
 *
 * ## Strict mode (NSDK-07 AC10)
 * With `requirePinning` on, the client refuses (before any connection) a request while pinning is not active, or when its host
 * is not the pinned host: [PinningNotActiveException]. Plain `http` is allowed only in a debuggable app: in a release build
 * the client has no cleartext connection spec, and `EspressoNotify.initialize` refuses an `http` `baseUrl`.
 *
 * ## Rotation
 * Ship the SPKI of the *next* certificate as a backup pin **before** rotating the cert on
 * the server. That way there is always at least one matching pin active during the rotation
 * window.
 */
public object EspressoPinning {

    /**
     * The default API host used when callers do not supply an explicit host.
     * Matches [com.espressonotify.android.BuildConfig.DEFAULT_API_URL] host component.
     */
    public const val DEFAULT_HOST: String = "api.espressonotify.com"

    /**
     * The currently active [OkHttpClient].
     *
     * Initially a plain default-trust client (no pinning). Replaced by [configure] /
     * [enableEspressoPinning] / [disablePinning].
     *
     * `@Volatile` ensures cross-thread visibility — the client may be read on IO threads
     * (OkHttp dispatcher) and written on the main thread (SDK init).
     */
    @Volatile
    private var sharedClient: OkHttpClient = buildClient(emptyList(), DEFAULT_HOST)

    /**
     * `true` when a non-empty pin set is currently active; `false` in default-trust mode.
     */
    @Volatile
    private var pinningActive: Boolean = false

    /**
     * Whether the client may speak plain `http`. True until [applyPolicy] says otherwise, which `EspressoNotify.initialize`
     * does with the debuggable flag of the app: a release build gets TLS only (NSDK-07 AC10).
     */
    @Volatile
    private var cleartextAllowed: Boolean = true

    /** `requirePinning`: the client refuses a request while pinning is not active for its host. */
    @Volatile
    private var requireActivePinning: Boolean = false

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Returns the shared [OkHttpClient]. Always non-null.
     *
     * Use this instance in [com.espressonotify.android.transport.HttpTransport] and in the
     * offline-queue worker so that all SDK network calls share the same pinning policy.
     */
    public fun current(): OkHttpClient = sharedClient

    /**
     * Whether certificate pinning is currently active (non-empty pin set installed).
     */
    public fun hasPinning(): Boolean = pinningActive

    /**
     * Configures the shared client with the given SPKI-SHA256 pins for [host].
     *
     * Alias for [enableEspressoPinning] — use either name interchangeably.
     *
     * @param pins Base64 SPKI-SHA256 strings **without** the `sha256/` prefix (cross-platform
     *             format shared with iOS). If the prefix is present it is normalised away.
     *             An **empty list** disables pinning (default-trust).
     * @param host Hostname to pin (e.g. `"api.espressonotify.com"`). Subdomains are NOT
     *             included unless [includeSubdomains] is `true`.
     * @param includeSubdomains When `true`, the pins also apply to every subdomain of [host] (`**.host`), and with
     *             `requirePinning` a subdomain of [host] is accepted as a pinned host. Default `false`.
     */
    public fun configure(pins: List<String>, host: String = DEFAULT_HOST, includeSubdomains: Boolean = false) {
        enableEspressoPinning(pins, host, includeSubdomains)
    }

    /**
     * Enables certificate pinning with the given [pins] for [host].
     *
     * **Never throws** — any internal error (malformed pin, [CertificatePinner] rejection)
     * is absorbed; the SDK falls back to a plain default-trust client and invokes
     * [com.espressonotify.android.core.EspressoConfig.onError] with the exception if an SDK
     * config is available.
     *
     * @param pins ≥2 pins recommended (leaf + backup for rotation). An empty list disables pinning.
     * @param host Hostname pattern for OkHttp's [CertificatePinner].
     * @param includeSubdomains Also pin every subdomain of [host]. Default `false`.
     */
    public fun enableEspressoPinning(pins: List<String>, host: String = DEFAULT_HOST, includeSubdomains: Boolean = false) {
        if (pins.isEmpty()) {
            sharedClient = buildClient(emptyList(), host)
            pinningActive = false
            return
        }

        var pinnedSuccessfully = false
        val newClient = runCatching {
            buildClient(pins, host, includeSubdomains).also { pinnedSuccessfully = true }
        }.getOrElse { t ->
            EspressoLogger.sdkLog(LogLevel.ERROR, "EspressoPinning", "pinning failed to start, falling back to default trust")
            EspressoLogger.reportError("EspressoPinning", t, EspressoNotify.config?.onError)
            buildClient(emptyList(), host)
        }

        sharedClient = newClient
        pinningActive = pinnedSuccessfully
    }

    /**
     * Removes the active pin set and reverts the shared client to default-trust.
     *
     * **Never throws.** Safe to call multiple times (idempotent).
     */
    public fun disablePinning() {
        runCatching {
            sharedClient = buildClient(emptyList(), DEFAULT_HOST)
            pinningActive = false
        }.getOrElse { t ->
            EspressoLogger.sdkLog(LogLevel.ERROR, "EspressoPinning", "disabling pinning failed")
            EspressoLogger.reportError("EspressoPinning", t, EspressoNotify.config?.onError)
        }
    }

    /**
     * Installs the pins together with the strict-mode policy of the SDK config: [requirePinning] makes the client refuse
     * requests while pinning is not active, and [allowCleartext] (false in a release build) removes plain `http`. The policy
     * stays for later [configure] and [disablePinning] calls, until [resetPolicy].
     */
    internal fun applyPolicy(
        pins: List<String>,
        host: String,
        requirePinning: Boolean,
        allowCleartext: Boolean,
        includeSubdomains: Boolean = false,
    ) {
        cleartextAllowed = allowCleartext
        requireActivePinning = requirePinning
        enableEspressoPinning(pins, host, includeSubdomains)
    }

    /** Back to the default policy (plain `http` allowed, pinning not required): [EspressoNotify.destroy] calls it. */
    internal fun resetPolicy() {
        cleartextAllowed = true
        requireActivePinning = false
    }

    // -------------------------------------------------------------------------
    // Internal builder
    // -------------------------------------------------------------------------

    /**
     * Constructs a fresh [OkHttpClient] with [pins] installed for [host].
     *
     * - Empty [pins] → plain client (default-trust, MODERN_TLS).
     * - Non-empty [pins] → [CertificatePinner] attached.
     *
     * Pin normalisation: strips the `"sha256/"` prefix if present (cross-platform callers
     * must not include it; the prefix is added back internally for OkHttp).
     *
     * When [pins] is non-empty, `MODERN_TLS` restricts to TLS 1.2+ (equivalent to
     * `<domain-config cleartextTrafficPermitted="false">` in Network Security Config).
     * When [pins] is empty (default-trust mode) and the app is debuggable, `CLEARTEXT` is included
     * alongside `MODERN_TLS` so that test code using MockWebServer (HTTP) and development servers
     * work without configuration. In a release build ([cleartextAllowed] false) the client speaks TLS only.
     */
    private fun buildClient(pins: List<String>, host: String, includeSubdomains: Boolean = false): OkHttpClient {
        val specs = if (pins.isEmpty() && cleartextAllowed) {
            listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)
        } else {
            listOf(ConnectionSpec.MODERN_TLS)
        }
        val builder = OkHttpClient.Builder()
            .connectionSpecs(specs)

        // The client this call builds, for the guard below: a request that goes through a client that is not the current one
        // (the SDK built a newer one after this was handed out) never counts as pinned, whatever pinningActive says now.
        val built = AtomicReference<OkHttpClient?>(null)
        if (requireActivePinning) {
            // The application interceptor refuses the first hop before any connection; the network one, every redirect hop.
            val guard = PinningGuard(active = { pinningActive }, host = host, includeSubdomains = includeSubdomains, isCurrent = { built.get() === sharedClient })
            builder.addInterceptor(guard).addNetworkInterceptor(guard)
        }

        if (pins.isNotEmpty()) {
            val pinner = CertificatePinner.Builder().apply {
                pins.forEach { pin ->
                    // Cross-platform: public API = base64 SPKI-SHA256 cru (no prefix).
                    // OkHttp requires "sha256/<base64>".
                    // Tolerance: if caller already included the prefix, strip and re-add.
                    val normalised = if (pin.startsWith("sha256/")) pin else "sha256/$pin"
                    add(host, normalised)
                    // includeSubdomains: the same pins for every subdomain of the host (OkHttp `**.` matches any depth).
                    if (includeSubdomains && !host.startsWith("*")) add("**.$host", normalised)
                }
            }.build()
            builder.certificatePinner(pinner)
        }

        return builder.build().also { built.set(it) }
    }
}

/**
 * Refuses a request while certificate pinning is not active for its host (`requirePinning`). Nothing reaches the network.
 *
 * @param active    Whether a pin set is installed now.
 * @param host      The pinned host; a request to any other host is refused (a subdomain of it too, unless [includeSubdomains]).
 * @param includeSubdomains Whether a subdomain of [host] counts as the pinned host.
 * @param isCurrent Whether the client that carries this guard is the shared client now. A pin set installed after the client
 *                  was built belongs to a newer client, so a request through the old one is refused (NV-38).
 */
internal class PinningGuard(
    private val active: () -> Boolean,
    private val host: String,
    private val includeSubdomains: Boolean = false,
    private val isCurrent: () -> Boolean = { true },
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val requested = chain.request().url.host
        val hostOk = requested.equals(host, ignoreCase = true) ||
            (includeSubdomains && requested.endsWith(".$host", ignoreCase = true) && requested.length > host.length + 1)
        if (!active() || !isCurrent() || !hostOk) throw PinningNotActiveException(requested)
        return chain.proceed(chain.request())
    }
}

/**
 * `requirePinning` is on and the request could not be pinned. It is an [IOException] so the offline queue keeps the event
 * (the app may install the pins later) instead of treating it as a refusal of the server.
 */
internal class PinningNotActiveException(host: String) :
    IOException("[espresso-notify] certificate pinning is not active for $host and requirePinning is on, so the request was not sent")

package com.espressonotify.android.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import com.espressonotify.android.storage.SecureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

// ---------------------------------------------------------------------------
// Data models
// ---------------------------------------------------------------------------

/**
 * Auto-collected device and app metadata sent to the backend on register.
 *
 * Geo fields (country/region/city) are intentionally absent — the server
 * resolves those server-side via MaxMind GeoIP from the client IP (SH-6).
 *
 * @property appVersion  App version string from [android.content.pm.PackageInfo.versionName].
 *                       Null when [android.content.pm.PackageManager] returns null
 *                       (e.g. some Robolectric test environments).
 * @property osVersion   Android version string from [Build.VERSION.RELEASE] (e.g. `"14"`, `"13"`).
 * @property timezone    IANA timezone identifier (e.g. `"America/Sao_Paulo"`).
 *                       Powers quiet-hours feature (#709). Obtained from [TimeZone.getDefault].
 * @property language    BCP-47 language tag of the device (e.g. `"pt-BR"`, `"en-US"`).
 *                       Obtained from [Locale.getDefault().toLanguageTag()]. It is sent as `metadata.locale` and nowhere else:
 *                       the top-level `language` of a registration is the explicit choice of the app (`setLanguage`).
 * @property carrier     Name of the mobile network operator (`TelephonyManager.getNetworkOperatorName()`, no permission needed),
 *                       or `null` when the device reports none (Wi-Fi only, no SIM, an airplane-mode tablet).
 * @property deviceBrand Brand of the device ([Build.MANUFACTURER], e.g. `"samsung"`), trimmed and single-spaced,
 *                       or `null` when the device reports none (device-model COLL-04).
 * @property deviceModel Model of the device ([Build.MODEL], e.g. `"Galaxy S23"`), trimmed and single-spaced,
 *                       or `null` when the device reports none (device-model COLL-04).
 * @property deviceId    Stable, non-PII, per-install UUID stored in [SecureStore].
 *                       Generated at first launch; regenerated only on wipe/reinstall.
 *                       NEVER [android.provider.Settings.Secure.ANDROID_ID] or advertising ID.
 */
internal data class DeviceInfo(
    val appVersion: String?,
    val osVersion: String,
    val timezone: String,
    val language: String,
    val deviceId: String,
    val carrier: String? = null,
    val deviceBrand: String? = null,
    val deviceModel: String? = null,
) {
    /**
     * Returns a new [DeviceInfo] where any non-null field in [overrides] replaces
     * the auto-collected value. This mirrors `index.ts:443-456` override semantics:
     * developer-supplied values always win.
     */
    fun merge(overrides: DeviceInfoOverrides): DeviceInfo = copy(
        appVersion = overrides.appVersion ?: appVersion,
        osVersion = overrides.osVersion ?: osVersion,
        timezone = overrides.timezone ?: timezone,
        language = overrides.language ?: language,
        deviceId = overrides.deviceId ?: deviceId,
        carrier = carrier,
        deviceBrand = overrides.deviceBrand ?: deviceBrand,
        deviceModel = overrides.deviceModel ?: deviceModel,
    )
}

/**
 * Developer-supplied override values. Any non-null field replaces the corresponding
 * auto-collected value when [DeviceInfo.merge] is called.
 *
 * All fields default to `null`, meaning "keep auto-collected value".
 */
internal data class DeviceInfoOverrides(
    val appVersion: String? = null,
    val osVersion: String? = null,
    val timezone: String? = null,
    val language: String? = null,
    val deviceId: String? = null,
    val deviceBrand: String? = null,
    val deviceModel: String? = null,
)

// ---------------------------------------------------------------------------
// Collector
// ---------------------------------------------------------------------------

/**
 * Collects device and application metadata for the register/identify payload (AND-5 / #819).
 *
 * ### Fields collected
 * | Field        | Source                                          | Notes                           |
 * |--------------|-------------------------------------------------|---------------------------------|
 * | app_version  | [android.content.pm.PackageManager] versionName | null-safe via runCatching       |
 * | os_version   | [Build.VERSION.RELEASE]                         | always non-null                 |
 * | timezone     | [TimeZone.getDefault().id][TimeZone.getID]      | IANA format, powers #709        |
 * | language     | [Locale.getDefault().toLanguageTag]             | BCP-47 format                   |
 * | device_id    | [SecureStore] UUID (generate-once, persist)     | NEVER ANDROID_ID / advertising ID |
 * | carrier      | [android.telephony.TelephonyManager] operator   | null when none (NSDK-02 T92)    |
 * | device_brand | [Build.MANUFACTURER]                            | trimmed, single-spaced (COLL-04) |
 * | device_model | [Build.MODEL]                                   | trimmed, single-spaced (COLL-04) |
 *
 * ### device_id stability
 * On first [collect] (or [deviceId]) the UUID is generated via [UUID.randomUUID] and
 * persisted in [store] under the key `"device_id"`. All subsequent calls return the same
 * UUID. The UUID is only regenerated on app wipe / reinstall (which clears EncryptedSharedPreferences).
 *
 * ### Geo omission
 * Country / region / city are NOT collected. The backend resolves geo server-side via
 * MaxMind from the client IP (SH-6). Developers who need to override geo can supply a
 * `metadata.country` key via [DeviceInfoOverrides] and the metadata update path.
 *
 * ### Override semantics
 * Call `DeviceInfo.merge(overrides)` with a [DeviceInfoOverrides] populated from the
 * developer's [com.espressonotify.android.core.EspressoConfig] to apply overrides. Developer
 * values always win over auto-collected values (mirrors `index.ts:443-456`).
 *
 * AND-21 (#835) DONE: [store] is [com.espressonotify.android.storage.SharedPreferencesSecureStore],
 *   which opens EncryptedSharedPreferences backed by an Android Keystore AES256-GCM MasterKey.
 *   device_id is encrypted at rest. Graceful fallback to plain SharedPreferences when the
 *   Keystore is unavailable.
 *
 * @param context Android [Context] — used only for [android.content.pm.PackageManager] lookup. Null (a caller that has none, such
 *                as the token rotation of a unit test) leaves `app_version` out.
 * @param store   [SecureStore] instance for persisting device_id.
 */
internal class DeviceInfoCollector(
    private val context: Context?,
    private val store: SecureStore,
) {

    companion object {
        /** SharedPreferences key for the persisted device UUID. */
        internal const val KEY_DEVICE_ID = "device_id"

        /** The server keeps 80 characters of the carrier (`sanitizeDeviceField(req.Carrier, 80)`). */
        private const val MAX_CARRIER_CHARS = 80

        /** The server keeps 50 characters of the brand of the device (`sanitizeDeviceField(req.DeviceBrand, 50)`). */
        private const val MAX_BRAND_CHARS = 50

        /** The server keeps 100 characters of the model of the device (`sanitizeDeviceField(req.DeviceModel, 100)`). */
        private const val MAX_MODEL_CHARS = 100

        /** Every run of white space, so a value travels with a single space between the words. */
        private val WHITESPACE = Regex("\\s+")

        /**
         * The text of a field of the device: every run of white space becomes a single space, the ends are trimmed and
         * a text with nothing in it becomes `null` (the field is not sent at all).
         */
        internal fun normalizeDeviceText(value: String?): String? {
            val collapsed = value?.replace(WHITESPACE, " ")?.trim().orEmpty()
            return collapsed.ifEmpty { null }
        }
    }

    /**
     * Collects all device info fields and returns a [DeviceInfo].
     *
     * This method is cheap to call repeatedly — OS fields are simple property reads and
     * the device_id lookup is O(1). Safe to call from any thread.
     */
    fun collect(): DeviceInfo = DeviceInfo(
        appVersion = collectAppVersion(),
        osVersion = Build.VERSION.RELEASE,
        timezone = TimeZone.getDefault().id,          // IANA, e.g. "America/Sao_Paulo" — powers #709
        language = Locale.getDefault().toLanguageTag(), // BCP-47, e.g. "pt-BR"
        deviceId = deviceId(),
        carrier = collectCarrier(),
        deviceBrand = collectDeviceBrand(),
        deviceModel = collectDeviceModel(),
    )

    /**
     * Returns the stable, non-PII device identifier.
     *
     * On first call the UUID is generated and persisted. All subsequent calls return the
     * same UUID. The UUID is scoped to the app install and does NOT track the hardware
     * device (unlike ANDROID_ID).
     *
     * **NEVER uses [android.provider.Settings.Secure.ANDROID_ID]** — ANDROID_ID is tied
     * to the physical device and is a privacy risk (Data Safety: "Device or other IDs").
     * **NEVER uses Google Advertising ID** — requires consent and is privacy-restricted.
     *
     * Thread-safe: the read-generate-write triple is guarded by the instance monitor so
     * two concurrent first calls cannot each generate a distinct UUID that diverges from
     * the persisted value.
     */
    @Synchronized
    fun deviceId(): String {
        val existing = store.get(KEY_DEVICE_ID)
        if (existing != null) return existing

        val newId = UUID.randomUUID().toString()
        store.put(KEY_DEVICE_ID, newId)
        return newId
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * The network operator name, trimmed and cut to the 80 characters the server keeps; `null` when the device has no context to
     * ask, reports an empty name, or the telephony service is missing or refuses. Never throws.
     */
    private fun collectCarrier(): String? =
        runCatching {
            context?.getSystemService(android.telephony.TelephonyManager::class.java)
                ?.networkOperatorName?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_CARRIER_CHARS)
        }.getOrNull()

    /**
     * The brand of the device: [Build.MANUFACTURER] (e.g. `"samsung"`), trimmed, with a single space between the
     * words and cut to the 50 characters the server keeps. `null` when the device reports nothing.
     *
     * The personal name the person gave the device is NEVER read (device-model DVM-07): it is personal data.
     */
    private fun collectDeviceBrand(): String? = normalizeDeviceText(Build.MANUFACTURER)?.take(MAX_BRAND_CHARS)

    /**
     * The model of the device: [Build.MODEL] (e.g. `"Galaxy S23"`), trimmed, with a single space between the words
     * and cut to the 100 characters the server keeps. `null` when the device reports nothing.
     */
    private fun collectDeviceModel(): String? = normalizeDeviceText(Build.MODEL)?.take(MAX_MODEL_CHARS)

    /**
     * Reads [android.content.pm.PackageInfo.versionName] from the PackageManager.
     *
     * Uses [PackageManager.getPackageInfo] with [PackageManager.PackageInfoFlags] on
     * API 33+ (Android 13) to avoid the deprecated single-int overload. Falls back to
     * the legacy overload on older APIs. Both paths are guarded with [runCatching] to
     * return null on [PackageManager.NameNotFoundException] or any other exception
     * (e.g. some Robolectric test environments).
     */
    private fun collectAppVersion(): String? {
        val appContext = context ?: return null
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager
                    .getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(0))
                    .versionName
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager
                    .getPackageInfo(appContext.packageName, 0)
                    .versionName
            }
        }.getOrNull()
    }
}

// ---------------------------------------------------------------------------
// Time zone and locale of the device (NPA-49)
// ---------------------------------------------------------------------------

/**
 * Tells the SDK once per change of the time zone of the device (`ACTION_TIMEZONE_CHANGED`) and, while the app chose no language,
 * of its locale (`ACTION_LOCALE_CHANGED`). There is no `setTimezone`: the zone always comes from the device.
 *
 * Changes that come close together are folded into one: the watcher waits [debounceMs] after the last broadcast, then calls
 * [onChange]. [onChange] decides whether anything is sent (consent, the disabled flag, a value that is the one already sent), so
 * the gates come before any request. Both actions are system broadcasts, so the receiver is not exported.
 */
internal class DeviceChangeWatcher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val debounceMs: Long = DEBOUNCE_MS,
    private val onChange: suspend () -> Unit,
) {
    internal companion object {
        /** Pause that folds changes close together into one registration. */
        const val DEBOUNCE_MS = 5_000L
    }

    private val lock = Any()
    private var receiver: BroadcastReceiver? = null
    private var waiting: Job? = null

    /** Starts watching; a second call does nothing. Never throws. */
    fun start() {
        synchronized(lock) {
            if (receiver != null) return
            val next = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    changed()
                }
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_LOCALE_CHANGED)
            }
            val registered = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(next, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(next, filter)
                }
            }.isSuccess
            if (registered) receiver = next
        }
    }

    /** Stops watching and drops a change still waiting. */
    fun stop() {
        val old: BroadcastReceiver?
        val job: Job?
        synchronized(lock) {
            old = receiver
            job = waiting
            receiver = null
            waiting = null
        }
        old?.let { runCatching { context.unregisterReceiver(it) } }
        job?.cancel()
    }

    private fun changed() {
        synchronized(lock) {
            if (receiver == null) return
            waiting?.cancel()
            waiting = scope.launch {
                delay(debounceMs)
                runCatching { onChange() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
        }
    }
}

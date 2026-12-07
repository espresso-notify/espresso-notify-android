# Module espresso-notify

The Espresso Notify Android SDK registers an Android device for push notifications through Firebase Cloud Messaging, draws the
notifications the Espresso Notify backend sends (with image, buttons and threads), reports what happened to them, and keeps the
device linked to your user. Everything starts from `EspressoNotify` in the `com.espressonotify.android.core` package.

The guides below follow the order of an integration. Every code sample uses example values.

## Getting started

Add the dependency to the module of your app. The first release, 0.1.0, will be published to Maven Central as
`com.espressonotify:espresso-notify-android`; until then you can build the library into your local Maven repository
with `./gradlew :espresso-notify:publishToMavenLocal` and add `mavenLocal()` to your repositories.

```kotlin
dependencies {
    implementation("com.espressonotify:espresso-notify-android:0.1.0")
}
```

Initialize the SDK once, in `Application.onCreate`, with the **public** project key (`pk_...`) of your project. The SDK refuses a
secret key (`sk_...`) at startup with an `IllegalArgumentException`.

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        EspressoNotify.initialize(this, EspressoConfig(projectId = "pk_example_project_key"))
    }
}
```

Then register the device. `register()` is a suspend function and **throws** on failure, so catch it where you call it:

```kotlin
lifecycleScope.launch {
    try {
        EspressoNotify.devices.register()
        EspressoNotify.devices.registerCategories() // fetches the buttons of your notification categories
    } catch (e: Exception) {
        Log.w("App", "Registration failed: ${e.message}")
    }
}
```

The calls that change what the server knows about the device (`register`, `identify`, `unregister`, `updateMetadata`, the
preferences and `attest`) throw. The calls that report events (`trackOpen`, `trackClick`, `trackEvent`) never throw: their
failures go to `EspressoConfig.onError`, and the SDK keeps the event and sends it again later.

In a release build the API address must be `https`: `initialize` throws an `IllegalArgumentException` for an `http` `baseUrl` in
an app that is not debuggable.

## Firebase and FCM

The SDK sends the push token of Firebase Cloud Messaging to your project, and the backend sends through FCM with the Firebase
service account saved in the project settings of the dashboard.

1. In the Firebase console create a project (or use yours) and add your Android app with its application id.
2. Add `google-services.json` to your app module and apply the `com.google.gms.google-services` plugin, as the Firebase
   documentation describes. The SDK takes the token from `FirebaseMessaging`; it needs no other Firebase setup.
3. In the Espresso Notify dashboard, save the service account of the Firebase project in the project's push credentials.

Pushes to a native Android token are **data-only**: the backend sends the content in the FCM `data` map and the SDK draws the
notification itself (title, body, image, buttons, channel, thread and badge), so it looks the same in every app state. The SDK
declares its own `FirebaseMessagingService`, `EspressoMessagingService`, in its manifest and the manifest merger adds it to your
app.

If your app already has a `FirebaseMessagingService`, remove the SDK's service and hand it the two callbacks:

```xml
<service android:name="com.espressonotify.android.messaging.EspressoMessagingService" tools:node="remove" />
```

```kotlin
class AppMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        if (!EspressoNotify.onMessageReceived(message)) { /* a push that is not from Espresso Notify */ }
    }
    override fun onNewToken(token: String) { EspressoNotify.onNewToken(token) }
}
```

`onMessageReceived` returns `true` when the message is an Espresso Notify push (it carries a notification id).

## Notification permission

Android 13 and up asks the user before notifications can be shown. The SDK declares `POST_NOTIFICATIONS` for you; ask at the
moment that suits your app:

```kotlin
EspressoNotify.requestPermission(activity) { status -> /* PermissionStatus.GRANTED, DENIED or UNDETERMINED */ }
EspressoNotify.permissionStatus()           // the current status, without asking
EspressoNotify.openNotificationSettings(context) // after a refusal, the settings screen of your app
```

A change of the permission is reported to the backend by itself while `autoTrack` is on (the default).

## Taps, buttons and deep links

The SDK reports `opened` for a tap on the notification and `clicked` for a tap on a button, once each. To act on a tap, register a
listener and hand the Intent of your Activity to the SDK:

```kotlin
class MainActivity : AppCompatActivity() {
    private var listener: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Register first: a tap that launched the app is kept for the first listener.
        listener = EspressoNotify.onNotificationOpened { event ->
            // event.notificationId, event.payload, event.url, event.actionId (null for the body), event.replyText
        }
        NotificationTapHandler.handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        NotificationTapHandler.handle(intent)
    }

    override fun onDestroy() {
        listener?.close()
        super.onDestroy()
    }
}
```

`event.verified` is `true` when the SDK made the notification that was tapped. A tap whose Intent carries no valid proof of that
(another app started your Activity with extras of its own) is delivered with `verified = false`; the SDK tracks nothing and opens
no link for it, and you should not trust its payload.

To let the SDK open the link of a push (`url`) when the notification is tapped, turn on `handleDeepLinks` and list where it may
send the user. Nothing opens by default:

```kotlin
EspressoConfig(
    projectId = "pk_example_project_key",
    handleDeepLinks = true,
    deepLinkAllowList = listOf("myapp://offers", "https://shop.example.com"),
)
```

An entry is a scheme (`"myapp://"`, every link of it) or a scheme with a host and an optional port (`"https://shop.example.com"`,
only that host). `javascript:`, `data:`, `file:`, `vbscript:`, `blob:`, `about:`, `intent:` and `content:` links never open. A
link your app handles is sent to your own package; declare an intent filter for it in your manifest and read `intent.data` in the
Activity.

## Identity

A device starts anonymous. Link it to a user when they sign in, and detach it when they sign out:

```kotlin
EspressoNotify.devices.identify(externalId = "user-1001", name = "Ada")  // sign in
EspressoNotify.devices.unregister()                                       // sign out
```

`identify` for the user the device already has does nothing, unless you pass `metadata`. Identifying another user detaches the
first one first. A sign-out clears the user and keeps the device: the device id and the signing key do not change, so a project
that requires signed requests keeps matching the device of the token. You can also give the user at registration with
`register(DeviceUser(externalId, name, identityToken))`.

When the project verifies identities, your server signs a token for the user (a JWT, ES256, with the external id as its subject,
minted with the private key of the project) and you give it as `identityToken` to `register`, `identify`, `forgetDevice`,
`getPreferences` and `setPreferences`; the SDK sends it as `identity_token`. A missing or wrong token is refused
with 400 `identity_token_required` or 403 `identity_verification_failed`.

A token expires. Give the SDK a provider once, in `EspressoConfig.identityTokenProvider`:

```kotlin
EspressoNotify.initialize(context, EspressoConfig(
    projectId = "pk_...",
    identityTokenProvider = { externalId -> myServer.identityToken(externalId) },
))
```

When a call is answered 401 `identity_token_expired`, the SDK calls the provider **once** with the external id, keeps the new
token and sends the call again **once**. Calls of one user that expire together share one provider call. With no provider, a
provider that throws or returns an empty string, a second failure, or any other error, the error of the call reaches your code
and nothing is tried again. A token rotation identifies the user again with the stored token and renews it the same way. The token
is kept in the secure store with the user, never in the offline queue and never in a log; a sign-out removes it, whatever the
server answers. After an app restart that left no identified user, `forgetDevice`, `getPreferences` and
`setPreferences` take the `externalId` to ask the provider for.

**Breaking:** the hash parameter of earlier builds is replaced by `identityToken`, and the SDK no longer sends the old hash field. The first start of this
version deletes the secure-store entry an earlier build kept the old value under.

To erase everything about the device, on the server and on the phone (GDPR Art. 17 and LGPD Art. 18), call
`EspressoNotify.forgetDevice(context)`. `wipeLocalData(context)` clears the user data on the phone at once and erases the device on
the server in one request, without throwing; when the server does not confirm it, the device keeps its id and the SDK logs one
warning (remove it with your secret key or in the dashboard).

## Events, preferences and consent

```kotlin
EspressoNotify.trackEvent("signed_up")            // a business event of your app (letters, digits, _ . : -, 1 to 64)
EspressoNotify.trackConversion("8123")            // the notification that led to a conversion
EspressoNotify.flush()                            // send the queue now
EspressoNotify.queueStats()                       // how many events wait and how many were dropped
EspressoNotify.getPreferences()                    // which categories the user opted out of
EspressoNotify.setPreferences(mapOf("promos" to true)) // opt out of a category
```

Events wait in an encrypted queue on the device and are sent again with a growing wait, honoring `Retry-After`; an event the
server refuses for good (a 4xx other than 408 and 429) or that is older than three days is dropped, and an `app_opened` event is
dropped after 30 minutes (a late copy would match the wrong attribution window). The queue is replayed when the SDK starts and each
time the app comes to the foreground, besides when the network returns. With `requireConsent = true` the SDK sends and stores nothing until `setConsentGiven(true)`.

## Attestation

`EspressoNotify.attest()` proves to the backend that the request comes from the genuine app on a genuine device, with a Play
Integrity standard token bound to a one-time challenge and to the device id (the challenge is asked for with the device id). It returns an `AttestationResult` with what the server answered. Register the device first.

With `EspressoConfig(attestAfterRegister = true)` the SDK calls it once by itself after a registration succeeded: `devices.register` returns first, nothing runs while consent is missing or the SDK is disabled, and a failure never throws, it logs one warning with the code `attestation_failed` (the next registration tries again). It is off by default; a project in Enforce mode needs it on.

```kotlin
try {
    val result = EspressoNotify.attest() // AttestationResult(attested, environment)
} catch (e: AttestationUnavailableException) {
    // this device cannot attest now: e.code is "play_integrity_unavailable" or "cloud_project_missing"
}
```

What it needs: Google Play services on the device, the Firebase project of the app linked to the app in the Google Play Console
with the Play Integrity API enabled, and, in the Espresso Notify project, the Android package name and the Google service account
(the same one that sends FCM pushes, allowed to decode Play Integrity tokens). When the device cannot attest, `attest()` throws
`AttestationUnavailableException` before anything is sent; the project's attestation mode then decides what the next request
meets: `soft` accepts it and flags it as unattested, `hard` refuses it with 401 `attestation_required`. A token the server
refuses is a typed `EspressoHttpException` (401 `attestation_failed`, 503 `attestation_provider_unavailable`).

## Signing, pinning and cleartext

- `signingEnabled = true` signs the requests with a key in the Android Keystore, `register` included, for projects that require
  signed requests. On the first run the key is made before `register`, its public key travels in the body and signs that same
  request. The attestation calls are not signed. When no signature can be made, `register` goes unsigned; every other request is
  not sent and fails (a queued event waits).
- `pins` and `pinHost` pin the TLS certificate of the API host; give the SHA-256 SPKI hashes in base64 without the `sha256/` prefix,
  a current one and a backup. `requirePinning = true` makes the SDK refuse every request while no pin is active for the host.
- A release build speaks TLS only. Plain `http` works in a debuggable app, for a development server.

## Backups

Keep the queue and the SDK's preference files out of backups and device-to-device transfers, so a restore never brings a push
token or a pending event to a device it does not belong to. Add the rules to your app and point the manifest at them
(`android:fullBackupContent` for Android 11 and lower, `android:dataExtractionRules` for Android 12 and up):

```xml
<!-- res/xml/espresso_backup_rules.xml -->
<full-backup-content>
    <exclude domain="file" path="espresso_event_queue.json" />
    <exclude domain="file" path="espresso_event_queue.json.tmp" />
    <exclude domain="sharedpref" path="espresso_notify_secure_store.xml" />
    <exclude domain="sharedpref" path="espresso_notify_secure_store_plain.xml" />
</full-backup-content>
```

The same four `<exclude>` lines go in the `<cloud-backup>` and `<device-transfer>` sections of the data extraction rules. A copy of
the queue restored on another device cannot be decrypted, and the SDK discards it.

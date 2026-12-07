# Espresso Notify for Android

Native Android push notifications SDK for [Espresso Notify](https://espressonotify.com).
Kotlin · Firebase Cloud Messaging · minSdk 24

Documentation: <https://docs.espressonotify.com/docs/sdks/android>

The guides below are also the module page of the API reference, which you generate with
`./gradlew :espresso-notify:dokkaGeneratePublicationHtml` (the HTML lands in `espresso-notify/build/dokka/`). The full text of every
guide is in [`espresso-notify/docs/Module.md`](espresso-notify/docs/Module.md).

---

## Installation

The first release, 0.1.0, will be published to Maven Central. Add the dependency to your app module's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.espressonotify:espresso-notify-android:0.1.0")
}
```

Until the release, build the library into your local Maven repository with
`./gradlew :espresso-notify:publishToMavenLocal` and add `mavenLocal()` to your repositories.

Firebase Messaging is an `api` dependency of the SDK, so you do not declare it again.

---

## Quick start

### 1. Initialize

Call `EspressoNotify.initialize` once, in `Application.onCreate`, with the **public** key (`pk_...`) of your project. The SDK
refuses a secret key (`sk_...`).

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        EspressoNotify.initialize(this, EspressoConfig(projectId = "pk_example_project_key"))
    }
}
```

### 2. Set up Firebase

Add your Android app to a Firebase project, add `google-services.json` to your app module and apply the
`com.google.gms.google-services` plugin. In the Espresso Notify dashboard save the Firebase service account in the project's push
credentials. The [sample app](sample/README.md) shows a setup that uses Gradle properties instead of the plugin.

### 3. Register the device

```kotlin
lifecycleScope.launch {
    try {
        EspressoNotify.devices.register()
        EspressoNotify.devices.registerCategories() // the buttons of your notification categories
    } catch (e: Exception) {
        // register() throws on failure
    }
}
```

The registration carries the brand and the model of the device (`Build.MANUFACTURER` and `Build.MODEL`, trimmed and with a
single space between the words), so the dashboard can tell which phone each user has. The name the person gave the device is
never read, stored or sent.

### 4. Ask for permission

```kotlin
EspressoNotify.requestPermission(activity) { status -> /* GRANTED, DENIED or UNDETERMINED */ }
```

### 5. Handle a tap and a deep link

```kotlin
val listener = EspressoNotify.onNotificationOpened { event ->
    // event.notificationId, event.payload, event.url, event.actionId (null for a tap on the notification)
}
NotificationTapHandler.handle(intent) // in onCreate and onNewIntent of your Activity
```

To let the SDK open the link of a push, set `handleDeepLinks = true` and list the links it may open in `deepLinkAllowList`.

### 6. Identify the user

```kotlin
EspressoNotify.devices.identify(externalId = "user-1001", name = "Ada") // sign in
EspressoNotify.devices.unregister()                                      // sign out; the device id is kept
```

When the project verifies identities, your server signs a token (a JWT, ES256) for the user, with the external id as its subject,
and you pass it as `identityToken`. A token expires, so give the SDK a provider once:

```kotlin
EspressoNotify.initialize(context, EspressoConfig(
    projectId = "pk_...",
    identityTokenProvider = { externalId -> myServer.identityToken(externalId) }, // returns the signed token
))
EspressoNotify.devices.identify(externalId = "user-1001", identityToken = tokenFromYourServer)
```

When a call is answered `401` with the code `identity_token_expired`, the SDK calls the provider **once** with the external id,
keeps the new token and sends the call again **once**. With no provider, a provider that throws or returns an empty string, a
second failure, or any other error, the error of the call reaches your code. **Breaking:** the hash parameter of earlier builds is gone; `DeviceUser`,
`identify`, `forgetDevice`, `getPreferences` and `setPreferences` take `identityToken` instead, and the SDK no longer
sends the old hash field. More in [Module.md](espresso-notify/docs/Module.md).

### 7. Attest the app (optional)

```kotlin
EspressoNotify.attest() // returns AttestationResult; Play Integrity standard request; throws AttestationUnavailableException if the device cannot
// or set EspressoConfig(attestAfterRegister = true) to attest once after each registration (off by default)
```

---

## Guides

| Topic | Where |
| --- | --- |
| Getting started, Firebase and FCM, permission | [Module.md](espresso-notify/docs/Module.md) |
| Taps, buttons and deep links | [Module.md](espresso-notify/docs/Module.md) |
| Identity, erasure, consent | [Module.md](espresso-notify/docs/Module.md) |
| Attestation | [Module.md](espresso-notify/docs/Module.md) |
| Signing, pinning, cleartext | [Module.md](espresso-notify/docs/Module.md) |
| Backup exclusion | [Module.md](espresso-notify/docs/Module.md) |
| A working app | [sample/README.md](sample/README.md) |
| What changed | [CHANGELOG.md](CHANGELOG.md) |

---

## Backups

The offline queue and the SDK's preference files must stay out of Auto Backup and device-to-device transfers, so a restore never
brings a push token or a pending event to a device it does not belong to. Add these files to your backup rules
(`android:fullBackupContent` and `android:dataExtractionRules`; the full XML is in the guide):

- `files/espresso_event_queue.json` and `files/espresso_event_queue.json.tmp`
- `shared_prefs/espresso_notify_secure_store.xml` and `shared_prefs/espresso_notify_secure_store_plain.xml`

The queue is encrypted with a key in the Android Keystore, so a copy restored on another device cannot be read and the SDK discards
it.

---

## License

Apache License 2.0. See [LICENSE](LICENSE).

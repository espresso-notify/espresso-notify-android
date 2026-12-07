# Changelog

All notable changes to the Espresso Notify Android SDK are listed here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the versions follow [Semantic Versioning](https://semver.org/).

## [Unreleased]

The first release will be 0.1.0.

### Added

- Registration of the device with its Firebase Cloud Messaging token as a native Android token, with device information, a
  registration that retries failures that can pass, and a token rotation that keeps the device and the user.
- Data-only push display: title, body, image, action buttons from the project's categories, channel, sound, priority, threads
  and badge, drawn by the SDK in every app state.
- Badge on send: when a send carries `badge_increment`, the SDK adds it to the badge count it keeps on the device and sets the sum as the
  number of the notification, and a send with `badge` sets that count; `setBadgeCount` and the clear on open write the same count.
  A launcher that shows a count on the icon reads the number; the launcher decides whether it is shown.
- The push `subtitle` is drawn as the sub text of the notification, the line next to the app name.
- Tap handling: `EspressoNotify.onNotificationOpened`, `NotificationTapHandler.handle(intent)`, text-input actions, and deep links
  opened only for links in an allow list.
- Event reporting for `received`, `opened`, `clicked`, `dismissed`, `converted` and `app_opened`, batched, in an encrypted offline
  queue that is replayed at start, at each foreground and when the network returns, and that drops events the server refuses for
  good, those older than three days and an `app_opened` older than 30 minutes; `trackEvent`, `trackConversion`, `flush` and
  `queueStats`.
- Identity: `identify` with metadata and a signed identity token, `unregister` and `forgetDevice`, with consent gating and
  erasure that leaves no data on the device.
- Notification preferences with `getPreferences` and `setPreferences`.
- Permission API: `permissionStatus`, `requestPermission` and `openNotificationSettings`.
- `requestPermission(activity)` for an activity that is not a `ComponentActivity`, and `onRequestPermissionsResult` to hand the SDK
  the answer of the prompt, so a refusal reads `DENIED` and never `UNDETERMINED`.
- `EspressoConfig.wrapperSdk` is for SDKs that wrap this one (the Flutter plugin passes `"flutter"`): the registration then carries that name in `sdk` instead of `android-native`. An app leaves it `null`; a name the SDK does not know is ignored and logged once.
- Request signing with a key in the Android Keystore, certificate pinning with `requirePinning`, and `EspressoNotify.attest()` with
  Play Integrity standard requests.
- `EspressoConfig(attestAfterRegister = true)` runs the attestation once on its own after a registration, without delaying it, only while consent is given and the SDK is on; a failure never throws and logs one warning with the code `attestation_failed`. It is off by default.
- A sample app and a guide for the setup of Firebase and the project.
- `EspressoConfig.identityTokenProvider`: when the API answers `401` with `identity_token_expired`, the SDK asks your app for a new
  token once with the external id, keeps it, and repeats the call once. Calls of one user that expire together share one
  provider call; any other error, no provider, a provider that throws or returns nothing, or a second failure reaches your code
  with no further try. A token rotation renews the stored token the same way. `991b88112`
- The SDK keeps the token of the identified user in the secure store, never in the offline queue or a log, and removes it on a
  sign-out (whatever the server answers), on an erase and on `wipeLocalData`. `991b88112`
- Registration also sends `locale`, `timezone`, `app_version` and `os_version` inside `metadata`, with the app's own keys on top; the
  merged object is checked against the 4096-byte limit before the request. `926ab5c5a`
- `identify` for the user already identified with a new identity token keeps the new token, so the next preferences or erase request
  sends it. `b89ec11bc`
- A tap on a notification action button sends one `clicked` event with the button's `action_id`, through the offline queue and the
  batch route too; a tap on the body sends one `opened` and no `clicked`. `5165465f1`
- `EspressoConfig.logLevel` defaults to `ERROR`, so an app that sets none logs errors only. `ae8ffe471`
- `register` and `identify` are tried up to 6 times in all, the first call and five retries, with a jittered back-off. `8dd27bc56`
- The registration tells the server which phone the user has: `device_brand` (`Build.MANUFACTURER`) and `device_model`
  (`Build.MODEL`) travel with it, trimmed and with a single space between the words. The name the person gave the device is
  never read, stored or sent.
- `EspressoNotify.onSilentPush(listener)`: your app is called for every silent push (a data-only push with neither title nor body)
  with the notification id and the data, and the returned handle removes the listener. A listener that throws does not stop the
  others. While no listener is registered the SDK keeps at most 10 silent pushes in memory for at most 60 seconds and hands them
  in order to the first listener that registers; a message id is delivered once and nothing is written to the device.
- `EspressoConfig.foregroundPresentation` (`EspressoForegroundPresentation`: `banner`, `list`, `sound`, `badge`) sets how a push shows
  while the app is open; the default has all four on, as on iOS, and in the background a push always shows in full.
- `EspressoNotify.onForegroundNotification(hook)`: your app decides how each push shows while it is open. The hook gets the id, title,
  body and data and returns the options for that push, or `null` to show nothing (the push is still counted as received once); a hook
  that throws leaves the default and logs `foreground_hook_error` once, and the returned handle removes the hook.
- `EspressoNotify.setBadgeCount(count)` and `clearBadge()` set the number the SDK's notifications carry, which a launcher that shows a
  count on the app icon reads (best effort: a launcher that only draws a dot shows no number); a negative count is ignored and logs
  one warning. `EspressoConfig.clearBadgeOnOpen` (on by default) clears it when the app comes to the foreground and when the user
  opens a notification of Espresso Notify; `clearNotificationsOnOpen` (off by default) also removes the notifications the SDK
  posted and never those of your own app.
- `EspressoNotify.createChannel(context, id, name, importance, description)`: your app creates a notification channel that pushes can name
  with `channel_id`. A channel that exists is never changed, so a second call with the same id and other settings leaves the first
  channel as the person left it; use a new id to ship other settings. A push that names a channel the device does not have shows on
  the default channel and logs `channel_missing` once per id.
- Reply from a notification: an action defined with a reply field shows a reply box whose hint is the definition's placeholder, the typed
  text reaches the `onNotificationOpened` listeners as `replyText`, the notification is removed from the shade and the SDK never sends the
  text or writes it to the log. The reply is recorded as one `clicked` event with the action's `action_id` and no text.
- Language and time zone: `setLanguage` is kept in the encrypted store and survives a restart, and a text that is not a BCP-47 tag is
  refused with one warning. When the person changes the time zone of the device, or its language while your app chose none, the SDK
  registers the device again once with the new value (after a pause of 5 seconds that folds close changes into one), and sends nothing
  while consent is missing or the SDK is disabled. There is no `setTimezone`: the zone always comes from the device.
- `EspressoConfig.includeSubdomains` (default `false`) pins the subdomains of `pinHost` with the same pins; with `requirePinning`,
  a request to a subdomain of the pinned host is accepted as pinned, and any other host is still refused.
- Typed signing errors: 403 `signature_device_mismatch` (another device id holds the push token) is `SignatureDeviceMismatchException`
  and 401 `unknown_signing_key` (the server holds no key for the device id) is `UnknownSigningKeyException`, both subclasses of
  `EspressoHttpException` (which is now `open`) with the server `code`. `register` and every signed call throw them, they are never
  retried, and the SDK logs one warning with the code. Code that catches `EspressoHttpException` keeps working, and every other
  401 and 403 stays `EspressoHttpException`.
- `EspressoNotify.trackReceived(notificationId)` and `EspressoNotify.trackDismissed(notificationId)` report the `received` and `dismissed`
  events for a push or a notification the app handles on its own; the SDK still reports both itself for every push it draws. Both are
  silent, wait in the offline queue, honor consent and `disableSDK()`, and do nothing before `initialize`.

### Changed

- `EspressoNotify.attest()` now returns an `AttestationResult` (`attested`, `environment`) with what the server answered, instead of
  nothing, and asks for the challenge with the device id so the challenge is bound to this device.
- `EspressoNotify.capabilities()` now also reports `pinningActive`, `signingEnabled` and `sdkVersion`, so its keys are the set that the iOS and
  React Native reports share (`initialized`, `provider`, `autoTrack`, `requireConsent`, `consentGiven`, `logLevel`, `pinningActive`,
  `signingEnabled` and `sdkVersion`). It still never holds the project id.
- **Breaking:** the proof of identity is a token signed by your server (a JWT, ES256) and not a hash. `DeviceUser`, `identify`,
  `forgetDevice` take `identityToken` in place of the hash parameter of earlier builds, `getPreferences` and `setPreferences` take an
  optional `identityToken`, and `forgetDevice`, `getPreferences` and `setPreferences` also take an optional
  `externalId` to renew for after an app restart. The SDK sends the token as `identity_token` and no longer sends the old hash field.
  What to do: sign an ES256 token with the key you generate in the dashboard, with the external id as its subject, and pass it
  as `identityToken` or set `EspressoConfig.identityTokenProvider`. The first start deletes the secure-store entry an earlier
  build used for the old value. `33f55d120`
- **Breaking:** the top-level `language` of a registration is no longer filled with the language of the device. The language of the
  device is `metadata.locale` (`Locale.getDefault().toLanguageTag()`, with its region), and `language` is the choice of your app, set
  with `EspressoNotify.devices.setLanguage(tag)` (a BCP-47 tag, `null` forgets it), a new `suspend` method of `Devices`. A device
  this process already registered gets the choice at once, in a new registration with the same metadata, the user the SDK holds then
  and the token kept for it; before that, and after `unregister` or `forgetDevice`, it goes with the next `register`. A token rotation
  keeps the choice. While the SDK is disabled or waits for consent, the choice waits too. What to do: call `setLanguage` with the
  language your app lets the person choose, at each start before `register` (the choice is kept in memory); without it the server
  still fills the `language` of the device from `metadata.locale`, so it holds the language of the device. The new method is part of
  the `Devices` interface: an app class that implements `Devices` must add it.
- The name and the description of the notification channel are the string resources `espresso_default_channel_name` and
  `espresso_default_channel_description`, in English, Brazilian Portuguese and Spanish, and your app overrides them by declaring
  the same names in its own `res/values*/strings.xml`; the SDK no longer adds a channel group named "Espresso" to the settings of
  your app. A device that already has the channel keeps the group it was created in.
- A key is refused only when it is empty or has the secret-key prefix `sk_`; a key that contains the word `secret` elsewhere
  is now accepted with one warning, like any key that does not start with `pk_`. The error for a secret key now says the key
  belongs on your server and where to copy the public key (the dashboard, your project, API keys).
- With `signingEnabled`, `register` is signed too: on the first run the key is made before the request, its public key travels in
  the body and signs that same register, so a project that requires signing accepts the first registration of a new device. When
  no signature can be made, `register` alone goes unsigned.
- Switching users takes one call: `identify` with another external id no longer calls `unregister` first. Before the call the SDK sends the
  events still waiting in its queue, while the device is still the previous user's. `unregister` before a switch is optional. What
  happens when a switch fails is under Security.
- `wipeLocalData(context)` also erases the device on the server, in one request (`DELETE /v1/devices` with the old device id, signed
  with the current key, with the identity token the SDK held for the old user, kept in memory for that call and never stored). The
  local user data goes at once and the call still returns at once and never throws; a register called right after it goes out after
  the answer. When the server confirms (204, or 404 `not_found`), the signing key, the device id and the saved push token are
  dropped, the Firebase token is deleted and the next register starts a new device. Otherwise (no network, a timeout or any other
  answer) the device keeps its id, key and push token, the SDK logs one warning and sends no second erase: remove the device with
  your secret key or in the dashboard. After a confirmed `forgetDevice` the key, the device id and the push token are dropped the
  same way.

### Security

- A release build refuses an `http` API address and speaks TLS only.
- A request other than `register` that must be signed is never sent unsigned.
- A logout keeps the device id and the signing key, so signed requests keep matching the device of the token.
- A switch of user that fails (any error of `identify`, or of `register` with another user, a refused argument or missing consent
  included) signs the previous user out on the phone and sends one unregister, tried again at the next start or `identify` until the
  server confirms it. Events of the previous user that could not be sent before the switch are deleted and never credited to the
  new user. `identify` now refuses user metadata over 4096 bytes before any request.

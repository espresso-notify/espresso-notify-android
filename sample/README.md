# Espresso Notify Android sample

A small app that shows the whole push flow of the Espresso Notify Android SDK: it registers the device, draws a test push with an
image and buttons, handles the tap and opens a deep link. It uses example values; nothing in this folder is a real key, project
or package of a customer.

What each file shows:

| File | What it shows |
| --- | --- |
| `SampleApplication.kt` | Starts Firebase and `EspressoNotify.initialize(...)` once, before any Activity, with `handleDeepLinks` and an allow list |
| `MainActivity.kt` | Permission, `register()`, `registerCategories()`, the test push, `onNotificationOpened`, `NotificationTapHandler.handle(intent)` |
| `SampleTaps.kt` | What a tap says and which link leads to which screen (plain Kotlin, covered by `SampleTapsTest`) |

## Run it without an account

```
./gradlew :sample:installDebug
```

The app starts with an example project key and no Firebase. The test push is drawn by the SDK, and the tap and the deep link work.
Registration fails and says so on screen, and the events of the test push are refused by the server, because the project key and the
notification id are examples.

## Set up a real project

1. **Project key.** In the Espresso Notify dashboard create a project and copy its public key (it starts with `pk_`). Never use a
   secret key (`sk_`) in an app.
2. **Firebase.** In the Firebase console create a project and add an Android app with the application id of the sample
   (`com.espressonotify.android.sample`) or your own. Open the `google-services.json` it gives you and copy four values.
3. **Gradle properties.** Put the values in `~/.gradle/gradle.properties`, not in this repository:

   ```
   espresso.projectKey=pk_your_public_key
   espresso.firebase.appId=<mobilesdk_app_id>
   espresso.firebase.apiKey=<current_key>
   espresso.firebase.projectId=<project_id>
   espresso.firebase.senderId=<project_number>
   ```

   `SampleApplication` starts Firebase from them. An app that applies the `com.google.gms.google-services` plugin does not need this
   step: the plugin reads `google-services.json` itself.
4. **Push credentials.** In the dashboard, save the Firebase service account of the project so the server can send through FCM.
5. **The buttons.** Create a notification category with the identifier `offer_actions` and two buttons, `view` ("View offer", opens
   the app) and `dismiss` ("Not now"). The SDK fetches the categories after `register()` and draws the buttons of the category named
   in the push.
6. **Run** `./gradlew :sample:installDebug`, allow notifications, and tap "Send test push (image and buttons)".

Other optional properties: `espresso.apiUrl` (another API address; a release build only accepts `https`) and `espresso.testImageUrl`
(the image of the test push).

## What to try

- **Tap the notification.** The app opens, the SDK tracks the open, and the screen says which notification was tapped. The link of
  the test push is `espressosample://offers/spring`: the SDK starts it because its scheme and host are in the allow list, and the
  screen says `Deep link: offer "spring"`.
- **Tap a button.** `view` opens the app and reports a click; `dismiss` reports a click and removes the notification.
- **A push from the dashboard.** Register the device first, then send a push to the project from the dashboard. It takes the same
  path as the test push, with a real notification id.

## Tests

```
./gradlew :sample:testDebugUnitTest
```

`SampleTapsTest` runs on the JVM, without an emulator: it covers what a tap says and which links lead to a screen.

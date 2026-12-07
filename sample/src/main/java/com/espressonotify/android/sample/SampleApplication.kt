package com.espressonotify.android.sample

import android.app.Application
import com.espressonotify.android.core.EspressoConfig
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.core.LogLevel
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions

/**
 * Starts Firebase and Espresso Notify before any Activity: a push can wake the process with no Activity, and the SDK's
 * messaging service needs the SDK initialized to show it.
 */
class SampleApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        // Firebase from the values in Gradle properties (see README.md). An app that applies the google-services plugin
        // does not need this: the plugin initializes Firebase from google-services.json.
        if (BuildConfig.FIREBASE_APP_ID.isNotEmpty() && FirebaseApp.getApps(this).isEmpty()) {
            FirebaseApp.initializeApp(
                this,
                FirebaseOptions.Builder()
                    .setApplicationId(BuildConfig.FIREBASE_APP_ID)
                    .setApiKey(BuildConfig.FIREBASE_API_KEY)
                    .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
                    .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
                    .build(),
            )
        }

        EspressoNotify.initialize(
            this,
            EspressoConfig(
                // The public project key (pk_...). Never a secret key (sk_...).
                projectId = BuildConfig.ESPRESSO_PROJECT_KEY,
                baseUrl = BuildConfig.ESPRESSO_API_URL,
                logLevel = if (BuildConfig.DEBUG) LogLevel.INFO else LogLevel.ERROR,
                // A tap on a notification opens the link of the push, but only the ones listed here.
                handleDeepLinks = true,
                deepLinkAllowList = SampleTaps.DEEP_LINK_ALLOW_LIST,
            ),
        )
    }
}

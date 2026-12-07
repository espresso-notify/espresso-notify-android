package com.espressonotify.android.sample

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.espressonotify.android.core.EspressoNotify
import com.espressonotify.android.notifications.NotificationTapHandler
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.launch

/**
 * Sample Activity of the Espresso Notify Android SDK: a real push flow, from registration to a tap and a deep link.
 *
 *  1. The SDK is initialized in [SampleApplication].
 *  2. The device registers with its FCM token and fetches the notification categories (the buttons).
 *  3. "Send test push" hands the SDK a push built like one from the dashboard: the SDK draws it with its image and the
 *     buttons of its category, and reports `received`.
 *  4. A tap on the notification or on a button reaches [EspressoNotify.onNotificationOpened]; the Intent of the tap goes to
 *     [NotificationTapHandler.handle], which tracks the open (or the click) and returns the link.
 *  5. With `handleDeepLinks` the SDK starts the link of the push; `espressosample://offers/<slug>` arrives here as the Intent
 *     data and [SampleTaps.routeOf] turns it into a screen.
 *
 * A push sent from the dashboard takes the same path from step 4; see README.md for the Firebase and project setup.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private var tapListener: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())

        // The listener comes first: a tap that launched the app is kept for the first listener.
        tapListener = EspressoNotify.onNotificationOpened { event -> runOnUiThread { status.text = SampleTaps.describe(event) } }

        EspressoNotify.requestPermission(this) { permission -> status.text = "Notification permission: $permission" }
        register()
        handleIntent(intent)
    }

    /** A tap or a link that arrives while the Activity is alive. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        tapListener?.close()
        super.onDestroy()
    }

    /**
     * Registers the device and fetches the categories whose buttons the notifications carry. `register()` throws on failure,
     * so the sample catches it: with the example project key and no Firebase setup it fails, and says so on screen.
     */
    private fun register() {
        lifecycleScope.launch {
            try {
                EspressoNotify.devices.register()
                EspressoNotify.devices.registerCategories()
                status.text = "Registered. Send a test push."
            } catch (e: Exception) {
                Log.w(TAG, "Registration failed: ${e.message}")
                status.text = "Not registered: ${e.message}"
            }
        }
    }

    /** Hands the Intent to the SDK (a notification tap) and routes a link (the SDK opened it, or another app did). */
    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        // Tracks the open (or the click on a button) once, and returns what the SDK verified; null for an Intent that is not a tap.
        NotificationTapHandler.handle(intent)

        when (val route = SampleTaps.routeOf(intent.data?.toString())) {
            is SampleTaps.Route.Offer -> status.text = "Deep link: offer \"${route.slug}\""
            null -> Unit
        }
    }

    /**
     * Gives the SDK a push the way FCM does: the `data` the backend sends for a native Android token. The SDK shows the title,
     * the body, the image (downloaded by a worker) and the buttons of the category `offer_actions`, which must exist in the
     * project (README.md), and the tap carries the link.
     */
    private fun sendTestPush() {
        val data = mapOf(
            "notificationId" to TEST_NOTIFICATION_ID,
            "title" to "Flash sale",
            "body" to "Two hours left",
            "image" to BuildConfig.TEST_IMAGE_URL,
            "category" to "offer_actions",
            "url" to "espressosample://offers/spring",
        )
        val bundle = Bundle().apply {
            putString("from", "sample")
            putString("google.message_id", "0:sample-test-push")
            data.forEach { (key, value) -> putString(key, value) }
        }
        val handled = EspressoNotify.onMessageReceived(RemoteMessage(bundle))
        status.text = if (handled) "Test push sent to the SDK." else "The SDK did not take the test push."
    }

    // -------------------------------------------------------------------------------
    // UI — built in code so the sample stays small and has no resource plumbing.
    // -------------------------------------------------------------------------------

    private fun buildUi(): LinearLayout {
        status = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)

            addView(TextView(this@MainActivity).apply {
                text = "Espresso Notify"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                text = "Sample App"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                setPadding(0, 8, 0, 32)
            })

            addView(button("Send test push (image and buttons)", primary = true) { sendTestPush() })
            addView(button("Register again") { register() })

            addView(status)
        }
    }

    /** The same filled accent for the primary action and tinted-on-neutral for the others as the iOS sample. */
    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(if (primary) ACCENT_COLOR else SECONDARY_BACKGROUND_COLOR)
            setTextColor(if (primary) Color.WHITE else ACCENT_COLOR)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 24 }
            setOnClickListener { onClick() }
        }

    private companion object {
        const val TAG = "MainActivity"

        // The id of a push is a number the server gives; a test push uses an example one, which the server does not know,
        // so the events of this test push are refused by the server. A push from the dashboard has a real one.
        const val TEST_NOTIFICATION_ID = "8123"

        /** Same accent the iOS sample uses, so both samples read as one product. */
        val ACCENT_COLOR = Color.parseColor("#007AFF")
        val SECONDARY_BACKGROUND_COLOR = Color.parseColor("#E9E9EB")
    }
}

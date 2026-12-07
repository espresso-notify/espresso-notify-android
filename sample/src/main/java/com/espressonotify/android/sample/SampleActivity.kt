package com.espressonotify.android.sample

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.espressonotify.android.core.EspressoNotify

/**
 * Minimal smoke-test Activity for the :sample module.
 *
 * Verifies that the :espresso-notify AAR dependency resolves and that
 * the [EspressoNotify] facade is importable. Full SDK usage (initialize, register,
 * identify) is demonstrated in later integration test tasks (AND-26 / #840).
 */
class SampleActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Smoke: verify Espresso is resolvable from the consuming app context.
        // Full initialization requires a google-services.json (FCM) and a pk_ project key.
        val version = EspressoNotify.version
        android.util.Log.d("SampleActivity", "Espresso Notify SDK version: $version")
    }
}

package com.espressonotify.android.testing

import android.content.Context
import android.content.Intent
import com.espressonotify.android.notifications.PayloadExtras
import com.espressonotify.android.notifications.TapSigner

/**
 * Gives a hand-made tap Intent the proof the SDK puts on the ones it builds (see [TapSigner]): the tests that exercise how a
 * tap is read build the extras by hand, and without the tag the SDK rightly treats them as forged. The tag covers the extras
 * the Intent has when this is called, so it is the last call.
 */
internal fun Intent.signedFor(context: Context, notificationId: Long, url: String? = null, actionId: String? = null): Intent =
    putExtra(TapSigner.EXTRA_TAG, TapSigner.tag(context, notificationId, url, actionId, PayloadExtras.read(this, notificationId)))

/**
 * Storage package — encrypted local persistence.
 *
 * [SecureStore]: EncryptedSharedPreferences / Android Keystore.
 *   Stores: push_token, device_id (UUID, never ANDROID_ID), external_id,
 *           permission status (for foreground recheck), offline-event queue.
 *
 * device_id is app-scoped and stable across sessions; regenerated only on
 * wipe/reinstall (new row on register — create-only semantics).
 */
package com.espressonotify.android.storage

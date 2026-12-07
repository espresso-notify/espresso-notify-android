/**
 * Storage package — encrypted local persistence.
 *
 * [SecureStore] (AND-21 / #835): EncryptedSharedPreferences / Android Keystore.
 *   Stores: push_token, device_id (UUID, never ANDROID_ID), external_id,
 *           permission status (for foreground recheck), offline-event queue.
 *
 * device_id is app-scoped and stable across sessions; regenerated only on
 * wipe/reinstall (new row on register — create-only semantics for #813).
 *
 * Implementation added in AND-21 (#835).
 */
package com.espressonotify.android.storage

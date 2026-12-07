/**
 * Notifications package — display layer.
 *
 * [ChannelManager] (AND-11 / #825): version-aware channel creation (D14).
 * [NotificationFactory] (AND-11 / #825): NotificationCompat builder, BigText/BigPicture.
 * [EspressoDismissReceiver] (AND-12 / #826): delete-intent → trackDismissed.
 * [EspressoActionReceiver] (AND-13 / #827): action button intents → trackClick.
 * [CategoryManager] (AND-2 / #816 fetch+cache wiring; AND-13 / #827 full rendering):
 *   GET /v1/notifications/categories → cached raw JSON → NotificationCompat.Action +
 *   RemoteInput, via IntentFactory.action() PendingIntents.
 *
 * Implementation added in AND-11..AND-13 (#825–#827).
 */
package com.espressonotify.android.notifications

/**
 * Notifications package — display layer.
 *
 * [ChannelManager]: version-aware channel creation.
 * [NotificationFactory]: NotificationCompat builder, BigText/BigPicture.
 * [EspressoDismissReceiver]: delete-intent → trackDismissed.
 * [EspressoActionReceiver]: action button intents → trackClick.
 * [CategoryManager] (fetch+cache wiring; full rendering):
 *   GET /v1/notifications/categories → cached raw JSON → NotificationCompat.Action +
 *   RemoteInput, via IntentFactory.action() PendingIntents.
 */
package com.espressonotify.android.notifications

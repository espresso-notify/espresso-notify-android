/**
 * Messaging package — FCM provider and token management.
 *
 * [EspressoMessagingService] (AND-8 / #822): FirebaseMessagingService subclass.
 *  - [onMessageReceived]: display + trackReceived; crash-safe (D18).
 *  - [onNewToken]: unregister old token (D17) → re-register → recordLifecycle.
 *
 * [FcmProvider] (AND-8 / #822): getToken() / deleteToken() coroutine adapters.
 *
 * Implementation added in AND-8 (#822).
 */
package com.espressonotify.android.messaging

/**
 * Messaging package — FCM provider and token management.
 *
 * [EspressoMessagingService]: FirebaseMessagingService subclass.
 *  - [onMessageReceived]: display + trackReceived; crash-safe.
 *  - [onNewToken]: unregister old token → re-register → recordLifecycle.
 *
 * [FcmProvider]: getToken() / deleteToken() coroutine adapters.
 */
package com.espressonotify.android.messaging

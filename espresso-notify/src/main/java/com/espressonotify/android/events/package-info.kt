/**
 * Events package — analytics and lifecycle tracking.
 *
 * [EventTracker] (AND-16 / #830): POST /v1/notifications/track (silent, 204, idempotent).
 * [LifecycleRecorder] (AND-15 / #829): POST /v1/devices/lifecycle (kind=permission|subscription|identity).
 * [AutoTracking] (AND-17 / #831): ProcessLifecycleOwner foreground-observer, tap/received/dismiss.
 * [OfflineQueue] (AND-18 / #832): WorkManager-backed retry with backoff.
 *
 * Implementation added in AND-14..AND-18 (#828–#832).
 */
package com.espressonotify.android.events

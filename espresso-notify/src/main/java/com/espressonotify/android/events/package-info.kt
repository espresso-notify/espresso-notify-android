/**
 * Events package — analytics and lifecycle tracking.
 *
 * [EventTracker]: POST /v1/notifications/track (silent, 204, idempotent).
 * [LifecycleRecorder]: POST /v1/devices/lifecycle (kind=permission|subscription|identity).
 * [AutoTracking]: ProcessLifecycleOwner foreground-observer, tap/received/dismiss.
 * [OfflineQueue]: WorkManager-backed retry with backoff.
 */
package com.espressonotify.android.events

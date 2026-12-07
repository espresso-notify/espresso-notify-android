# Espresso Notify consumer rules, packaged in the AAR. They keep only what the system or WorkManager creates by class name
# (NSDK-10 AC1). The public API needs no rule: the app that calls it already references it.

# Declared in the library manifest; the system creates them by name.
-keep class com.espressonotify.android.messaging.EspressoMessagingService { <init>(); }
-keep class com.espressonotify.android.notifications.EspressoDismissReceiver { <init>(); }
-keep class com.espressonotify.android.notifications.EspressoActionReceiver { <init>(); }

# WorkManager creates a worker by class name with this constructor.
-keep class com.espressonotify.android.events.EventQueueWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }
-keep class com.espressonotify.android.notifications.RichNotificationWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }

/**
 * Device package — device information collection.
 *
 * [DeviceInfoCollector] (AND-5 / #819):
 *   - app_version via PackageManager (VERSION_NAME)
 *   - os_version via Build.VERSION.RELEASE
 *   - timezone IANA via TimeZone.getDefault().id (powers #709 quiet-hours)
 *   - language BCP-47 via Locale.getDefault().toLanguageTag()
 *   - device_id: stable UUID in SecureStore (never ANDROID_ID or advertising ID)
 *
 * Geo (country/region/city) is NOT collected — server-side via MaxMind GeoIP.
 *
 * Implementation added in AND-5 (#819).
 */
package com.espressonotify.android.device

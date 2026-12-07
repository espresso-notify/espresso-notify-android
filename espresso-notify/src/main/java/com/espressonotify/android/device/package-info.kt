/**
 * Device package — device information collection.
 *
 * [DeviceInfoCollector]:
 *   - app_version via PackageManager (VERSION_NAME)
 *   - os_version via Build.VERSION.RELEASE
 *   - timezone IANA via TimeZone.getDefault().id (powers quiet-hours)
 *   - language BCP-47 via Locale.getDefault().toLanguageTag()
 *   - device_id: stable UUID in SecureStore (never ANDROID_ID or advertising ID)
 *
 * Geo (country/region/city) is NOT collected — server-side via MaxMind GeoIP.
 */
package com.espressonotify.android.device

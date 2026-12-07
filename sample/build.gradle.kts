plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

/** A Gradle property, or [default]. Quotes and backslashes are dropped so a value cannot break the generated BuildConfig. */
fun property(name: String, default: String): String =
    (providers.gradleProperty(name).orNull ?: default).replace("\"", "").replace("\\", "")

android {
    namespace = "com.espressonotify.android.sample"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.espressonotify.android.sample"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"

        // The values below come from Gradle properties (~/.gradle/gradle.properties or -P), never from this file: see README.md.
        // The defaults are examples, so the sample builds and runs without any account; with them it cannot register or receive.
        buildConfigField("String", "ESPRESSO_PROJECT_KEY", "\"${property("espresso.projectKey", "pk_example_project_key")}\"")
        buildConfigField("String", "ESPRESSO_API_URL", "\"${property("espresso.apiUrl", "https://api.espressonotify.com")}\"")
        buildConfigField("String", "TEST_IMAGE_URL", "\"${property("espresso.testImageUrl", "https://www.gstatic.com/webp/gallery/1.jpg")}\"")
        // The Firebase project of the app (the values of google-services.json); empty means Firebase is not set up.
        buildConfigField("String", "FIREBASE_APP_ID", "\"${property("espresso.firebase.appId", "")}\"")
        buildConfigField("String", "FIREBASE_API_KEY", "\"${property("espresso.firebase.apiKey", "")}\"")
        buildConfigField("String", "FIREBASE_PROJECT_ID", "\"${property("espresso.firebase.projectId", "")}\"")
        buildConfigField("String", "FIREBASE_SENDER_ID", "\"${property("espresso.firebase.senderId", "")}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Depend on the library module — validates AAR integration locally (AND-1 smoke)
    implementation(project(":espresso-notify"))

    implementation(libs.core.ktx)
    implementation(libs.appcompat)
    implementation(libs.lifecycle.runtime)

    // Plain JVM tests of the tap and deep link routing (no emulator).
    testImplementation(libs.junit)
}

// NSDK-10 AC1 (T45): the R8 build of the sample keeps, unrenamed and with the constructor the system or WorkManager calls, every
// class of the SDK that is created by name. It reads the mapping R8 writes, so it fails the build when a rule is wrong.
val verifyReleaseKeeps = tasks.register("verifyReleaseKeeps") {
    val mapping = layout.buildDirectory.file("outputs/mapping/release/mapping.txt")
    val reflective = mapOf(
        "com.espressonotify.android.messaging.EspressoMessagingService" to "()",
        "com.espressonotify.android.notifications.EspressoDismissReceiver" to "()",
        "com.espressonotify.android.notifications.EspressoActionReceiver" to "()",
        "com.espressonotify.android.events.EventQueueWorker" to "(android.content.Context,androidx.work.WorkerParameters)",
        "com.espressonotify.android.notifications.RichNotificationWorker" to "(android.content.Context,androidx.work.WorkerParameters)",
    )
    inputs.files(mapping)
    doLast {
        val file = mapping.get().asFile
        check(file.exists()) { "R8 wrote no mapping at $file: is minification on for the release build?" }
        val lines = file.readLines()
        for ((name, constructor) in reflective) {
            val header = lines.indexOfFirst { it.startsWith("$name -> ") }
            check(header >= 0) { "R8 removed $name, which the system or WorkManager creates by name" }
            check(lines[header] == "$name -> $name:") { "R8 renamed $name: ${lines[header]}" }
            val members = lines.drop(header + 1).takeWhile { it.startsWith(" ") || it.startsWith("#") }
            // A member line reads "1:4:void <init>(args):110:110 -> <init>": line ranges before and after the signature.
            val init = Regex("""void <init>${Regex.escape(constructor)}(:\d+:\d+)? -> <init>$""")
            check(members.any { init.containsMatchIn(it) }) {
                "R8 removed or renamed the constructor <init>$constructor of $name"
            }
        }
    }
}
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(verifyReleaseKeeps) }

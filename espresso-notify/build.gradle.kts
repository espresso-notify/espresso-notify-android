// Imports must precede plugins block in Gradle Kotlin DSL
import com.vanniktech.maven.publish.AndroidSingleVariantLibrary
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.SourcesJar
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.vanniktech.publish)
    // Dokka must be applied here so vanniktech can wire the -javadoc.jar task (AND-3 / #817)
    alias(libs.plugins.dokka)
}

val sdkVersion: String = providers.gradleProperty("espressoSdkVersion").get()

android {
    namespace = "com.espressonotify.android"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        // A library has no targetSdk of its own; the tests and the lint check run against the one below.
        consumerProguardFiles("consumer-rules.pro")

        buildConfigField("String", "DEFAULT_API_URL", "\"https://api.espressonotify.com\"")
        // The one definition of the SDK version is `espressoSdkVersion` in gradle.properties: the generated BuildConfig below and
        // the Maven version read it, and SdkVersionTest asserts the runtime value equals it.
        buildConfigField("String", "SDK_VERSION", "\"${sdkVersion}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        // Explicitly declare release so vanniktech can resolve the "release" variant (AND-3).
        // minifyEnabled stays false — consumer app minifies; enabling here breaks keep rules (D6).
        release {
            isMinifyEnabled = false
            consumerProguardFiles("consumer-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        targetSdk = libs.versions.targetSdk.get().toInt()
        unitTests {
            isIncludeAndroidResources = true
        }
    }

}

// A public declaration says so, and has its type written out: the public API is what the integrator compiles against and
// what the binary compatibility validator locks (NSDK-08 AC2).
kotlin {
    explicitApi()
}

dependencies {
    // Coroutines (Android + play-services for FCM Task.await())
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play.services)

    // HTTP transport
    implementation(libs.okhttp)

    // AndroidX core
    implementation(libs.core.ktx)

    // AND-21: EncryptedSharedPreferences for Keystore-backed AES256-GCM storage
    implementation(libs.security.crypto)

    // Activity: ComponentActivity and ActivityResultContracts are in the public signature of the permission request
    // (AND-9 / #823), so the app sees them as api (NSDK-10 AC2).
    api(libs.activity.ktx)

    // play-services-base (through firebase-messaging) drags in androidx.fragment 1.1.0, and the activity lint check
    // InvalidFragmentVersionForActivityResult fails the release lint on registerForActivityResult below 1.3.0. The constraint
    // lifts the version that Gradle resolves; it adds no fragment code unless something else already brings the library.
    constraints {
        implementation(libs.fragment) {
            because("InvalidFragmentVersionForActivityResult: the version that play-services-base brings is older than 1.3.0")
        }
    }

    // Lifecycle: ProcessLifecycleOwner for foreground detection (AND-10)
    implementation(libs.lifecycle.process)

    // WorkManager: expedited workers for rich media download (AND-11)
    implementation(libs.workmanager)

    // Play Integrity standard requests: EspressoNotify.attest() (NSDK-07 AC5). Only the thin adapter of the attest package uses it.
    implementation(libs.play.integrity)

    // FCM: api() so the consuming app can extend FirebaseMessagingService; required at runtime
    api(libs.firebase.messaging)

    // Test
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.coroutines.test)
    // MockWebServer for HttpTransport unit tests (AND-4 / #818)
    testImplementation(libs.mockwebserver)
    // Robolectric for DeviceInfoCollector unit tests (AND-5 / #819)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // WorkManager testing helpers: WorkManagerTestInitializer for unit tests (AND-11 / #825)
    testImplementation(libs.workmanager.testing)
}

// --- Maven Central (Central Portal) publish config (AND-3 / #817) ---
mavenPublishing {
    // Explicit variant + javadoc/sources config — future-proofed against debug variant addition.
    // Dokka 2.x renamed the HTML task to "dokkaGeneratePublicationHtml" (AND-3 / #817).
    configure(
        AndroidSingleVariantLibrary(
            javadocJar = JavadocJar.Dokka("dokkaGeneratePublicationHtml"),
            sourcesJar = SourcesJar.Sources(),
            variant = "release",
        )
    )

    coordinates(
        groupId    = project.findProperty("GROUP") as String? ?: "com.espressonotify",
        artifactId = "espresso-notify-android",
        version    = sdkVersion,
    )

    pom {
        name.set("Espresso Notify Android SDK")
        description.set("Native Android push notifications SDK for Espresso Notify: Kotlin, FCM, minSdk 24")
        url.set("https://docs.espressonotify.com/docs/sdks/android")

        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("repo")
            }
        }

        developers {
            developer {
                id.set("espresso-notify")
                name.set("Espresso Notify")
                url.set("https://espressonotify.com")
            }
            developer {
                id.set("AndreyPassos")
                name.set("Andrey Passos")
                url.set("https://github.com/AndreyPassos")
            }
        }

        scm {
            url.set("https://github.com/espresso-notify/espresso-notify-android")
            connection.set("scm:git:git://github.com/espresso-notify/espresso-notify-android.git")
            developerConnection.set("scm:git:ssh://git@github.com/espresso-notify/espresso-notify-android.git")
        }
    }

    // Sonatype Central Portal (OSSRH retired 2025-06-30).
    // In vanniktech 0.36.0 the SonatypeHost param was removed; Central Portal is the only target.
    publishToMavenCentral(automaticRelease = true)

    // Signing applies only when the release keys are present (CI secrets, AND-27; never committed), so a build and
    // publishToMavenLocal work on a machine without them. Gradle exposes ORG_GRADLE_PROJECT_signingInMemoryKey as a project
    // property; the file based keys use the signing.* properties.
    if (project.hasProperty("signingInMemoryKey") || project.hasProperty("signing.keyId")) {
        signAllPublications()
    }
}

// NSDK-10 AC6 (T45): the manifest inside the AAR carries no comments. The AAR is a zip, and a comment in its manifest would be
// shipped to every app that merges it.
val verifyAarManifest = tasks.register("verifyAarManifest") {
    val aar = tasks.named("bundleReleaseAar").flatMap { (it as org.gradle.api.tasks.bundling.AbstractArchiveTask).archiveFile }
    inputs.files(aar)
    doLast {
        ZipFile(aar.get().asFile).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes().toString(Charsets.UTF_8)
            check(!manifest.contains("<!--")) { "the manifest inside the AAR has a comment" }
        }
    }
}
tasks.matching { it.name == "bundleReleaseAar" }.configureEach { finalizedBy(verifyAarManifest) }

// API reference (Dokka): the guides of docs/Module.md are the module page, and a public symbol without KDoc fails the build.
dokka {
    moduleName.set("Espresso Notify Android SDK")
    dokkaSourceSets.configureEach {
        includes.from("docs/Module.md")
        reportUndocumented.set(true)
        // The root package holds only BuildConfig, generated by AGP; it is not part of the API the SDK promises.
        perPackageOption {
            matchingRegex.set("""^com\.espressonotify\.android$""")
            suppress.set(true)
        }
    }
    dokkaPublications.html {
        failOnWarning.set(true)
    }
}

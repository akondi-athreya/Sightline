plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

/**
 * The session trace: a bounded, thread-safe record of what the app did, rendered as the one file a
 * non-technical user can send back.
 *
 * ## Why this is a module of its own
 *
 * The trace is written from three places that do not otherwise know about each other: the camera
 * module (bind, lens, zoom, capture, the analysis pipeline), the feature-camera module (the coach
 * bridge and the viewfinder's controls) and the app module (navigation, the capture path and the
 * self-test). The app module depends on the other two, so a trace class that lived in `:app` could
 * not be reached from `:camera` without inverting that graph and making Gradle fail on a circular
 * project dependency. A tiny library both of them depend on is the only arrangement in which all
 * three seams can write to one process-wide buffer.
 *
 * ## Why there is no Android plugin feature beyond `kotlin-android` here
 *
 * `TraceEvent`, `TraceRecorder`, `Trace` and `TraceReport` import nothing from the Android framework
 * on purpose - that is what lets the ring buffer, the throttle and both renderers be proven in a JVM
 * unit test on the build machine, on a project whose whole problem is a phone nobody can attach to.
 * The Android half of the feature (reading `Build`, the screen metrics, writing the file and
 * opening the share sheet) lives in the app module, where a `Context` already exists.
 */
android {
    namespace = "app.sightline.trace"
    compileSdk = 36
    defaultConfig { minSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation(libs.junit)
    // A real JSON parser for the renderer's round-trip test. `org.json` is a throwing stub inside
    // an Android unit test, which is why the same dependency is added here as a *test* artifact:
    // on the JVM it is the genuine implementation, so parsing the report proves the escaping.
    testImplementation(libs.org.json)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

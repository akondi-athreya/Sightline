plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "app.sightline.coach"
    compileSdk = 36
    defaultConfig { minSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.junit)

    // MediaPipe Tasks Vision: the DEFAULT subject detector, used by
    // detect/MediaPipeSubjectDetector.kt. Bundled model, Apache-2.0, no Google Play services
    // and no network needed at runtime, and - the reason it replaced ML Kit as the default -
    // it segments *people*, so a large plant or a doorway can no longer win over the person
    // the user is photographing.
    // Version resolved from
    // https://dl.google.com/dl/android/maven2/com/google/mediapipe/tasks-vision/maven-metadata.xml
    // (latest = release = 1.5.0, lastUpdated 20261218165529). The AAR carries its native
    // libraries, so no extra packaging step is required; com.google.mediapipe:tasks-core
    // comes in transitively and is where BaseOptions and Delegate live.
    // Written as a literal coordinate for the same reason as the ML Kit line below: the
    // version catalogue is outside this task's write scope.
    implementation("com.google.mediapipe:tasks-vision:1.5.0")

    // ML Kit object detection, bundled flavour: the FALLBACK detector, used by
    // detect/MlKitSubjectDetector.kt only when the MediaPipe model asset is not packaged in
    // the APK (see chooseDetector in detect/MediaPipeSubjectDetector.kt). Kept deliberately:
    // dropping it would make a build with a missing asset ship with no detector at all, and
    // a worse detector is still better than none. Its model ships inside the AAR, so it
    // works offline with no API key and no Google Play services model download.
    // Version resolved from
    // https://dl.google.com/dl/android/maven2/com/google/mlkit/object-detection/maven-metadata.xml
    // (latest stable 17.0.2).
    implementation("com.google.mlkit:object-detection:17.0.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

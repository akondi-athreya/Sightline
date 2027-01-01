plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "app.sightline.coach"
    compileSdk = 36
    defaultConfig { minSdk = 28 }
    // The model is read straight from the APK, which only works when it is stored unpacked.
    androidResources { noCompress += "tflite" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    // The guidance solver traces the measured subject box so the next session report can
    // measure the detector's jitter - the number that was missing when the frame flickered.
    implementation(project(":trace"))
    testImplementation(libs.junit)

    // MediaPipe Tasks Vision: the subject detector, used by detect/MediaPipeSubjectDetector.kt.
    // Bundled model, Apache-2.0, no Google Play services and no network needed at runtime, and -
    // the reason it replaced ML Kit - it segments *people*, so a large plant or a doorway can no
    // longer win over the person the user is photographing.
    //
    // Version comes from gradle/libs.versions.toml, because the tasks-core AAR's own manifest
    // declares minSdkVersion 28 and therefore sets this module's floor: one place to look when
    // deciding whether the app can support an older Android release.
    //
    // The native libraries are NOT in this AAR. tasks-vision carries none; they arrive
    // transitively from com.google.mediapipe:tasks-core (arm64-v8a, armeabi-v7a, x86_64 only - no
    // 32-bit x86), which is also where BaseOptions and Delegate live. If a MediaPipe type ever
    // becomes part of this module's public API, this line has to become `api`, or a consumer module
    // such as :feature-camera will fail to resolve it.
    //
    // No ML Kit fallback detector is declared here. The detector set is MediaPipe only.
    implementation(libs.mediapipe.tasks.vision)
    implementation(libs.litert)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

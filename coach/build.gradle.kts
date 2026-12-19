plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "app.sightline.coach"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    testImplementation(libs.junit)

    // ML Kit object detection, bundled flavour: the model ships inside the AAR, so subject
    // detection works offline with no API key and no Google Play services model download.
    // Version resolved from
    // https://dl.google.com/dl/android/maven2/com/google/mlkit/object-detection/maven-metadata.xml
    // (latest stable 17.0.2). Written as a literal coordinate because the version catalogue
    // in gradle/libs.versions.toml is outside this task's write scope; moving it there as
    // `libs.mlkit.object.detection` is the tidier end state.
    implementation("com.google.mlkit:object-detection:17.0.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

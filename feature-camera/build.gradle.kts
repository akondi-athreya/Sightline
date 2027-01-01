plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.sightline.feature_camera"
    compileSdk = 36
    defaultConfig { minSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests {
            // Robolectric needs the merged manifest and the real resources: the permission tests
            // below drive CameraPermissionState, which asks the Activity and the PackageManager for
            // facts that only exist once the manifest has been merged.
            isIncludeAndroidResources = true
        }
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":camera"))
    implementation(project(":trace"))
    implementation(project(":coach"))
    implementation(project(":pose"))
    implementation(project(":core-ui"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
    // Robolectric for the permission state machine: it needs a Context, an Activity and a
    // PackageManager, but no camera, and it is the one place the "a request before the launcher was
    // registered must not be recorded as an ask" bug can be pinned down in a second.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.exifinterface)
    testImplementation(libs.androidx.test.core)
    // JUnit 5 is available so a test may use either API; the vintage engine runs the JUnit 4
    // tests that make up most of this module.
    testImplementation(libs.junit.jupiter)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

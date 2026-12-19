plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.sightline"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.sightline"
        minSdk = 28
        targetSdk = 36
        // Real phones are arm; the x86 emulator images add ~28 MB of native libraries to
        // every install for no user benefit. A debug build for an emulator can re-enable them.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        versionCode = 1
        versionName = "0.1.0-p0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":core-ui"))
    implementation(project(":camera"))
    implementation(project(":coach"))
    implementation(project(":pose"))
    implementation(project(":render"))
    implementation(project(":edit"))
    implementation(project(":library"))
    implementation(project(":feature-camera"))
    implementation(project(":feature-develop"))
    implementation(project(":feature-library"))
    implementation(project(":feature-onboarding"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.camera.core)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

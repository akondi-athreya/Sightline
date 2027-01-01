import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

/**
 * Release signing inputs, read from `local.properties` first and the environment second.
 *
 * Why a file plus an environment fallback: a developer machine keeps the keystore path and the
 * passwords in `local.properties`, which is git-ignored and never leaves the machine, while CI has
 * no such file and exports them as secrets. Reading both means one build script serves both without
 * a second build type.
 *
 * Why nothing is committed and nothing is defaulted: a keystore password in the repository is a
 * password that has to be rotated, and a hard-coded one would be worse than no signing at all.
 */
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use { stream -> load(stream) }
    }
}

/** Looks a signing input up in local.properties, then the environment, ignoring blanks. */
fun signingValue(propertyKey: String, environmentKey: String): String? =
    localProperties.getProperty(propertyKey)?.trim()?.takeIf { value -> value.isNotEmpty() }
        ?: System.getenv(environmentKey)?.trim()?.takeIf { value -> value.isNotEmpty() }

/**
 * The four inputs a signing config needs, held together so the build script never handles a
 * partially configured keystore.
 */
data class ReleaseSigningInputs(
    val storeFilePath: String,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String,
)

/**
 * The release signing inputs, or null when any of the four is missing.
 *
 * Partial configuration is treated as absent on purpose: a keystore path with no password fails
 * later, with a message about a keystore rather than about the property that was never set.
 */
val releaseSigningInputs: ReleaseSigningInputs? = run {
    val storeFilePath = signingValue("sightline.release.storeFile", "SIGHTLINE_RELEASE_STORE_FILE")
    val storePassword =
        signingValue("sightline.release.storePassword", "SIGHTLINE_RELEASE_STORE_PASSWORD")
    val keyAlias = signingValue("sightline.release.keyAlias", "SIGHTLINE_RELEASE_KEY_ALIAS")
    val keyPassword =
        signingValue("sightline.release.keyPassword", "SIGHTLINE_RELEASE_KEY_PASSWORD")
    if (storeFilePath != null && storePassword != null && keyAlias != null && keyPassword != null) {
        ReleaseSigningInputs(storeFilePath, storePassword, keyAlias, keyPassword)
    } else {
        null
    }
}

val hasReleaseSigning = releaseSigningInputs != null

android {
    namespace = "app.sightline"
    // CropModel maps its model straight from the APK, which only works when it is stored unpacked.
    androidResources { noCompress += "tflite" }
    compileSdk = 36
    // -Psightline.forPhones: the test build people download. Packed small, without the emulator's parts.
    val forPhones = providers.gradleProperty("sightline.forPhones").isPresent
    if (forPhones) {
        packaging {
            dex.useLegacyPackaging = true
            jniLibs.useLegacyPackaging = true
        }
    }

    defaultConfig {
        applicationId = "app.sightline"
        minSdk = 28
        targetSdk = 36
        // Real phones are arm. The x86_64 emulator library is added back in the debug build type
        // below; adding it here would put ~16 MB of native code no phone uses into every release.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        // versionCode is the commit count: monotonic, collision-free, no manual bump.
        // versionName lives in gradle.properties so a release is a one-line change.
        // sightline.ahead builds "the next version" for the emulator's update test.
        versionCode = (providers.exec {
            commandLine("git", "rev-list", "--count", "HEAD")
        }.standardOutput.asText.get().trim().toIntOrNull() ?: 1) +
            (providers.gradleProperty("sightline.ahead").orNull?.toInt() ?: 0)
        versionName = providers.gradleProperty("sightline.versionName").getOrElse("0.9.0")
        // Required for `connectedDebugAndroidTest` to find anything at all. AGP's default runner is
        // the pre-JUnit4 `android.test.InstrumentationTestRunner`, which cannot run a
        // @RunWith(AndroidJUnit4::class) class and reports zero tests rather than failing - the
        // emulator job would then go green having executed nothing. Named explicitly so the job
        // either runs the tests or fails.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    /**
     * A STABLE debug signing config.
     *
     * WHY this exists: the default debug keystore is generated fresh in `~/.android` on every
     * machine, and a CI runner starts with none — so every CI build was signed with a different
     * key. Android refuses to install an APK over one signed by a different key, which is exactly
     * the "app was not installed" failure on an update. Committing a shared debug key makes every
     * build update the previous one.
     *
     * This key is PUBLIC and must never sign a release: the release config below is separate, and
     * a release build that cannot find its own keystore falls back to this one only so a QA build
     * installs — never for anything distributed.
     */
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/sightline-debug.jks")
            storePassword = "sightlinedebug"
            keyAlias = "sightline-debug"
            keyPassword = "sightlinedebug"
        }
    }

    /**
     * The release signing config, created only when its inputs exist.
     *
     * Why it is not created unconditionally: an empty config still makes the build type "signed" as
     * far as Gradle is concerned, and the failure moves from configuration time to `apksigner`.
     */
    signingConfigs {
        val inputs = releaseSigningInputs
        if (inputs != null) {
            create("release") {
                storeFile = rootProject.file(inputs.storeFilePath)
                storePassword = inputs.storePassword
                keyAlias = inputs.keyAlias
                keyPassword = inputs.keyPassword
            }
        }
    }

    buildTypes {
        debug {
            // The emulator escape hatch. MediaPipe's tasks-core publishes x86_64 only - there is no
            // 32-bit x86 library - so an x86 emulator image cannot run the detector and would die
            // on the first System.loadLibrary. The arm filters are repeated here so the set is
            // correct whether AGP unions build-type filters with defaultConfig or replaces them.
            ndk { abiFilters += if (forPhones) listOf("arm64-v8a", "armeabi-v7a") else listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        }
        release {
            /**
             * Why the debug keystore is the fallback: `assembleRelease` used to emit an unsigned
             * APK, which fails `adb install` with INSTALL_PARSE_FAILED_NO_CERTIFICATES, and
             * sideloading a release build onto a review device is how the device matrix is filled.
             * A debug-signed build installs and behaves like the release build everywhere except
             * the signature.
             *
             * Why that fallback cannot quietly ship: RELEASE_SIGNING_CONFIGURED is false in the
             * APK's BuildConfig, and a warning is logged at configuration time, so a release that
             * was debug-signed is detectable both by a CI grep and at runtime.
             */
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            buildConfigField("boolean", "RELEASE_SIGNING_CONFIGURED", hasReleaseSigning.toString())

            // The app shipped unshrunk MediaPipe and Compose: ~21.7 MB of native libraries plus
            // every class nothing calls. R8 also removes the debug-only probe from a release APK.
            isMinifyEnabled = true
            isShrinkResources = true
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
    testOptions {
        unitTests {
            // Robolectric reads the merged manifest and the real resources, so the theme, the
            // declared CAMERA permission and the ComponentActivity from ui-test-manifest are all
            // visible to a JVM test. Without this the permission tests would assert against an
            // empty manifest and prove nothing.
            isIncludeAndroidResources = true
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

if (!hasReleaseSigning) {
    logger.warn(
        "Sightline: no release signing inputs found (sightline.release.* in local.properties or " +
            "SIGHTLINE_RELEASE_* in the environment). The release build type falls back to the " +
            "debug keystore, so this APK is installable but is NOT publishable.",
    )
}

dependencies {
    implementation(project(":core-ui"))
    implementation(project(":trace"))
    implementation(project(":camera"))
    implementation(project(":coach"))
    implementation(project(":edit"))
    implementation(project(":library"))
    implementation(project(":feature-camera"))
    implementation(project(":feature-develop"))
    implementation(project(":feature-library"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.camera.core)
    // The self-test binds a real PreviewView to prove the camera can be opened.
    implementation(libs.camera.view)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    // Used directly by MainActivity, which moves the probe report to Dispatchers.IO.
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    // JVM unit tests. Robolectric is what makes the permission state machine, the MediaStore
    // publish path and the shell's navigation testable without a device: each needs a real Android
    // runtime (a Context, a ContentResolver, an Activity) but not a camera, and each has shipped a
    // bug that a JVM test would have caught in seconds.
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)

    // Instrumentation. These run on the emulator only, because they launch the activity, bind the
    // camera and press the shutter.
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.camera.lifecycle)
    androidTestImplementation(libs.kotlinx.coroutines.android)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    // Test-only manifest entries, debug variant only: the empty ComponentActivity that
    // SelfTestInstrumentedTest drives, so the self-test gets a window without a viewfinder
    // competing for the one camera.
    debugImplementation(libs.compose.ui.test.manifest)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

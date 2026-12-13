import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

plugins {
    alias(libs.plugins.android.application)
}

// Added 2026-10-16, explicit user direction: with 3 devices in play, a static version string
// gave no way to look at any one phone and know when it was last actually built/flashed -- every
// rebuild this whole session showed the identical "1.1 (build 2)" regardless of real code
// changes. Recomputed fresh on every Gradle evaluation (i.e. every build), so it's a genuine
// per-build timestamp, not tied to git/CI. versionCode is minutes since a fixed 2024-01-01 base
// (not raw epoch millis/seconds, which would overflow Android's versionCode Int range) --
// comfortably fits an Int for ~3900 years from that base. versionName is the human-readable form
// of the exact same timestamp, shown on-screen via MainActivity.showVersionLabel()'s existing
// "Version %1$s (build %2$d)" label -- so just looking at the phone now tells you exactly when
// (and by extension which fixes) that build was made.
val buildTimestamp: LocalDateTime = LocalDateTime.now()
val versionCodeEpochBase: LocalDateTime = LocalDateTime.of(2024, 1, 1, 0, 0)
val computedVersionCode: Int = ChronoUnit.MINUTES.between(versionCodeEpochBase, buildTimestamp).toInt()
val computedVersionName: String = buildTimestamp.format(DateTimeFormatter.ofPattern("yyyy.MM.dd-HHmm"))

android {
    namespace = "com.rtvance.lockdownlauncher"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.rtvance.lockdownlauncher"
        minSdk = 31
        targetSdk = 36
        versionCode = computedVersionCode
        versionName = computedVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.gridlayout)
    implementation(libs.google.zxing.core)
    implementation(libs.androidx.security.crypto)
    implementation(libs.awxkee.avif.coder)
    implementation(libs.squareup.okhttp)
    implementation(libs.mediapipe.tasks.text)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.recyclerview)
    testImplementation(libs.junit)
    // Real org.json for JVM unit tests (Android's own org.json is a stub off-device).
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
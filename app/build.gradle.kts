plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.github.takahirom.roborazzi")
}

// The version code is the number of commits on the checked-out branch: it grows with every commit, which is what
// Android (no downgrade) and the over-the-air update (only a higher number is taken, Ota.kt) need. Commit before
// publishing a build (tools/server/README.md), so that a published number names one commit.
fun git(vararg args: String): String = try {
    providers.exec { commandLine("git", *args); workingDir = rootDir; isIgnoreExitValue = true }.standardOutput.asText.get().trim()
} catch (e: Exception) { "" }
val commitCount = git("rev-list", "--count", "HEAD").toIntOrNull() ?: 1
val commitId = git("rev-parse", "--short=10", "HEAD").ifEmpty { "0000000" } + if (git("status", "--porcelain", "--untracked-files=no").isEmpty()) "" else "-dirty"

android {
    namespace = "dev.karooride"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.karooride"
        minSdk = 26
        targetSdk = 34
        versionCode = commitCount
        versionName = "0.1"
        buildConfigField("String", "COMMIT", "\"$commitId\"")
    }
    buildTypes {
        // What goes on the Karoo: optimised by R8 and not debuggable (a debug build takes 220–490 ms to change page on
        // this processor). Signed with the debug key, so it installs over earlier builds from the same computer.
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { it.systemProperties["robolectric.pixelCopyRenderMode"] = "hardware" }
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation(files("libs/android_antlib_4-16-0.aar"))
    // Reads mapsforge map files, the format Hammerhead's software downloads (LGPL-3.0). Parsing only; drawing is ours.
    implementation("org.mapsforge:mapsforge-map-reader:0.25.0")
    implementation("org.mapsforge:mapsforge-core:0.25.0")

    testImplementation(composeBom)
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.32.2")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.32.2")
}

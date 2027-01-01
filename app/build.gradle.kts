plugins {
    id("com.android.application")
}

android {
    namespace = "com.raythurnvoid.onlywhispers"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        applicationId = "com.raythurnvoid.onlywhispers"
        // 29 is the first version with a theme for light and dark.
        minSdk = 29
        targetSdk = 37
        versionCode = 23
        versionName = "0.6.4"
        if (project.hasProperty("madeUpSound")) {
            applicationIdSuffix = ".isolated"
            versionNameSuffix = "-made-up-sound"
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes {
        release {
            // Build with -Pemulator=<folder> for the Android emulator. <folder>/x86_64 has the TinyASR library
            // (scripts/build-tinyasr.sh). It is not in Git, see THIRD_PARTY.md.
            ndk { abiFilters += if (project.hasProperty("emulator")) "x86_64" else "arm64-v8a" }
        }
    }
    buildFeatures.aidl = true
    // Build with -PmadeUpSound for a test build that plays a made-up sentence. It cannot use the microphone.
    val sound = if (project.hasProperty("madeUpSound")) "madeUpSound" else "microphone"
    sourceSets["main"].kotlin.srcDir("src/$sound/java")
    sourceSets["main"].resources.srcDir("src/$sound/resources")
    findProperty("emulator")?.toString()?.ifEmpty { null }?.let { sourceSets["main"].jniLibs.srcDir(it) }
    sourceSets["androidTest"].resources.srcDir("src/madeUpSound/resources")
    // The iroh library also carries its Windows and macOS files. A phone does not need them.
    packaging {
        resources.excludes += setOf("win32-x86-64/**", "darwin-aarch64/**", "linux-*/**")
    }
    // The connection test on the phone must use the same build that the user gets.
    testBuildType = "release"
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation("computer.iroh:iroh-android:2.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // The scanner needs it, but does not name it.
    implementation("androidx.core:core:1.13.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    // The Android archive has no host native library for iroh ticket tests.
    testRuntimeOnly("net.java.dev.jna:jna:5.17.0@jar")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

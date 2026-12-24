plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "dev.tippi.mobile"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        applicationId = "dev.tippi.mobile"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // What phones use, and what emulators use.
        ndk.abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
    }
    ndkVersion = "30.0.16248370"
    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.31.5"
    }
    sourceSets["androidTest"].assets.directories += "../../test-vectors"
    buildFeatures.compose = true
    // OkHttp brings it for cookies, which this app has none of. Its licence is one we don't use.
    androidResources.ignoreAssetsPatterns += "PublicSuffixDatabase.list"
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    lint.warningsAsErrors = true
}

kotlin.compilerOptions.allWarningsAsErrors = true

// What goes into the app comes in exactly the versions in the lockfile.
dependencyLocking.lockAllConfigurations()

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.activity.compose)
    implementation(libs.camera.camera2)
    implementation(libs.camera.compose)
    implementation(libs.camera.lifecycle)
    implementation(libs.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.webkit)
    implementation(libs.zxing.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test)
    androidTestImplementation(libs.androidx.test.runner)
}

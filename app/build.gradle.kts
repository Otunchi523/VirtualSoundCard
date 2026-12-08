plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vsoundcard.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.vsoundcard.app"
        minSdk = 29
        // 刻意用 33：`AudioPolicy.Builder.setMediaProjection`、
        // `AudioManager.setPreferredDevicesForCapturePreset` 这些注册虚拟声卡必需的
        // 非 SDK 接口，在 targetSdk 34+ 会被列入禁止反射名单（lint: BlockedPrivateApi）。
        // 参考实现（VirtualSoundCard-1.1.27-mate50）同样是 targetSdk 33。
        targetSdk = 33
        versionCode = 22
        versionName = "2.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            // Signed with the standard debug key so the produced APK is directly
            // installable without extra keystore setup. Replace for store builds.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.material:material:1.12.0")

    // Shizuku gives us a shell uid without root. 12.2.0 is the last release that
    // exposes Shizuku.newProcess(...) publicly; 13.x made it private.
    implementation("dev.rikka.shizuku:api:12.2.0")
    implementation("dev.rikka.shizuku:provider:12.2.0")

    testImplementation("junit:junit:4.13.2")
}

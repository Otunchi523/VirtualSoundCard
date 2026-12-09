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
        // 刻意用 28：ART 对 targetSdk ≤ 28 的应用用「kDefault」隐藏 API 策略，
        // 这时 max-target-* 类的接口（如 `AudioPolicy.Builder.setMediaProjection`）
        // **不会被拦**；targetSdk 29+ 切到严格策略后，恰恰是这个方法在部分 ROM 上
        // 反射查找直接抛 NoSuchMethodException（真机日志实测）。
        // 另外 targetSdk ≤ 28 也不会触发 lint 的 BlockedPrivateApi（34+ 才拦）。
        targetSdk = 28
        versionCode = 26
        versionName = "2.2.4"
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

    lint {
        // targetSdk 28 是刻意的：为了拿到 ART 的宽松隐藏 API 策略
        // （max-target-* 接口不再被拦），这是注册虚拟声卡的关键。
        // 侧载自用没问题；上架 Google Play 需要按其要求提升 targetSdk。
        disable += "ExpiredTargetSdkVersion"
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

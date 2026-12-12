import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "dev.opencode.videolink.controller"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.opencode.videolink.controller"
        minSdk = 21
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
    }

    flavorDimensions += "channel"
    productFlavors {
        create("modern") {
            dimension = "channel"
            minSdk = 21
        }
        create("compat") {
            dimension = "channel"
            minSdk = 19
            applicationIdSuffix = ".compat"
            versionNameSuffix = "-compat"
            multiDexEnabled = true
        }
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    add("compatImplementation", "androidx.multidex:multidex:2.0.1")
    // 二维码解码（纯 Java，不依赖 Play Services；Camera1 预览由 QrScanActivity 提供）
    implementation("com.google.zxing:core:3.5.3")
}

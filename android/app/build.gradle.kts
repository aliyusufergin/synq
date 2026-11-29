plugins {
    id("com.android.application")
}

android {
    namespace = "dev.synq.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.synq.app"
        minSdk = 29
        targetSdk = 37
        versionCode = 5
        versionName = "0.1.4"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    // F-Droid: no dependency metadata block (it is encrypted with a Google key, unreadable to others).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":link"))
    implementation("com.google.zxing:core:3.5.3")  // QR decoding only (pure Java)
}

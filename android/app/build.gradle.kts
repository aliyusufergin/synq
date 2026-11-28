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
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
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

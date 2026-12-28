plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.oneui.dsumanager"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.oneui.dsumanager"
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "2.0.0"
    }

    signingConfigs {
        create("local") {
            storeFile = file("../dsu-debug.keystore")
            storePassword = "android"
            keyAlias = "dsumanager"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("local")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("local")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":oneuix-preference"))
    implementation(libs.activity.compose)
}

import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "bombaclip.karasu"
    compileSdk = 35

    defaultConfig {
        applicationId = "bombaclip.karasu"
        minSdk = 26
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 9
        versionName = "3.4.0"
    }

    signingConfigs {
        val releaseProps = Properties().apply {
            val f = rootProject.file("keystore.properties")
            if (f.exists()) f.inputStream().use { load(it) } else {
                setProperty("storeFile", "keystore/bombaclip.jks")
                setProperty("storePassword", System.getenv("BOMBACLIP_STORE_PASS") ?: "")
                setProperty("keyAlias", "bombaclip")
                setProperty("keyPassword", System.getenv("BOMBACLIP_KEY_PASS") ?: "")
            }
        }
        create("release") {
            storeFile = rootProject.file(releaseProps.getProperty("storeFile"))
            storePassword = releaseProps.getProperty("storePassword")
            keyAlias = releaseProps.getProperty("keyAlias")
            keyPassword = releaseProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            resValue("string", "launcher_name", "bombaclip Debug")
        }
        release {
            resValue("string", "launcher_name", "bombaclip")
            // R8 + resource shrinking: dead code (AppCompat/Material extras,
            // Shizuku provider paths we never touch) is stripped from the APK.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.androidx.core)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.okhttp)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.material)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.json)
    androidTestImplementation(libs.mockwebserver)
    androidTestImplementation(libs.androidx.test)
    androidTestImplementation(libs.androidx.runner)
}

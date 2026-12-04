plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uz.daladaftari"
    compileSdk = 36

    defaultConfig {
        applicationId = "uz.daladaftari"
        // Faqat Galaxy S26 Ultra (Android 16) uchun
        minSdk = 36
        targetSdk = 36
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        // Ikonka ostidagi nom versiya bilan: "Dala 1.0.N"
        resValue("string", "app_name", "Dala 1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0"))
    }

    buildFeatures { resValues = true }

    signingConfigs {
        // Loyiha ichidagi standart test kaliti (parol: android) — imzo har yig'ishda bir xil,
        // shuning uchun yangi versiya eskisining ustidan o'rnatiladi va ma'lumot saqlanadi.
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug { isDebuggable = false }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.2")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Telefon ichidagi AI: Gemini Nano (ML Kit GenAI Prompt API)
    implementation("com.google.mlkit:genai-prompt:1.0.0-beta5")
    // Obyekt yaqinida eslatma (geozona)
    implementation("com.google.android.gms:play-services-location:21.3.0")
}

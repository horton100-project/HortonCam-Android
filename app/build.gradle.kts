plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "hu.horton100.cam"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "hu.horton100.cam"
        minSdk = 29
        targetSdk = 37
        versionCode = 9
        versionName = "0.7.1-beta"
        manifestPlaceholders["appLabel"] = "Horton Cam"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Kiadási aláírás: a kulcs és a jelszavak SOHA nincsenek a repóban – a kiadó szkript környezeti
    // változókban adja át őket (KEYSTORE_FILE, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD).
    signingConfigs {
        create("release") {
            System.getenv("KEYSTORE_FILE")?.let { ks ->
                storeFile = file(ks)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        // A gépen fordított tesztváltozat külön appként települ a kiadott mellé.
        debug {
            applicationIdSuffix = ".teszt"
            versionNameSuffix = "-teszt"
            manifestPlaceholders["appLabel"] = "Horton Cam TESZT"
        }
        release {
            if (System.getenv("KEYSTORE_FILE") != null) signingConfig = signingConfigs.getByName("release")
            // R8: zsugorítás + átnevezés (a Google Play ezt kéri). A kódoptimalizálás (-dontoptimize a
            // proguard-rules.pro-ban) KI van kapcsolva: korábban az indításkor IllegalAccessError-t okozott.
            // A mapping.txt a hibajelentések visszafejtéséhez kell (a Play Console-ba is feltöltjük).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // QR-kód beolvasás a párosításhoz (nyílt forráskódú: Apache 2.0)
    implementation("androidx.camera:camera-camera2:1.6.1")
    implementation("androidx.camera:camera-lifecycle:1.6.1")
    implementation("androidx.camera:camera-view:1.6.1")
    // A CameraX régebbi fragment-verziót hozna magával; a Play az elavultat jelzi, ezért a frisset kérjük.
    implementation("androidx.fragment:fragment:1.9.1")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
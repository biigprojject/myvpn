import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.personalvpn.free"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.personalvpn.free"
        minSdk = 24
        targetSdk = 34
        versionCode = 18
        versionName = "2.6"
        ndk {
            // the shipped libbox.aar contains all four, keep the APK small
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    /**
     * One signing key for ever.  Android only installs an update OVER the old
     * copy when both APKs carry the same signature — that is what makes
     * "customer never uninstalls" possible.  The key lives in GitHub secrets
     * (KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD) and never
     * in the repository.
     */
    signingConfigs {
        create("release") {
            val ks = System.getenv("KEYSTORE_FILE")
            if (!ks.isNullOrBlank() && File(ks).exists()) {
                storeFile = File(ks)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS") ?: "jungleman"
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // real key when the secrets are present, debug only as a local fallback
            val ks = System.getenv("KEYSTORE_FILE")
            signingConfig = if (!ks.isNullOrBlank() && File(ks).exists())
                signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/DEPENDENCIES")
    }
}

dependencies {
    // sing-box core. Run scripts/fetch-libbox.sh once to place it in app/libs/.
    implementation(files("libs/libbox.aar"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}

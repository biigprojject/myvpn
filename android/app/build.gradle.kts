import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI-only x86_64 build for an Android emulator; production remains ARM-only.
val emulatorTest = providers.gradleProperty("emulatorTest").orNull == "true"

android {
    namespace = "com.personalvpn.free"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.personalvpn.free"
        minSdk = 24
        targetSdk = 34
        versionCode = 60
        versionName = "5.6.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // the shipped libbox.aar contains all four, keep the APK small
            abiFilters += if (emulatorTest) listOf("x86_64") else listOf("arm64-v8a", "armeabi-v7a")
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

    // One APK per CPU architecture, plus a universal fallback. Native libraries
    // are compressed in the APK to reduce downloads on slow networks.
    splits {
        abi {
            isEnable = !emulatorTest
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    packaging {
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/DEPENDENCIES")
    }

    /** the screen test needs the real resources (Robolectric) */
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }
}

/**
 * Fails the build if the seller forgot to put the Worker address in
 * app/src/main/assets/endpoint.txt. A build without it would ship an app that
 * can never fetch a config — red build is much better than a broken APK.
 */
val checkEndpoint by tasks.registering {
    doLast {
        val f = file("src/main/assets/endpoint.txt")
        val url = if (f.exists()) {
            f.readLines().map { it.trim() }.firstOrNull { it.startsWith("http") } ?: ""
        } else ""
        if (url.isBlank() || url.contains("PASTE-YOUR")) {
            throw GradleException(
                "endpoint.txt is empty.\n" +
                "Put ONE line with your Worker URL in app/src/main/assets/endpoint.txt, e.g.\n" +
                "  https://jungleman-bot.YOURNAME.workers.dev\n" +
                "(آدرس Worker خودت را در فایل endpoint.txt بگذار — بدون آن اپ هیچ لیستی نمی‌گیرد.)"
            )
        }
    }
}

tasks.named("preBuild") { dependsOn(checkEndpoint) }

/** the JVM test that clicks every button; a small heap is enough and keeps CI happy */
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    maxHeapSize = "700m"
    testLogging { showStandardStreams = false }
}

dependencies {
    // sing-box core. Run scripts/fetch-libbox.sh once to place it in app/libs/.
    implementation(files("libs/libbox.aar"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // 3 Pro: QR generation + decoding (pure-Java core; camera preview is native)
    implementation("com.google.zxing:core:3.5.3")

    // JVM tests that click every button on the real screen (see src/test)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
}

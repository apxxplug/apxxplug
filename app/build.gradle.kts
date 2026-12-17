plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release version comes from the git tag in CI (-PappVersion=1.2.3); local builds are 0.0.0.
val appVersion = (findProperty("appVersion") as String?) ?: "0.0.0"
val (major, minor, patch) = appVersion.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 } + listOf(0, 0, 0)

android {
    namespace = "io.github.apxxplug"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "io.github.apxxplug"
        minSdk = 29
        targetSdk = 36
        versionCode = (major * 10_000 + minor * 100 + patch).coerceAtLeast(1)
        versionName = appVersion
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    signingConfigs {
        // Release key from the environment (CI secrets). Without it, release builds use the debug key.
        System.getenv("APXX_KEYSTORE")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = System.getenv("APXX_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("APXX_KEY_ALIAS")
                keyPassword = System.getenv("APXX_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug" // installs next to the release build
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("com.materialkolor:material-kolor:5.0.1") // color scheme from a seed color
    implementation("com.google.zxing:core:3.5.4") // QR codes
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") // QR scanner
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // real org.json for JVM tests, Android stubs throw
}

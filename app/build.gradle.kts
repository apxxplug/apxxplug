plugins {
    id("com.android.application")
}

// Release version comes from the git tag in CI (-PappVersion=1.2.3); local builds are 0.0.0.
val appVersion = (findProperty("appVersion") as String?) ?: "0.0.0"
val (major, minor, patch) = appVersion.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 } + listOf(0, 0, 0)

android {
    namespace = "io.github.apxxplug"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.apxxplug"
        minSdk = 29
        targetSdk = 36
        versionCode = (major * 10_000 + minor * 100 + patch).coerceAtLeast(1)
        versionName = appVersion
    }

    buildFeatures {
        buildConfig = true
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
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // real org.json for JVM tests, Android stubs throw
}

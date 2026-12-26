import java.util.Properties

plugins {
    id("com.android.application")
}

// ---------------------------------------------------------------------------
// Release signing: picked up from environment (GitHub Actions secrets).
// When the variables are absent (local builds) we fall back to the debug
// keystore so `./gradlew assembleRelease` still produces an installable APK.
// ---------------------------------------------------------------------------
val ksPath: String? = System.getenv("CINERAW_KEYSTORE_PATH")
val ksPassword: String? = System.getenv("CINERAW_KEYSTORE_PASSWORD")
val ksAlias: String = System.getenv("CINERAW_KEY_ALIAS") ?: "cineraw"
val ksKeyPassword: String? = System.getenv("CINERAW_KEY_PASSWORD")

android {
    namespace = "com.cineraw.app"
    compileSdk = 36

    // Latest NDK LTS (r30) — clang 21 + libc++, 16 KB page alignment by default.
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.cineraw.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 21
        versionName = "0.2.10"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    signingConfigs {
        if (ksPath != null && ksPassword != null) {
            // AGP 9 may pre-create an empty "release" shell — populate it in
            // place (create() would throw on a duplicate name).
            val releaseCfg = findByName("release") ?: create("release")
            releaseCfg.storeFile = file(ksPath)
            releaseCfg.storePassword = ksPassword
            releaseCfg.keyAlias = ksAlias
            releaseCfg.keyPassword = ksKeyPassword ?: ksPassword
            releaseCfg.storeType = "PKCS12"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Only assign the release config when fully populated — otherwise
            // :app:validateSigningRelease fails with "Keystore file not set".
            val releaseCfg = signingConfigs.findByName("release")
            signingConfig = if (releaseCfg?.storeFile != null) {
                releaseCfg
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.5"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    testImplementation("junit:junit:4.13.2")
}

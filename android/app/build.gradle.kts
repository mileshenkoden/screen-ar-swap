import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.screenar.app"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.screenar.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "2.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
                cFlags += listOf("-O3", "-DNDEBUG")
                cppFlags += listOf("-O3", "-std=c++17")
            }
        }
    }

    // Release signing is read from android/keystore.properties (gitignored) or
    // SCREENAR_KEYSTORE_* env vars. If neither is present, release falls back to debug signing.
    val ksProps = Properties().apply {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun ksValue(prop: String, env: String): String? =
        ksProps.getProperty(prop) ?: System.getenv(env)
    val ksFile = ksValue("storeFile", "SCREENAR_KEYSTORE_FILE")?.let { rootProject.file(it) }
    val ksStorePass = ksValue("storePassword", "SCREENAR_KEYSTORE_PASSWORD")
    val ksAlias = ksValue("keyAlias", "SCREENAR_KEY_ALIAS")
    val ksKeyPass = ksValue("keyPassword", "SCREENAR_KEY_PASSWORD") ?: ksStorePass
    val hasReleaseSigning = ksFile != null && ksFile.exists() && ksStorePass != null && ksAlias != null

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = ksFile
                storePassword = ksStorePass
                keyAlias = ksAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    val cameraxVersion = "1.4.1"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}

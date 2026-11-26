import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ytdlpAndroid = "0.18.1"

android {
    namespace = "app.gaday.downloader"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.gaday.downloader"
        minSdk = 29          // Android 10+: saving to Downloads needs no storage permission
        targetSdk = 34
        versionCode = 3
        versionName = "2.1.0"
    }

    // Release signing uses a private key that is NOT part of the repository (see android/README.md).
    // Without it the build still works and signs with the standard debug key, so anyone can build and install the app.
    val keystoreFile = rootProject.file("gaday-release.jks")
    val keystoreProps = Properties().apply {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    signingConfigs {
        if (keystoreFile.exists()) {
            create("release") {
                storeFile = keystoreFile
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias") ?: "gaday"
                keyPassword = System.getenv("KEYSTORE_PASSWORD") ?: keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // One small APK per CPU type, plus a universal one that works everywhere.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    // yt-dlp's Python and ffmpeg ship as native libraries that must be extracted to disk.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // The same index.html powers the Windows and Android apps.
    sourceSets {
        getByName("main") {
            assets.srcDir(rootProject.file("../static"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("io.github.junkfood02.youtubedl-android:library:$ytdlpAndroid")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$ytdlpAndroid")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:$ytdlpAndroid")   // several connections per file
}

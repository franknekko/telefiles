import java.text.SimpleDateFormat
import java.util.Date

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.telefiles"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.telefiles"
        minSdk = 26
        targetSdk = 35
        // rises with every build (minutes since late 2023), so the app can tell a newer APK in the update channel
        versionCode = ((System.currentTimeMillis() / 1000 - 1_700_000_000) / 60).toInt()
        versionName = "0.1 · Build " + SimpleDateFormat("d.M. HH:mm").format(Date())
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildTypes {
        debug { ndk { abiFilters += listOf("x86_64") } }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    lint { checkReleaseBuilds = false; abortOnError = false }
    // yt-dlp (web import) unpacks its Python at runtime: the native libraries must stay extractable
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.09.00")
    implementation(bom)
    implementation("androidx.compose.material3:material3:1.5.0-alpha04")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")   // YouTube sometimes only gives a stream in parts (HLS)
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("com.airbnb.android:lottie-compose:6.6.2")   // animated stickers (.tgs)
    implementation("androidx.media3:media3-transformer:1.4.1")   // making too big videos smaller
    implementation("androidx.media3:media3-effect:1.4.1")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}

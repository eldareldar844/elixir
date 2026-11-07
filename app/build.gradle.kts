plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "app.eurus.cr"
    compileSdk = 34
    defaultConfig {
        applicationId = "app.eurus.cr"
        minSdk = 26
        targetSdk = 34
        // номер версии = номер сборки в GitHub Actions (его же указывают в боте: /release НОМЕР)
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = maxOf(run, 22)
        versionName = "1.22"
        // только телефоны (32- и 64-битные ARM): без копий библиотек для x86 APK заметно меньше
        ndk { abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a")) }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // Постоянная подпись: новые версии ставятся поверх старых
    signingConfigs {
        create("eurus") {
            storeFile = rootProject.file("eurus.keystore")
            storePassword = "eurus-cr-2026"
            keyAlias = "eurus"
            keyPassword = "eurus-cr-2026"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("eurus") }
    }
}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:text-recognition:16.0.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.0")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.0")
    implementation("com.google.mlkit:text-recognition-korean:16.0.0")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.0")
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.7.0")
}

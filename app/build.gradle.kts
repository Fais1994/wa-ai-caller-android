plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}
android {
  namespace = "com.faissal.waai"
  compileSdk = 35
  defaultConfig {
    applicationId = "com.faissal.waai"
    minSdk = 29
    targetSdk = 35
    versionCode = 2
    versionName = "0.1.1"
    ndk { abiFilters += listOf("arm64-v8a") }
  }
  buildTypes {
    release { isMinifyEnabled = false }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlinOptions { jvmTarget = "17" }
  packaging { jniLibs { useLegacyPackaging = true } }
}
dependencies {
  implementation("androidx.core:core-ktx:1.15.0")
  implementation("androidx.appcompat:appcompat:1.7.0")
  implementation("androidx.webkit:webkit:1.12.1")
  implementation("com.squareup.okhttp3:okhttp:4.12.0")
  implementation("com.google.mediapipe:tasks-genai:0.10.24")
  implementation("com.alphacephei:vosk-android:0.3.47")
  implementation("net.java.dev.jna:jna:5.13.0@aar")
}

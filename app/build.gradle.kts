plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "br.lucas.claudemeouve"
    compileSdk = 35
    defaultConfig {
        applicationId = "br.lucas.claudemeouve"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "2.1"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += listOf("mdl", "fst", "int", "conf", "mat", "txt") }
}
dependencies {
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("androidx.core:core-ktx:1.13.1")
}

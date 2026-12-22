plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
}

android {
    namespace = "kr.penlens"
    compileSdk = 36
    defaultConfig {
        applicationId = "kr.penbrim.tablet"
        minSdk = 33
        targetSdk = 37
        manifestPlaceholders["updateChannel"] = "public"
        versionCode = 126
        versionName = "1.0.0"
        ndk.abiFilters += listOf("arm64-v8a")
        manifestPlaceholders["penlensLabel"] = "Penbrim"
    }
    buildTypes.getByName("debug") {
        applicationIdSuffix = ".debug"
        manifestPlaceholders["penlensLabel"] = "Penbrim Debug"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation("androidx.work:work-runtime:2.7.0")
    implementation("ru.noties:jlatexmath-android:0.2.0")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:digital-ink-recognition:19.0.0")
    implementation("com.google.zxing:core:3.5.3")
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

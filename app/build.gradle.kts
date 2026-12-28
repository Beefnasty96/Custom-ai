import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
}

// Signing details live outside the source tree; without them the build falls back to the debug key.
val signing = Properties().apply {
    System.getenv("CONTAINED_SIGNING")?.let { file(it) }?.takeIf { it.exists() }?.inputStream()?.use(::load)
}

android {
    namespace = "app.contained"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.contained"
        minSdk = 31
        targetSdk = 36
        versionCode = 11
        versionName = "0.11"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release") } }
    }
    signingConfigs {
        if (signing.isNotEmpty()) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    ndkVersion = "29.0.13113456"
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.31.6" } }
    packaging {
        jniLibs {
            // The AI chip opens its library as a file, so the libraries have to be unpacked at install.
            useLegacyPackaging = true
            // Only what a Snapdragon 8 Gen 2 needs. The rest is for other chips and for building models, and fills 200 MB.
            excludes += listOf("**/libQnnDsp*.so", "**/libQnnGpu.so", "**/libQnnHtpPrepare.so",
                "**/libQnnHtpV68*.so", "**/libQnnHtpV69*.so", "**/libQnnHtpV75*.so", "**/libQnnHtpV79*.so", "**/libQnnHtpV81*.so", "**/libQnnHtpV85*.so")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            System.getenv("ROBOLECTRIC_REPO")?.let { test.systemProperty("robolectric.dependency.repo.url", it) }
        }
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":core"))
    implementation(project(":brouter"))
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    // The same build LiteRT-LM brings. The plain litert artifact holds the same classes and clashes with it.
    implementation("com.google.ai.edge.litert:litert-ynnpack:2.5.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    // The video model was compiled with 2.50, so the older one ONNX Runtime asks for can't open it.
    implementation("com.qualcomm.qti:qnn-runtime:2.52.0")
    implementation("org.mapsforge:mapsforge-map-android:0.25.0")
    implementation("org.mapsforge:mapsforge-themes:0.25.0")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.29.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

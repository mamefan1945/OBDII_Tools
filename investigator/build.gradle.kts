import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

val buildNumber = providers.environmentVariable("BUILD_NUMBER").orElse("0").get().toIntOrNull()?.coerceAtLeast(0) ?: 0
val gitHash = try {
    val process = ProcessBuilder("git", "rev-parse", "--short", "HEAD").redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readLine()?.trim() ?: "unknown"
    if (process.waitFor() == 0) output else "unknown"
} catch (_: Exception) { "unknown" }

android {
    namespace = "com.obdiitools"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        applicationId = "com.obdiitools.investigator"
        minSdk = 26
        targetSdk = 35
        versionCode = 1_000_000 + buildNumber
        versionName = "0.1.0-$buildNumber"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("long", "BUILD_TIME", "${System.currentTimeMillis()}L")
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
        // Public release uses Play Integrity; debug and private builds opt in below.
        buildConfigField("boolean", "USE_DEBUG_APP_CHECK", "false")
    }
    buildTypes {
        debug {
            buildConfigField("boolean", "USE_DEBUG_APP_CHECK", "true")
            signingConfig = signingConfigs.getByName("debug").apply {
                storeFile = file(System.getenv("ANDROID_DEBUG_KEYSTORE") ?: "${System.getProperty("user.home")}/.android/debug.keystore")
                storeType = "PKCS12"
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "android"
                keyAlias = "androiddebugkey"
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: "android"
            }
        }
        release {
            isMinifyEnabled = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), file("../app/proguard-rules.pro"))
        }
        // Private sideloaded APK: optimized and signed like release, but uses the
        // Firebase App Check debug provider so it works without a Play Developer
        // account. Build with :investigator:assemblePrivate. Do not distribute
        // this APK publicly; CI uploads it only as a workflow artifact
        // (downloadable from the Actions run), never as a release asset.
        create("private") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "USE_DEBUG_APP_CHECK", "true")
        }
    }
    sourceSets.getByName("main") {
        res.srcDir("../app/src/main/res")
        assets.srcDir("../app/src/main/assets")
        kotlin.srcDir("../app/src/main/java")
        manifest.srcFile("src/main/AndroidManifest.xml")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    ksp { arg("room.schemaLocation", "$projectDir/schemas") }
}
kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }
dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.lifecycle.viewmodel.compose)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.room.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.car.app)
    implementation(libs.car.app.projected)
    implementation(libs.datastore.preferences)
    implementation(libs.splashscreen)
    implementation(libs.play.services.location)
    implementation(libs.play.services.maps)
    implementation(libs.maps.compose)
    implementation(platform("com.google.firebase:firebase-bom:35.3.0"))
    implementation("com.google.firebase:firebase-ai")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.google.firebase:firebase-appcheck-debug")
    implementation("com.google.firebase:firebase-appcheck-playintegrity")
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
}

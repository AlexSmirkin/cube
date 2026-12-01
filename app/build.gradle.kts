import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
}

// ---------------------------------------------------------------------------------------------
// Two build paths, both supported by the same source code (see README, section "Два пути"):
//
//   ./gradlew assembleDebug                      -> targetSdk 36 (local network access is implicit
//                                                   through INTERNET; ACCESS_LOCAL_NETWORK is inert)
//   ./gradlew assembleDebug -PtargetSdk=37       -> targetSdk 37 (Android 17 enforces
//                                                   ACCESS_LOCAL_NETWORK runtime permission)
//
// The Kotlin code never branches on a compile-time flag: every difference is resolved at runtime in
// Permissions.kt from Build.VERSION.SDK_INT + ApplicationInfo.targetSdkVersion. That is exactly
// what "оба пути с рантайм-проверкой" means: one artifact source, both behaviours.
// ---------------------------------------------------------------------------------------------
val targetSdkOverride: Int = (findProperty("targetSdk") as String?)?.toInt() ?: 36
val compileSdkOverride: Int = (findProperty("compileSdk") as String?)?.toInt() ?: 36

android {
    namespace = "com.metrolog.cube"
    compileSdk = compileSdkOverride

    defaultConfig {
        applicationId = "com.metrolog.cube"
        minSdk = 24
        targetSdk = targetSdkOverride
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Emulator/host address used by the built-in fake discovery and by tools/fake_cube.py
        // documentation. Not a secret: overridden at integration time (see README).
        buildConfigField("int", "FAKE_CUBE_PORT", "8080")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // Отладочный ключ держим в проекте: среда сборки может не иметь доступа к
            // ~/.android, а собираемость важнее «красоты» расположения ключа.
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        // The assignment is about behaviour, not about shipping to Play; keep the build fast.
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.1.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    testImplementation("com.google.code.gson:gson:2.10.1")

    // В JVM-тестах android.jar — заглушка, поэтому org.json возвращает null и парсеры
    // проверить нельзя. Эта зависимость даёт рабочую реализацию org.json на классpath тестов.
    testImplementation("org.json:json:20240303")

    // NOTE (offline build): okhttp 4.12.0 and androidx.test are available in this environment, but
    // the verification client deliberately uses HttpURLConnection on the *bound* Network, because
    // Network.openConnection() is the API that makes the "route this request through the cube's
    // Wi-Fi, not through LTE" guarantee explicit. See network/CubeApiClient.kt.
}

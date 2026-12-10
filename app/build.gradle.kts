plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

import java.util.Properties
import java.io.FileInputStream

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

android {
    namespace = "com.pocketnode"
    compileSdk = 34

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }

    defaultConfig {
        applicationId = "com.pocketnode"
        minSdk = 28
        targetSdk = 34
        versionCode = 67
        versionName = "0.39.5-alpha"

        // Only include ARM64 native libs (bitcoind + libbwt_jni)
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // Two editions. "public" is what ships on GitHub. "internal" adds price
    // features the UTXOracle licence reserves for its author (a mempool price,
    // prices from blocks under 6 confirmations); its code lives in a separate
    // private repo next to this one and the flavor only exists where that repo
    // is checked out. Release builds come from the public flavor only.
    val internalSrc = rootProject.file("../bitcoin-pocket-node-internal/src")
    flavorDimensions += "edition"
    productFlavors {
        create("public") { dimension = "edition" }
        if (internalSrc.exists()) {
            create("internal") {
                dimension = "edition"
                versionNameSuffix = "-internal"
            }
        }
    }
    if (internalSrc.exists()) {
        sourceSets.getByName("internal").java.srcDir(internalSrc)
    }

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.8"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".test"
            versionNameSuffix = "-test"
            resValue("string", "app_name", "Pocket Node Test")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Only bundle ARM64 native libs
    packagingOptions {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    // Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2024.02.02")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.activity:activity-compose:1.8.2")

    // Compose
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.7.6")

    // JSON parsing for RPC
    implementation("org.json:json:20231013")

    // Lightning (LDK Node) — local AAR with watchtower support
    implementation(files("libs/ldk-node-android-0.7.0-watchtower.aar"))
    implementation("net.java.dev.jna:jna:5.12.0@aar")
    implementation("org.slf4j:slf4j-api:1.7.30")

    // QR code generation (ZXing) and camera scanning (CameraX)
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.camera:camera-core:1.3.1")
    implementation("androidx.camera:camera-camera2:1.3.1")
    implementation("androidx.camera:camera-lifecycle:1.3.1")
    implementation("androidx.camera:camera-view:1.3.1")

    // SSH/SFTP
    implementation("com.github.mwiede:jsch:2.28.9")

    // Archive extraction (tar.gz) — Android doesn't have tar
    implementation("org.apache.commons:commons-compress:1.26.1")

    // Foldable support
    implementation("androidx.window:window:1.2.0")

    // Image loading (GitHub avatar etc.)
    implementation("io.coil-kt:coil-compose:2.5.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}

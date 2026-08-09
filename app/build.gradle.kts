import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreProps = Properties().apply {
    val f = rootProject.file("gradle.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "app.decimen"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.decimen"
        minSdk = 26
        targetSdk = 35
        versionCode = 16
        versionName = "0.8.3"
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("RELEASE_STORE_FILE", "keystore/release.jks"))
            storePassword = keystoreProps.getProperty("RELEASE_STORE_PASSWORD", "")
            keyAlias = keystoreProps.getProperty("RELEASE_KEY_ALIAS", "decimen")
            keyPassword = keystoreProps.getProperty("RELEASE_KEY_PASSWORD", "")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.fragment:fragment-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")

    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")

    implementation("com.google.zxing:core:3.5.3")
    // zxing-cpp — the same C++ engine the web build uses via WASM, as a native
    // JNI library. Roughly an order of magnitude faster than ZXing Java, which
    // is what actually unlocks the web build's ~128 KB/s decode rates.
    implementation("io.github.zxing-cpp:android:3.1.1")

    testImplementation("junit:junit:4.13.2")
}

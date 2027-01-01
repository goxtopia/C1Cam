import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.zhuo.c1cam"
    ndkVersion = "26.3.11579264"
    compileSdk {
        version = release(36)
    }

    defaultConfig {
        applicationId = "com.zhuo.c1cam"
        minSdk = 24
        targetSdk = 36
        versionCode = 11
        versionName = "1.7.1"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val credentials = Properties().apply {
                rootProject.file("signing/release.properties").inputStream().use { load(it) }
            }
            storeFile = rootProject.file(credentials.getProperty("storeFile"))
            storePassword = credentials.getProperty("storePassword")
            keyAlias = credentials.getProperty("keyAlias")
            keyPassword = credentials.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
    packaging {
        jniLibs {
            // Required so Qualcomm Hexagon FastRPC (cdsprpcd) can load extracted *Skel.so
            // libraries from applicationInfo.nativeLibraryDir via ADSP_LIBRARY_PATH.
            useLegacyPackaging = true
            // Offline QAIRT W8A16 context binaries do not need the 83 MB on-device HTP compiler
            // (libQnnHtpPrepare.so) or legacy DSP/GPU/unsupported HTP revisions.
            excludes += setOf(
                "**/libQnnHtpPrepare.so",
                "**/libQnnDsp*.so",
                "**/libQnnGpu.so",
                "**/libQnnHtpV68*.so",
                "**/libQnnHtpV69*.so",
                "**/libQnnHtpV81*.so",
                "**/libQnnHtpV85*.so"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.camera.extensions)
    implementation(libs.androidx.exifinterface)
    implementation(libs.qnn.runtime)
    implementation(libs.onnxruntime.android)
}

plugins {
    id("com.android.library")
}

android {
    namespace = "com.k2fsa.sherpa.ncnn"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    // JNI 库与 assets 直接由 AGP 打包（模型目录约 24MB）。
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
}

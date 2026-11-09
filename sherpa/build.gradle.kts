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

    // JNI 库与 assets 直接由 AGP 打包（sherpa-ncnn ASR + sherpa-onnx KWS 模型）。
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
    // sherpa-onnx KWS 引擎（KeywordSpotter API + libsherpa-onnx-jni.so）
    implementation(files("libs/sherpa-onnx.aar"))
}

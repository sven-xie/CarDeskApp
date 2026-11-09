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
    // sherpa-onnx KWS 引擎 API（从 AAR 中提取的 classes.jar，避免 library 模块直接依赖本地 AAR）
    implementation(files("libs/sherpa-onnx-classes.jar"))
    // 自定义唤醒词：中文转拼音 token
    implementation("com.belerweb:pinyin4j:2.5.1")
}

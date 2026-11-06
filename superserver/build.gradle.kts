plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.sven.cardesk.superserver"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.sven.cardesk.superserver"
        minSdk = 29
        targetSdk = 29
        versionCode = 1
        versionName = "1.0"
    }

    buildFeatures {
        aidl = true
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

/**
 * 服务端最终以 APK（zip + classes.dex）形式作为 Jar 使用，
 * 复制到 app 的 raw 资源中，由 APP 通过 127.0.0.1:5555 的 ADB 推送到
 * /data/local/tmp 并用 app_process 启动。
 */
tasks.register<Copy>("copyServerJar") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.dir("outputs/apk/release")) {
        include("*-release-unsigned.apk")
        include("*-release.apk")
    }
    into(rootProject.file("app/src/main/res/raw"))
    rename { "superserver.jar" }
}

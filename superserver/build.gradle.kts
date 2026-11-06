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
            // 服务端只包含少量类，关闭 R8：
            // 避免 R8 把 Class.forName("android.app.ActivityThread") /
            // "dalvik.system.VMRuntime" 等隐藏 framework 类名改写成不可用的 class literal。
            isMinifyEnabled = false
            isShrinkResources = false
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


dependencies {
    implementation("androidx.annotation:annotation:1.3.0")
    implementation("com.github.sven-xie.HiddenApi:compat:sven1109")
    implementation("com.github.sven-xie.HiddenApi:stub:sven1109")
    implementation("dev.rikka.tools.refine:runtime:4.4.0")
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

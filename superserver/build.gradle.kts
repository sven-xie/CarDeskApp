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
        buildConfig = true
    }

    buildTypes {
        debug {
            // 开启 R8：代码裁剪 + 混淆 + 资源裁剪。
            // 基础规则使用 SDK 默认的 proguard-android.txt（-dontoptimize），
            // 规避 Android 14 上 Kotlin 集合字节码优化引发的 IllegalAccessError。
            optimization {
                enable = true
                keepRules {
                    includeDefault = true
                }
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        release {
            // 开启 R8：代码裁剪 + 混淆 + 资源裁剪。
            // 基础规则使用 SDK 默认的 proguard-android.txt（-dontoptimize），
            // 规避 Android 14 上 Kotlin 集合字节码优化引发的 IllegalAccessError。
            optimization {
                enable = true
                keepRules {
                    includeDefault = true
                }
            }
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


dependencies {
    implementation("androidx.annotation:annotation:1.3.0")
    implementation("com.github.sven-xie.HiddenApi:compat:sven1109")
    // 存根只参与编译；服务端运行时使用系统 boot classpath 里的真实类。
    compileOnly("com.github.sven-xie.HiddenApi:stub:sven1109")
    implementation("dev.rikka.tools.refine:runtime:4.4.0")
}

/**
 * 服务端最终以 APK（zip + classes.dex）形式作为 Jar 使用，
 * 复制到 app 的 raw 资源中。root 设备上由 RootSuperServerManager 部署到
 * /data/adb/mycardesk 并由开机 / 看护脚本以 root app_process 常驻；
 * 非 root 调试设备才回退到本地 ADB + /data/local/tmp。
 */
tasks.register<Copy>("copyServerJar") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.dir("outputs/apk/release")) {
        include("*-release-unsigned.apk")
        include("*-release.apk")
    }
    into(rootProject.file("app/src/main/res/raw"))
    rename { "superserver.jar" }

    // 每次 APP 构建/运行前都重新检查并复制，避免使用上次残留的旧 jar。
    // assembleRelease 本身仍由 Gradle 增量判断，只有复制动作强制执行。
    outputs.upToDateWhen { false }
}

/**
 * 生成可交给设备厂商的独立 SuperServer APP APK（未签名，厂商使用平台证书签名后
 * 预置到 /system/priv-app/MySuperServer/MySuperServer.apk）。
 */
tasks.register<Copy>("packageSystemApk") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.dir("outputs/apk/release")) {
        include("*-release-unsigned.apk")
        include("*-release.apk")
    }
    into(rootProject.file("system"))
    rename { "MySuperServer.apk" }
    outputs.upToDateWhen { false }
}

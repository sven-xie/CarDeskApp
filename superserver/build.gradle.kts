import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun signingValue(key: String): String? =
    keystoreProperties.getProperty(key)?.takeIf { it.isNotBlank() }

val releaseSigningConfigured =
    listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
        .all { signingValue(it) != null }

android {
    namespace = "com.sven.cardesk.superserver"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.sven.cardesk.superserver"
        minSdk = 29
        targetSdk = 33
        versionCode = 6
        versionName = "1.0.6"

        // 系统特权 SuperServer APP 默认使用 android.uid.system 共享系统 UID，
        // 与平台证书签名的系统 APP 保持一致。可通过
        // -PsuperServerSharedUserId=其他值 覆盖。
        val sharedUserId = (project.findProperty("superServerSharedUserId") as String?)
            ?.takeIf { it.isNotBlank() }
            ?: "android.uid.system"
        manifestPlaceholders["superServerSharedUserId"] = sharedUserId
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                // 与业务 APP 共用同一套签名配置（keystore.properties），
                // 打包出的 MySuperServer.apk / superserver.jar 与 APP 签名一致。
                storeFile = rootProject.file(signingValue("storeFile")!!)
                storePassword = signingValue("storePassword")
                keyAlias = signingValue("keyAlias")
                keyPassword = signingValue("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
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
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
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

val releaseApkFileName =
    if (releaseSigningConfigured) "superserver-release.apk"
    else "superserver-release-unsigned.apk"

/**
 * 服务端最终以 APK（zip + classes.dex）形式作为 Jar 使用，
 * 复制到 app 的 raw 资源中。root 设备上由 RootSuperServerManager 部署到
 * /data/adb/mycardesk 并由开机 / 看护脚本以 root app_process 常驻；
 * 非 root 调试设备才回退到本地 ADB + /data/local/tmp。
 */
tasks.register<Copy>("copyServerJar") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.file("outputs/apk/release/$releaseApkFileName"))
    into(rootProject.file("app/src/main/res/raw"))
    rename { "superserver.jar" }
    // 每次 APP 构建/运行前都重新检查并复制，避免使用上次残留的旧 jar。
    outputs.upToDateWhen { false }
}

/**
 * 生成独立 SuperServer APP APK，使用与业务 APP 相同的签名配置。
 * 厂商可直接预置到 /system/priv-app/MySuperServer/MySuperServer.apk；
 * AOSP 集成时也可在 Android.bp 中按平台证书重新签名。
 */
tasks.register<Copy>("packageSystemApk") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.file("outputs/apk/release/$releaseApkFileName"))
    into(rootProject.file("system"))
    rename { "MySuperServer.apk" }
    outputs.upToDateWhen { false }
}

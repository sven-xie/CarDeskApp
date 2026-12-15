import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    // 华为 AGC 配置插件：把 agconnect-services.json 转成 SDK 可读取的 appId/apiKey/region。
    id("com.huawei.agconnect")
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun mailConfig(key: String): String = localProperties.getProperty(key, "")

/**
 * 默认沿用 CarPhoneExtention 中已开通的华为在线语音识别 Key。
 * 如需切换账号，在 local.properties 中配置 huawei.asrApiKey=xxx 即可覆盖。
 */
val HUAWEI_ASR_DEFAULT_API_KEY =
    "DAEDAFppLDKXsxQTneiOf38k9/lzboFbeMyBWqLb39RSpVLs4nydziZySJyEv9nkQ7VSWFnB2f92OOnuZ0mbKykbjg2RsQbJwspqvQ=="

fun signingValue(key: String): String? =
    keystoreProperties.getProperty(key)?.takeIf { it.isNotBlank() }

/** 版本号，同时用于 APK 产物命名。 */
val appVersionCode = 106
val appVersionName = "1.0.6"

val releaseSigningConfigured =
    listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
        .all { signingValue(it) != null }

android {
    namespace = "com.sven.cardesk"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.sven.cardesk"
        minSdk = 29
        // targetSdk 33 起 POST_NOTIFICATIONS 才能通过系统运行时权限弹窗申请；
        // targetSdk 29 在 Android 13+ 上会直接返回未授权，无法满足启动权限引导。
        targetSdk = 33
        versionCode = appVersionCode
        versionName = appVersionName

        // 公签 / 平台签名普通安装（不在 priv-app）时，可复用 ROM 平台 shared UID：
        //   ./gradlew :app:assembleRelease -PcardeskSharedUserId=android.uid.system
        // 前提：APK 必须由与 ROM 的 android/system shared user 完全相同的平台证书签名；
        // 合并后进程以 uid=1000(system) 运行。默认空字符串会被 PackageParser 视为未声明。
        manifestPlaceholders["cardeskSharedUserId"] =
            (project.findProperty("cardeskSharedUserId") as String?)?.takeIf { it.isNotBlank() }
                ?: localProperties.getProperty("cardesk.sharedUserId", "")

        // Bugly AppID：默认使用车小伴已注册的 AppID，可在 local.properties 用 bugly.appId 覆盖。
        buildConfigField(
            "String",
            "BUGLY_APP_ID",
            "\"${localProperties.getProperty("bugly.appId", "6e2599c461")}\""
        )
        buildConfigField("String", "MAIL_SMTP_HOST", "\"${mailConfig("mail.smtp.host")}\"")
        buildConfigField("String", "MAIL_SMTP_PORT", "\"${mailConfig("mail.smtp.port")}\"")
        buildConfigField("String", "MAIL_FROM", "\"${mailConfig("mail.from")}\"")
        buildConfigField("String", "MAIL_PASSWORD", "\"${mailConfig("mail.password")}\"")
        buildConfigField("String", "MAIL_TO", "\"${mailConfig("mail.to")}\"")
        buildConfigField(
            "String",
            "UMENG_APP_KEY",
            "\"${localProperties.getProperty("umeng.appKey", "6ad9f1486545637cd61e505e")}\""
        )
        buildConfigField(
            "String",
            "UMENG_CHANNEL",
            "\"${localProperties.getProperty("umeng.channel", "CarDesk")}\""
        )
        // 华为 HMS ML Kit 在线语音识别 API Key（可在 local.properties 用 huawei.asrApiKey 覆盖）。
        buildConfigField(
            "String",
            "HUAWEI_ASR_API_KEY",
            "\"${localProperties.getProperty("huawei.asrApiKey", HUAWEI_ASR_DEFAULT_API_KEY)}\""
        )
        // 离线语音包（TTS 模型）下载目录，可在 local.properties 用 tts.packageBaseUrl 覆盖。
        // 目录下需要 manifest.json 与 manifest 指定的 zip。
        buildConfigField(
            "String",
            "TTS_PACKAGE_BASE_URL",
            "\"${localProperties.getProperty("tts.packageBaseUrl", "https://www.imycar.cn/profile/tts").trim().trimEnd('/')}\""
        )

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 车机端只需要 64 位 ARM，仅打入 arm64-v8a，减小安装包体积。
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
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
    sourceSets {
        getByName("main") {
            // MySuperServer 服务端模块与 APP 共用一份 AIDL。
            aidl.directories.add(rootProject.file("superserver/src/main/aidl").absolutePath)
        }
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
        // IMySuperServer.aidl 与 superserver 模块共用同一份定义。
        aidl = true
    }
    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE.md",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE.md",
                "META-INF/NOTICE.txt",
                "META-INF/DEPENDENCIES",
                "META-INF/ASL2.0"
            )
        }
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// 把 ViewBinding 生成目录注册为该变体的源码目录。
// 某些 Android Studio 版本不会自动索引 AGP 生成目录，导致 ActivityXxxBinding
// 在 IDE 中报红（命令行编译正常）；显式注册后 IDE 可以正常解析。
androidComponents {
    onVariants { variant ->
        val generatedDir = project.layout.buildDirectory
            .dir("generated/data_binding_base_class_source_out/${variant.name}/out")
            .get().asFile
        variant.sources.java?.addStaticSourceDirectory(generatedDir.absolutePath)
    }
}

/**
 * APK 产物命名：CarDeskApp_版本号_日期.apk（日期格式 MMDDHHmm）。
 * 在打包任务结束后复制一份命名产物，配置缓存命中时也能拿到本次构建时间。
 * 保留 AGP 默认的 app-*.apk，避免影响安装 / 调试任务。
 */
listOf("Debug" to "debug", "Release" to "release").forEach { (variant, dirName) ->
    val actualDir = layout.buildDirectory.dir("outputs/apk/$dirName").get().asFile
    val sourceFileName = "app-$dirName.apk"
    val versionName = appVersionCode
    val namingTask = tasks.register("name${variant}Apk") {
        doLast {
            val source = actualDir.resolve(sourceFileName)
            if (!source.exists()) return@doLast
            val stamp = SimpleDateFormat("MMddHHmm", Locale.US).format(Date())
            actualDir.listFiles { file ->
                file.isFile && file.extension == "apk" && file.name.startsWith("CarDeskApp_")
            }?.forEach { it.delete() }
            val target = actualDir.resolve("CarDeskApp_${versionName}_${stamp}.apk")
            source.copyTo(target, overwrite = true)
            println("APK 产物：${target.absolutePath}")
        }
    }
    tasks.configureEach {
        if (name == "package$variant") {
            finalizedBy(namingTask)
        }
    }
}

// APP 打包/运行前先构建 MySuperServer 并复制到 res/raw/superserver.jar。
// preBuild 是所有 variant（debug/release/install/assemble）的公共前置任务。
tasks.named("preBuild") {
    dependsOn(":superserver:copyServerJar")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.com.google.android.material)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.gson)
    implementation(libs.okhttp)
    implementation(libs.gson)
    implementation(libs.wechat.sdk)
    implementation(libs.zxing.core)
    implementation(libs.alipay.sdk)
    implementation(libs.glide)
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")
    implementation("com.tencent.bugly:crashreport:4.1.9")
    // 无线调试配对（SPAKE2 + TLS）与 tcpip 端口激活，参考 CarPhoneExtention 接入方式。
    implementation("com.github.MuntashirAkon:libadb-android:3.0.0")
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")
    implementation("com.umeng.umsdk:common:9.5.0")
    implementation("com.umeng.umsdk:asms:1.4.1")
    implementation("org.greenrobot:eventbus:3.3.1")
    implementation("com.github.sven-xie.HiddenApi:compat:sven1109")
    // 隐藏 API 存根仅用于编译：绝不能打进 APK，否则 R8 会按存根空实现
    // 优化 compat 库（例如把 IActivityManager$Stub.asInterface 的返回值
    // 直接替换为 null），运行时就会拿到空的系统服务。
    compileOnly("com.github.sven-xie.HiddenApi:stub:sven1109")
    // 华为 HMS ML Kit 在线语音识别（参考 CarPhoneExtention 的接入方式）
    //
    // 注意：官方 ml-computer-voice-asr-sdk 3.15.1.301 / 3.18.6.304 的
    // AudioBlockSplit 存在丢音缺陷：当录音块长度不能整除 6400 字节（200ms 上传块）时，
    // 每个周期只保留最后 1280 字节，约 5/6 的音频被丢弃。部分平板
    // AudioRecord.getMinBufferSize() 返回 2560（80ms），就会命中该缺陷，
    // 表现为：麦克风正常、音频也“上传”了，但云端永远返回不了识别结果。
    // 这里改用修复后的 sdk aar（仅替换 AudioBlockSplit 实现，其余与 3.15.1.301 一致）。
    implementation("com.huawei.hms:ml-computer-voice-asr:3.15.1.301") {
        exclude(group = "com.huawei.hms", module = "network-embedded")
        exclude(group = "com.huawei.hms", module = "ml-computer-voice-asr-sdk")
    }
    implementation(files("libs/ml-computer-voice-asr-sdk-3.15.1.301-patched.aar"))
    // 上面用本地 patched aar 替换了 ml-computer-voice-asr-sdk，这里补回它原本声明的传递依赖。
    implementation("com.huawei.agconnect:agconnect-core:1.9.1.301")
    implementation("com.huawei.hmf:tasks:1.5.2.300")
    implementation("com.huawei.hms:ml-computer-grs-inner:3.13.1.302")
    implementation("com.huawei.hms:ml-computer-ha-inner:3.13.1.302")
    implementation("com.huawei.hms:ml-computer-agc-inner:3.13.1.302")
    implementation("com.huawei.hms:ml-computer-net:3.13.1.302")
    implementation("com.huawei.hms:network-grs:6.0.11.300")
    implementation("com.huawei.android.hms:security-ssl:1.2.0.309")
    implementation("com.huawei.hms:network-embedded:8.0.1.316")
    // 本地离线唤醒词识别（sherpa-ncnn 流式中文模型，参考 CarPhoneExtention 的 sherpa 模块）
    implementation(project(":sherpa"))
    // 语音快捷指令热词纠正：中文转拼音，做同音 / 近音归一化
    implementation("com.belerweb:pinyin4j:2.5.1")
    // 红绿灯领航原生 SDK（参考 CarPhoneExtention trafficlight 模块）
    implementation(files("libs/light.aar"))
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}

tasks.register<Copy>("packageSystemApk") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
    into(rootProject.file("system"))
    rename { "MyCarDesk.apk" }
}
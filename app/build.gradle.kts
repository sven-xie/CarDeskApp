import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun mailConfig(key: String): String = localProperties.getProperty(key, "")

android {
    namespace = "com.sven.cardesk"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.sven.cardesk"
        minSdk = 29
        targetSdk = 29
        versionCode = 1
        versionName = "1.0"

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

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // Keep R8 disabled: the optimized Kotlin collections triggered an
            // IllegalAccessError on the Android 14 platform runtime.
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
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
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")
    implementation("com.tencent.bugly:crashreport:4.1.9")
    implementation("com.umeng.umsdk:common:9.5.0")
    implementation("com.umeng.umsdk:asms:1.4.1")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
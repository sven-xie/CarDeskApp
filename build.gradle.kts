// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
}

// 项目根目录的 build.gradle.kts
buildscript {
    dependencies {
        // AGC 插件
        classpath("com.huawei.agconnect:agcp:1.9.6.300")
    }
}
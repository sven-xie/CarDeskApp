pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") } // 关键：添加这一行
        // 华为 HMS ML Kit（在线语音识别）依赖仓库。
        maven { url = uri("https://developer.huawei.com/repo/") }
    }
}

rootProject.name = "MyCarDesk"
include(":app")
include(":superserver")
include(":sherpa")
 
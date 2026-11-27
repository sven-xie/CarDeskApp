package com.sven.cardesk.voice.tts

import com.sven.cardesk.BuildConfig

/** 语音包清单（manifest.json）。 */
data class TtsPackageManifest(
    val version: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val minAppVersionCode: Int = 0,
    val url: String? = null,
    val notes: String? = null
)

/** 语音包下载 / 安装状态，设置页与通知共用。 */
sealed class TtsPackageState {

    /** 未下载。 */
    object NotInstalled : TtsPackageState()

    /** 下载中。 */
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : TtsPackageState() {
        val percent: Int
            get() = if (totalBytes > 0) {
                ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }
    }

    /** 文件下载完成，正在校验 SHA-256。 */
    object Verifying : TtsPackageState()

    /** 校验通过，正在解压。 */
    data class Unpacking(val percent: Int) : TtsPackageState()

    /** 已安装可用。 */
    data class Installed(val version: String, val sizeBytes: Long) : TtsPackageState()

    /** 失败 / 已取消。 */
    data class Failed(val message: String, val cancelled: Boolean = false) : TtsPackageState()

    val isBusy: Boolean
        get() = this is Downloading || this is Verifying || this is Unpacking
}

/** 语音包下载地址与本地目录约定。 */
object TtsPackageConfig {

    /** 语音包目录名（filesDir 下）。 */
    const val DIR_NAME = "tts-zh"
    const val MANIFEST_NAME = "manifest.json"

    /** 清单拉取失败时用于 UI 估算的体积（16k 中英包 zip 约 123MB）。 */
    const val ESTIMATED_SIZE_BYTES = 129_164_642L

    /** 阿里云 OSS / 服务端静态目录；构建时可用 local.properties 的 tts.packageBaseUrl 覆盖。 */
    val baseUrl: String
        get() = BuildConfig.TTS_PACKAGE_BASE_URL.trim().trimEnd('/')

    fun manifestUrl(): String = "$baseUrl/$MANIFEST_NAME"

    fun packageUrl(manifest: TtsPackageManifest): String {
        val absolute = manifest.url?.trim().orEmpty()
        return if (absolute.startsWith("http://", true) || absolute.startsWith("https://", true)) {
            absolute
        } else {
            "$baseUrl/${manifest.fileName}"
        }
    }
}

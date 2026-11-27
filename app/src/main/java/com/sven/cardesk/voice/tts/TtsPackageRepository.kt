package com.sven.cardesk.voice.tts

import android.content.Context
import android.os.StatFs
import com.k2fsa.sherpa.tts.SherpaOfflineTts
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.voice.VoiceAssistantService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * 离线语音包（sherpa-onnx TTS 模型）的下载、校验、解压与版本管理。
 *
 * 语音包不再打进 APK，首次开启语音助手时由用户确认后下载：
 * 1. 拉取 `manifest.json`（版本 / 大小 / SHA-256 / 文件名）；
 * 2. 下载 zip 到 `filesDir/tts-zh/download/`，支持 Range 断点续传；
 * 3. 校验 SHA-256 后解压到 `staging`，检查必需文件；
 * 4. 原子改名为 `filesDir/tts-zh/<version>/`，写入 `.ready` 后切换版本；
 * 5. 保留旧版本直到新版本校验通过；失败时旧版本继续可用。
 *
 * [state] 是全局实时状态，设置页、通知与语音助手服务共用。
 */
object TtsPackageRepository {

    private const val TAG = "TtsPackage"
    private const val PREFS = "tts_package"
    private const val KEY_VERSION = "installed_version"
    private const val KEY_SIZE = "installed_size"
    private const val WORK_DIR = "download"
    private const val STAGING_DIR = "staging"
    private const val READY_FILE = ".ready"
    private const val MANIFEST_TTL_MS = 5 * 60_000L
    private const val MIN_FREE_MARGIN_BYTES = 64L * 1024 * 1024

    private val REQUIRED_FILES = listOf(
        "model-steps-3.onnx",
        "vocos-16khz-univ.onnx",
        "lexicon.txt",
        "tokens.txt",
        "espeak-ng-data/phontab"
    )

    private val _state = MutableStateFlow<TtsPackageState>(TtsPackageState.NotInstalled)
    val state: StateFlow<TtsPackageState> = _state

    @Volatile
    private var cancelRequested = false

    private var manifestCache: Pair<Long, TtsPackageManifest>? = null

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    // ---------------------------------------------------------------- 状态 / 目录

    fun packageRoot(context: Context): File = File(context.filesDir, TtsPackageConfig.DIR_NAME)

    /** 已安装的模型目录；未安装或文件不完整时返回 null。 */
    fun installedDir(context: Context): File? {
        val version = prefs(context).getString(KEY_VERSION, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val dir = File(packageRoot(context), version)
        return dir.takeIf { isUsable(it) }
    }

    fun installedVersion(context: Context): String? =
        prefs(context).getString(KEY_VERSION, null)?.takeIf { it.isNotBlank() }

    fun isInstalled(context: Context): Boolean = installedDir(context) != null

    /** 从磁盘状态刷新全局状态；下载 / 安装过程中不覆盖实时进度。 */
    fun refresh(context: Context) {
        if (_state.value.isBusy) return
        _state.value = readInstalledState(context) ?: TtsPackageState.NotInstalled
    }

    private fun readInstalledState(context: Context): TtsPackageState? {
        val dir = installedDir(context) ?: return null
        val prefs = prefs(context)
        return TtsPackageState.Installed(
            version = prefs.getString(KEY_VERSION, "").orEmpty(),
            sizeBytes = prefs.getLong(KEY_SIZE, 0L)
        )
    }

    fun cancel() {
        cancelRequested = true
    }

    /** 开始新的下载任务前清除上一次的取消标记。 */
    fun resetCancel() {
        cancelRequested = false
    }

    fun delete(context: Context) {
        val root = packageRoot(context)
        runCatching { root.listFiles()?.forEach { it.deleteRecursively() } }
        prefs(context).edit().clear().apply()
        _state.value = TtsPackageState.NotInstalled
        AppLog.logI("$TAG 已删除离线语音包")
        runCatching { VoiceAssistantService.reloadTts(context) }
    }

    // ---------------------------------------------------------------- 清单

    /** 拉取语音包清单；默认 5 分钟内复用缓存。 */
    suspend fun fetchManifest(force: Boolean = false): TtsPackageManifest = withContext(Dispatchers.IO) {
        val cached = manifestCache
        if (!force && cached != null &&
            System.currentTimeMillis() - cached.first < MANIFEST_TTL_MS
        ) {
            return@withContext cached.second
        }
        val request = Request.Builder()
            .url(TtsPackageConfig.manifestUrl())
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("获取语音包信息失败：HTTP ${response.code()}")
            }
            val text = response.body()?.string().orEmpty()
            val json = JSONObject(text)
            val manifest = TtsPackageManifest(
                version = json.optString("version").trim(),
                fileName = json.optString("fileName").trim(),
                sizeBytes = json.optLong("sizeBytes", 0L),
                sha256 = json.optString("sha256").trim(),
                minAppVersionCode = json.optInt("minAppVersionCode", 0),
                url = json.optString("url").takeIf { it.isNotBlank() },
                notes = json.optString("notes").takeIf { it.isNotBlank() }
            )
            require(manifest.version.isNotEmpty()) { "语音包清单缺少 version" }
            require(manifest.fileName.isNotEmpty()) { "语音包清单缺少 fileName" }
            require(manifest.sizeBytes > 0L) { "语音包清单 sizeBytes 无效" }
            require(manifest.sha256.length == 64) { "语音包清单 sha256 无效" }
            manifestCache = System.currentTimeMillis() to manifest
            AppLog.logI(
                "$TAG 语音包清单 version=${manifest.version} size=${manifest.sizeBytes} " +
                        "minApp=${manifest.minAppVersionCode}"
            )
            manifest
        }
    }

    fun hasEnoughSpace(context: Context, sizeBytes: Long): Boolean {
        val available = runCatching {
            StatFs(packageRoot(context).absolutePath).availableBytes
        }.getOrDefault(0L)
        return available >= sizeBytes + MIN_FREE_MARGIN_BYTES
    }

    // ---------------------------------------------------------------- 下载 / 安装

    /**
     * 下载并安装语音包；失败时抛出异常，旧版本保持可用。
     */
    suspend fun downloadAndInstall(
        context: Context,
        manifest: TtsPackageManifest
    ) = withContext(Dispatchers.IO) {
        val root = packageRoot(context).apply { mkdirs() }
        val work = File(root, WORK_DIR).apply { mkdirs() }
        val part = File(work, "${manifest.fileName}.part")
        val zip = File(work, manifest.fileName)
        // 清理上一版本残留的临时文件，避免不同版本共用断点。
        work.listFiles()?.forEach {
            if (it.name != part.name && it.name != zip.name) it.deleteRecursively()
        }
        if (!hasEnoughSpace(context, manifest.sizeBytes)) {
            _state.value = TtsPackageState.Failed("存储空间不足")
            throw IOException("存储空间不足，需要约 ${formatSize(manifest.sizeBytes)}")
        }
        try {
            _state.value = TtsPackageState.Downloading(
                if (part.exists()) part.length() else 0L,
                manifest.sizeBytes
            )
            download(manifest, part)
            if (zip.exists()) zip.delete()
            if (!part.renameTo(zip)) {
                part.copyTo(zip, overwrite = true)
                part.delete()
            }
            _state.value = TtsPackageState.Verifying
            val digest = sha256(zip)
            if (!digest.equals(manifest.sha256, ignoreCase = true)) {
                zip.delete()
                throw IOException("语音包校验失败，请重新下载")
            }
            _state.value = TtsPackageState.Unpacking(0)
            val staging = File(root, STAGING_DIR)
            staging.deleteRecursively()
            staging.mkdirs()
            unzip(zip, staging)
            val missing = REQUIRED_FILES.firstOrNull { !File(staging, it).exists() }
            if (missing != null) {
                staging.deleteRecursively()
                throw IOException("语音包内容不完整：$missing")
            }
            commit(context, staging, manifest.version, manifest.sizeBytes)
            zip.delete()
            AppLog.logI("$TAG 语音包安装完成 version=${manifest.version}")
            _state.value = TtsPackageState.Installed(manifest.version, manifest.sizeBytes)
            runCatching { VoiceAssistantService.reloadTts(context) }
        } catch (error: CancellationException) {
            File(root, STAGING_DIR).deleteRecursively()
            _state.value = TtsPackageState.Failed("已取消", cancelled = true)
            throw error
        } catch (error: Exception) {
            AppLog.logW("$TAG 语音包下载失败：${error.message}")
            _state.value = TtsPackageState.Failed(error.message ?: "下载失败")
            throw error
        }
    }

    /** 从本地 zip 安装（调试 / 侧载用，跳过清单下载）。 */
    suspend fun installFromZip(
        context: Context,
        zip: File,
        version: String
    ) = withContext(Dispatchers.IO) {
        require(zip.isFile) { "文件不存在：${zip.absolutePath}" }
        val root = packageRoot(context).apply { mkdirs() }
        val staging = File(root, STAGING_DIR)
        staging.deleteRecursively()
        staging.mkdirs()
        _state.value = TtsPackageState.Unpacking(0)
        runCatching {
            unzip(zip, staging)
            val missing = REQUIRED_FILES.firstOrNull { !File(staging, it).exists() }
            if (missing != null) throw IOException("语音包内容不完整：$missing")
            commit(context, staging, version, zip.length())
            _state.value = TtsPackageState.Installed(version, zip.length())
            AppLog.logI("$TAG 本地语音包安装完成 version=$version")
            runCatching { VoiceAssistantService.reloadTts(context) }
        }.onFailure {
            staging.deleteRecursively()
            _state.value = TtsPackageState.Failed(it.message ?: "安装失败")
            throw it
        }
    }

    private fun commit(context: Context, staging: File, version: String, sizeBytes: Long) {
        val safeVersion = version.replace(Regex("[^0-9A-Za-z._-]"), "_")
        val root = packageRoot(context)
        val finalDir = File(root, safeVersion)
        if (finalDir.exists()) finalDir.deleteRecursively()
        File(staging, READY_FILE).writeText(safeVersion)
        if (!staging.renameTo(finalDir)) {
            staging.copyRecursively(finalDir, overwrite = true)
            staging.deleteRecursively()
        }
        prefs(context).edit()
            .putString(KEY_VERSION, safeVersion)
            .putLong(KEY_SIZE, sizeBytes)
            .apply()
        // 先让正在使用的引擎释放旧目录，再删除旧版本，避免边读边删。
        runCatching { SherpaOfflineTts.onPackageChanged() }
        root.listFiles()?.forEach { file ->
            if (file.name != safeVersion && file.name != WORK_DIR) {
                file.deleteRecursively()
            }
        }
    }

    private fun download(manifest: TtsPackageManifest, part: File) {
        val url = TtsPackageConfig.packageUrl(manifest)
        var offset = if (part.exists()) part.length() else 0L
        if (offset >= manifest.sizeBytes) {
            part.delete()
            offset = 0L
        }
        val builder = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
        if (offset > 0L) {
            builder.header("Range", "bytes=$offset-")
        }
        httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("下载失败：HTTP ${response.code()}")
            }
            val body = response.body() ?: throw IOException("下载内容为空")
            val append = response.code() == 206 && offset > 0L
            if (!append) offset = 0L
            val total = manifest.sizeBytes
            var downloaded = offset
            var lastPercent = -1
            FileOutputStream(part, append).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelRequested) throw CancellationException("已取消")
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val percent = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            _state.value = TtsPackageState.Downloading(downloaded, total)
                        }
                    }
                }
            }
            if (cancelRequested) throw CancellationException("已取消")
            if (part.length() != manifest.sizeBytes) {
                throw IOException("下载不完整，请重试")
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun isUsable(dir: File): Boolean {
        if (!File(dir, READY_FILE).exists()) return false
        return REQUIRED_FILES.all { File(dir, it).exists() }
    }

    private fun unzip(zip: File, dest: File) {
        val destPath = dest.canonicalPath + File.separator
        ZipFile(zip).use { archive ->
            val total = archive.size().coerceAtLeast(1)
            var count = 0
            val entries = archive.entries()
            while (entries.hasMoreElements()) {
                if (cancelRequested) throw CancellationException("已取消")
                val entry = entries.nextElement()
                val outFile = File(dest, entry.name)
                if (!outFile.canonicalPath.startsWith(destPath) &&
                    outFile.canonicalPath != dest.canonicalPath
                ) {
                    throw IOException("压缩包路径非法：${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    archive.getInputStream(entry).use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                count++
                if (count % 32 == 0) {
                    _state.value = TtsPackageState.Unpacking(count * 100 / total)
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(FileInputStream(file)).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format("%.0f MB", bytes / (1024.0 * 1024))
        else -> String.format("%.0f KB", bytes / 1024.0)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

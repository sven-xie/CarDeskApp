package com.sven.cardesk.voice

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.app.SearchManager
import com.google.gson.JsonParser
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.AppInfo
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 语音“打开音乐 / 我想听某某的歌 / 想听某某歌曲”的音乐应用选择与播放 Intent 构建。
 *
 * <p>优先第三方音乐 App（网易云音乐、QQ 音乐、酷狗、酷我、汽水、咪咕等），
 * 第三方都未安装时才回退系统音乐。指定歌曲时优先通过网易云 / QQ 音乐搜索接口
 * 解析出歌曲 ID，用官方 URI Scheme 直接打开并播放对应歌曲；其它应用依次尝试
 * 标准媒体搜索播放 Intent、应用内搜索 Intent，最后回退普通启动应用窗口。</p>
 */
object MusicCommandSupport {

    data class MusicLaunchPlan(
        val intent: Intent?,
        /** true 表示 Intent 已携带搜索 / 播放目标歌曲的信息。 */
        val canPlayQuery: Boolean
    )

    /** 第三方音乐应用，按优先顺序排列。 */
    private val THIRD_PARTY_MUSIC_PACKAGES = listOf(
        "com.netease.cloudmusic",           // 网易云音乐
        "com.tencent.qqmusic",              // QQ音乐
        "com.kugou.android",                // 酷狗音乐
        "cn.kuwo.player",                   // 酷我音乐
        "com.luna.music",                   // 汽水音乐
        "cmccwm.mobilemusic",               // 咪咕音乐
        "com.google.android.apps.youtube.music",
        "com.spotify.music",
        "com.ximalaya.ting.android"         // 喜马拉雅（音频）
    )

    private val SYSTEM_MUSIC_PACKAGES = setOf(
        "com.android.music",
        "com.google.android.music",
        "com.android.mediacenter",
        "com.miui.player",
        "com.miui.music",
        "com.coloros.music",
        "com.oppo.music",
        "com.heytap.music",
        "com.vivo.music",
        "com.huawei.music",
        "com.samsung.android.music",
        "com.sec.android.app.music",
        "com.meizu.media.music",
        "com.sonyericsson.music",
        "com.oneplus.music"
    )

    private val MUSIC_LABEL_KEYWORDS = listOf(
        "音乐", "music", "播放器", "听歌", "酷狗", "酷我", "网易云",
        "qq音乐", "咪咕", "汽水", "spotify"
    )

    private val searchClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    fun isSystemMusicPackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        if (packageName in SYSTEM_MUSIC_PACKAGES) return true
        val lower = packageName.lowercase()
        return lower.startsWith("com.android.music") ||
                lower.startsWith("com.google.android.music") ||
                lower.startsWith("com.miui.player") ||
                lower.startsWith("com.miui.music") ||
                lower.startsWith("com.coloros.music") ||
                lower.startsWith("com.oppo.music") ||
                lower.startsWith("com.heytap.music") ||
                lower.startsWith("com.vivo.music") ||
                lower.startsWith("com.huawei.music") ||
                lower.startsWith("com.samsung.android.music") ||
                lower.startsWith("com.sec.android.app.music") ||
                lower.startsWith("com.android.mediacenter")
    }

    fun isMusicPackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        if (packageName in THIRD_PARTY_MUSIC_PACKAGES) return true
        if (isSystemMusicPackage(packageName)) return true
        val lower = packageName.lowercase()
        return lower.contains("music") ||
                lower.contains("kugou") ||
                lower.contains("kuwo")
    }

    fun isMusicApp(app: AppInfo): Boolean {
        if (isMusicPackage(app.packageName)) return true
        val label = app.label.trim().lowercase()
        if (label.isBlank()) return false
        return MUSIC_LABEL_KEYWORDS.any { label.contains(it) }
    }

    /**
     * 选择音乐应用：优先第三方音乐 App，其次未知第三方音乐 App，最后系统音乐。
     *
     * @param preferredPackage 当前已在窗口打开的音乐应用包名。
     */
    fun selectMusicApp(
        apps: List<AppInfo>,
        preferredPackage: String? = null
    ): AppInfo? {
        val musicApps = apps.filter { isMusicApp(it) }
        if (musicApps.isEmpty()) return null
        if (!preferredPackage.isNullOrBlank()) {
            musicApps.firstOrNull { it.packageName == preferredPackage }
                ?.let { return it }
        }
        return musicApps.minWithOrNull(
            compareBy<AppInfo> { priorityOf(it.packageName) }
                .thenByDescending { it.popularity }
                .thenBy { it.label }
        )
    }

    private fun priorityOf(packageName: String): Int {
        val index = THIRD_PARTY_MUSIC_PACKAGES.indexOf(packageName)
        if (index >= 0) return index
        if (isSystemMusicPackage(packageName)) return 1000
        val lower = packageName.lowercase()
        if (lower.startsWith("com.android.") ||
            lower.startsWith("com.google.") ||
            lower.startsWith("com.miui.") ||
            lower.startsWith("com.coloros.") ||
            lower.startsWith("com.oppo.") ||
            lower.startsWith("com.vivo.") ||
            lower.startsWith("com.huawei.") ||
            lower.startsWith("com.samsung.")
        ) {
            return 900
        }
        return 100
    }

    /**
     * 为指定音乐应用构建打开 / 播放 Intent。
     *
     * @param query 歌曲名或歌手名（“周杰伦的歌”已提取为“周杰伦”）
     * @param artistOnly true 表示用户说的是“某某的歌”，优先按歌手播放
     */
    fun buildMusicLaunchPlan(
        context: Context,
        packageName: String,
        query: String,
        artistOnly: Boolean
    ): MusicLaunchPlan {
        val q = query.trim()
        if (q.isEmpty()) {
            return MusicLaunchPlan(intent = null, canPlayQuery = false)
        }
        val encoded = Uri.encode(q)
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP

        // 1) 网易云音乐：解析歌曲 ID 后打开 orpheus://song/{id}/?autoplay=1 直接播放。
        if (packageName.startsWith("com.netease.cloudmusic")) {
            val songId = searchNetEaseSongId(q)
            if (songId != null && songId > 0) {
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("orpheus://song/$songId/?autoplay=1")
                ).apply {
                    setPackage(packageName)
                    addFlags(flags)
                }
                if (resolveActivity(context, intent)) {
                    AppLog.logI(
                        "MusicCommandSupport 网易云解析歌曲成功 query=$q songId=$songId"
                    )
                    return MusicLaunchPlan(intent, canPlayQuery = true)
                }
            }
        }

        // 2) QQ音乐：解析 songmid 后通过 playSonglist 直接播放。
        if (packageName.startsWith("com.tencent.qqmusic")) {
            val songMid = searchQqSongMid(q)
            if (!songMid.isNullOrBlank()) {
                val payload = "\"song\":[{\"type\":\"0\",\"songmid\":\"$songMid\"}]," +
                        "\"action\":\"play\""
                val json = "{$payload}"
                val uri = Uri.parse(
                    "qqmusic://qq.com/media/playSonglist?p=${Uri.encode(json)}"
                )
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(packageName)
                    addFlags(flags)
                }
                if (resolveActivity(context, intent)) {
                    AppLog.logI(
                        "MusicCommandSupport QQ音乐解析歌曲成功 query=$q songMid=$songMid"
                    )
                    return MusicLaunchPlan(intent, canPlayQuery = true)
                }
            }
        }

        // 3) Spotify 搜索页。
        if (packageName == "com.spotify.music") {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:$encoded"))
                .apply {
                    setPackage(packageName)
                    addFlags(flags)
                }
            if (resolveActivity(context, intent)) {
                return MusicLaunchPlan(intent, canPlayQuery = true)
            }
        }

        // 4) Android 标准“按搜索词播放”Intent（音乐 App 支持语音唤醒播放时可直接播放）。
        val playFocus = if (artistOnly) {
            "vnd.android.cursor.item/artist"
        } else {
            "vnd.android.cursor.item/audio"
        }
        val playFromSearch = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage(packageName)
            addFlags(flags)
            putExtra(SearchManager.QUERY, q)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, playFocus)
        }
        if (resolveActivity(context, playFromSearch)) {
            return MusicLaunchPlan(playFromSearch, canPlayQuery = true)
        }

        // 5) 通用应用内搜索 Intent。
        val appSearch = Intent(Intent.ACTION_SEARCH).apply {
            setPackage(packageName)
            addFlags(flags)
            putExtra(SearchManager.QUERY, q)
        }
        if (resolveActivity(context, appSearch)) {
            return MusicLaunchPlan(appSearch, canPlayQuery = true)
        }

        // 6) 兜底：普通启动 Intent，由调用方打开音乐 App 窗口后提示用户手动搜索。
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return MusicLaunchPlan(launchIntent, canPlayQuery = false)
    }

    private fun resolveActivity(context: Context, intent: Intent): Boolean =
        runCatching { context.packageManager.resolveActivity(intent, 0) }.getOrNull() != null

    private fun searchNetEaseSongId(query: String): Long? = runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://music.163.com/api/search/get/web?" +
                "csrf_token=&type=1&offset=0&total=true&limit=1&s=$encoded"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://music.163.com/")
            .get()
            .build()
        searchClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body()?.string().orEmpty()
            if (body.isBlank()) return@use null
            val songs = JsonParser().parse(body).asJsonObject
                .getAsJsonObject("result")
                ?.getAsJsonArray("songs")
                ?: return@use null
            if (songs.size() == 0) return@use null
            songs[0].asJsonObject.get("id")?.asLong
        }
    }.onFailure {
        AppLog.logW("MusicCommandSupport 网易云搜索歌曲失败 query=$query：${it.message}")
    }.getOrNull()

    private fun searchQqSongMid(query: String): String? = runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?" +
                "w=$encoded&format=json&p=1&n=1"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://y.qq.com/")
            .get()
            .build()
        searchClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body()?.string().orEmpty()
            if (body.isBlank()) return@use null
            val list = JsonParser().parse(body).asJsonObject
                .getAsJsonObject("data")
                ?.getAsJsonObject("song")
                ?.getAsJsonArray("list")
                ?: return@use null
            if (list.size() == 0) return@use null
            list[0].asJsonObject.get("songmid")?.asString
        }
    }.onFailure {
        AppLog.logW("MusicCommandSupport QQ音乐搜索歌曲失败 query=$query：${it.message}")
    }.getOrNull()
}

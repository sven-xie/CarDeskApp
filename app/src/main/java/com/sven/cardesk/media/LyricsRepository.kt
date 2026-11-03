package com.sven.cardesk.media

import com.google.gson.JsonParser
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 从网易云音乐公开接口按歌曲名 / 歌手搜索歌词。
 *
 * 媒体会话通常不提供标准歌词字段，因此这里做在线兜底。
 * 拉取失败时返回空列表，Dock 继续显示歌手名。
 */
object LyricsRepository {

    private const val SEARCH_BASE =
        "https://music.163.com/api/search/get/web?csrf_token=&type=1&offset=0&total=true&limit=5&s="
    private const val LYRIC_BASE =
        "https://music.163.com/api/song/lyric?lv=-1&kv=-1&tv=-1&id="
    private const val MAX_LINES = 300

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val tagPattern = Regex("\\[[^]]*]")

    suspend fun fetch(title: String, artist: String?): List<String> = withContext(Dispatchers.IO) {
        val safeTitle = title.trim()
        if (safeTitle.isEmpty()) return@withContext emptyList()

        val songId = runCatching {
            val combined = if (artist.isNullOrBlank()) safeTitle else "$safeTitle ${artist.trim()}"
            searchSongId(listOf(combined, safeTitle))
        }.onFailure {
            AppLog.w("LyricsRepository 搜索歌词失败：${it.message}")
        }.getOrNull()

        if (songId == null) {
            AppLog.w("LyricsRepository 未找到歌曲：$safeTitle")
            return@withContext emptyList()
        }

        runCatching {
            fetchLyricLines(songId)
        }.onFailure {
            AppLog.w("LyricsRepository 获取歌词失败：${it.message}")
        }.getOrDefault(emptyList())
    }

    private fun searchSongId(queries: List<String>): Long? {
        for (query in queries.distinct()) {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val body = request(SEARCH_BASE + encoded) ?: continue
            val songs = runCatching {
                JsonParser().parse(body).asJsonObject
                    .getAsJsonObject("result")
                    ?.getAsJsonArray("songs")
            }.getOrNull() ?: continue
            if (songs.size() == 0) continue
            val id = runCatching { songs.get(0).asJsonObject.get("id").asLong }.getOrNull()
            if (id != null && id > 0) return id
        }
        return null
    }

    private fun fetchLyricLines(songId: Long): List<String> {
        val body = request(LYRIC_BASE + songId) ?: return emptyList()
        val lrc = runCatching {
            JsonParser().parse(body).asJsonObject
                .getAsJsonObject("lrc")
                ?.get("lyric")?.asString
        }.getOrNull() ?: return emptyList()
        if (lrc.isBlank()) return emptyList()

        return lrc.lineSequence()
            .map { line -> line.replace(tagPattern, "").trim() }
            .filter { it.isNotBlank() }
            .take(MAX_LINES)
            .toList()
    }

    private fun request(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://music.163.com/")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            return response.body()?.string()?.takeIf { it.isNotBlank() }
        }
    }
}

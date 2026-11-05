package com.sven.cardesk.media

import com.sven.cardesk.data.BaseBean

/** 带时间轴的一行歌词。 */
data class LyricLine(
    val timeMs: Long,
    val text: String,
    val synced: Boolean = true
) : BaseBean()

/**
 * LRC 歌词解析器。
 *
 * 支持一行多个时间标签（如 `[00:12.00][01:20.00]歌词`），
 * 没有时间标签的纯文本歌词按固定行间隔生成时间轴，
 * 保证歌词始终由播放进度驱动，而不是独立定时轮播。
 */
object LrcParser {

    private const val DEFAULT_PLAIN_LINE_MS = 4_000L
    private const val MAX_LINES = 300
    private val timeTagPattern =
        Regex("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
    private val metadataTagPattern = Regex("\\[[a-zA-Z]+:[^]]*]")

    fun parse(raw: String, maxLines: Int = MAX_LINES): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val timed = mutableListOf<LyricLine>()
        raw.lineSequence().forEach { line ->
            val matches = timeTagPattern.findAll(line).toList()
            if (matches.isEmpty()) return@forEach
            val text = timeTagPattern.replace(line, "")
                .replace(metadataTagPattern, "")
                .trim()
            if (text.isBlank()) return@forEach
            matches.forEach { match ->
                timed += LyricLine(parseTimeMs(match), text)
            }
        }
        if (timed.isNotEmpty()) {
            return timed.sortedBy { it.timeMs }.take(maxLines)
        }

        // 没有时间标签时使用固定间隔，至少让歌词随播放进度前进 / 暂停。
        return raw.lineSequence()
            .map { line ->
                timeTagPattern.replace(line, "")
                    .replace(metadataTagPattern, "")
                    .trim()
            }
            .filter { it.isNotBlank() }
            .take(maxLines)
            .mapIndexed { index, text -> LyricLine(index * DEFAULT_PLAIN_LINE_MS, text, synced = false) }
            .toList()
    }

    private fun parseTimeMs(match: MatchResult): Long {
        val minutes = match.groupValues[1].toLongOrNull() ?: 0L
        val seconds = match.groupValues[2].toLongOrNull() ?: 0L
        val fraction = match.groupValues[3]
        val fractionMs = when (fraction.length) {
            0 -> 0L
            1 -> (fraction.toLongOrNull() ?: 0L) * 100L
            2 -> (fraction.toLongOrNull() ?: 0L) * 10L
            else -> fraction.take(3).toLongOrNull() ?: 0L
        }
        return (minutes * 60_000L + seconds * 1_000L + fractionMs).coerceAtLeast(0L)
    }
}

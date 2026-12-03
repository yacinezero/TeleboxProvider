package com.telebox

object TitleParser {
    data class ParsedTitle(
        val title: String,
        val year: Int? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val part: Int? = null,
        val label: String = title
    )

    fun clean(raw: String, context: String = "auto"): ParsedTitle {
        val original = raw.trim()
            .replace(Regex("(?i)\\s*[-–:]?\\s*(movie|series|film|فيلم|مسلسل)\\s*$"), "")
            .trim()
        val isFile = context == "file" || original.substringAfterLast('.', "").lowercase() in
            setOf("mp4", "mkv", "webm", "mov", "m4v", "avi", "ts")
        val normalized = normalizeArabic(original)
        val seasonEpisode = Regex("(?i)\\bS(\\d{1,2})\\s*E(\\d{1,3})\\b").find(original)
        val arabicSeason = Regex("(?i)(?:الموسم|موسم)\\s*([^\\s._-]+(?:\\s+عشر)?(?:ة)?)").find(normalized)
        val englishSeason = Regex("(?i)(?:season|s)\\s*(\\d{1,2})\\b").find(original)
        val numericSeason = if (!isFile) Regex("^(\\d{1,2})$").find(original.substringBeforeLast('.')) else null
        val season = seasonEpisode?.groupValues?.get(1)?.toIntOrNull()
            ?: englishSeason?.groupValues?.get(1)?.toIntOrNull()
            ?: arabicSeason?.groupValues?.get(1)?.let(::ordinal)
            ?: numericSeason?.groupValues?.get(1)?.toIntOrNull()

        val arabicPart = Regex("(?i)(?:الجزء|جزء)\\s*([^\\s._-]+(?:\\s+عشر)?(?:ة)?)").find(normalized)
        val englishPart = Regex("(?i)(?:part|cd|disc)\\s*(\\d{1,2})\\b").find(original)
        val part = englishPart?.groupValues?.get(1)?.toIntOrNull()
            ?: arabicPart?.groupValues?.get(1)?.let(::ordinal)

        val epOnly = Regex("(?i)\\b(?:EP|EPISODE|Episode|الحلقة)\\s*[-._ ]*(\\d{1,3})\\b").find(normalized)
        val numericEpisode = Regex("^\\d{1,3}\\.(?:mp4|mkv|webm|mov|m4v|ts)$", RegexOption.IGNORE_CASE)
            .find(original)?.value?.substringBefore('.')?.toIntOrNull()
        val dottedEpisode = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.[^.]+$").find(original)
        val episode = seasonEpisode?.groupValues?.get(2)?.toIntOrNull()
            ?: epOnly?.groupValues?.get(1)?.toIntOrNull()
            ?: dottedEpisode?.groupValues?.get(2)?.toIntOrNull()
            ?: numericEpisode
        val finalSeason = seasonEpisode?.groupValues?.get(1)?.toIntOrNull() ?: season

        var value = original.substringBeforeLast('.', original)
            .replace(Regex("[._]+"), " ")
        val year = Regex("\\b((?:19|20)\\d{2})\\b").find(value)?.groupValues?.get(1)?.toIntOrNull()
        value = value
            .replace(Regex("(?i)\\b(?:S\\d{1,2}\\s*E\\d{1,3}|EP(?:ISODE)?[ ._-]?\\d{1,3})\\b"), " ")
            .replace(Regex("(?i)\\b(?:الموسم|موسم|season|s|الجزء|جزء|part|cd|disc)\\s*[\\wء-ي]+\\b"), " ")
            .replace(Regex("(?i)\\b(?:\\d{3,4}p|4k|8k|web[- ]?dl|webrip|bluray|brrip|hdr|x26[45]|hevc|aac|proper|repack)\\b"), " ")
            .replace(Regex("\\[[^]]*]"), " ")
            .replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '-', '_')
        if (value.isBlank()) value = original.substringBeforeLast('.').trim().ifBlank { original }
        val label = when {
            finalSeason != null && episode != null -> "S${finalSeason.toString().padStart(2, '0')}E${episode.toString().padStart(2, '0')}"
            episode != null -> "الحلقة ${episode.toString().padStart(2, '0')}"
            part != null -> "Part $part"
            else -> original
        }
        return ParsedTitle(value, year, finalSeason, episode, part, label)
    }

    fun normalized(raw: String): String = normalizeArabic(clean(raw).title)
        .lowercase()
        .replace(Regex("\\b(?:part|cd|disc|season|الموسم|الجزء)\\s*[-._ ]*\\d+\\b"), " ")
        .replace(Regex("\\[[^]]*]"), " ")
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun identity(raw: String): String = normalized(raw)

    private fun normalizeArabic(value: String): String = value
        .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
        .replace('ى', 'ي').replace('ة', 'ه')
        .replace(Regex("[ًٌٍَُِّْ]"), "")
        .replace(Regex("\\s+"), " ").trim()

    private fun ordinal(raw: String): Int? {
        val value = normalizeArabic(raw).lowercase().trim()
        return value.toIntOrNull() ?: mapOf(
            "اول" to 1, "اولى" to 1, "اول" to 1, "ثاني" to 2, "ثانيه" to 2,
            "ثالث" to 3, "ثالثه" to 3, "رابع" to 4, "خامس" to 5, "سادس" to 6,
            "سابع" to 7, "ثامن" to 8, "تاسع" to 9, "عاشر" to 10,
            "حادي عشر" to 11, "ثاني عشر" to 12
        )[value]
    }
}

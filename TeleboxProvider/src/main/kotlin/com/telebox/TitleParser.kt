package com.telebox

object TitleParser {
    data class ParsedTitle(
        val title: String,
        val year: Int? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val part: Int? = null,
        val quality: Int? = null,
        val label: String = title
    )

    private val resolutions = setOf(240, 360, 480, 576, 720, 1080, 1440, 2160, 4320)
    private val videoExtensions = setOf("mp4", "mkv", "webm", "mov", "m4v", "avi", "ts", "m3u8")

    fun clean(raw: String, isFolder: Boolean): ParsedTitle {
        val base0 = raw.trim()
        val base = if (isFolder) base0 else base0.substringBeforeLast('.', base0)
        val ext = raw.substringAfterLast('.', "").lowercase()
        val file = !isFolder && ext in videoExtensions
        val gluedYear = Regex("(?<=\\p{L})(19|20)\\d{2}$").find(base)
        var year = gluedYear?.value?.toIntOrNull()
        var work = if (gluedYear != null) base.removeSuffix(gluedYear.value) else base
        val qualityMatch = Regex("(?i)\\b(240|360|480|576|720|1080|1440|2160|4320)[pi]?\\b").find(work)
            ?: Regex("^(240|360|480|576|720|1080|1440|2160|4320)$").find(work.trim())
        val quality = qualityMatch?.value?.filter(Char::isDigit)?.toIntOrNull()?.takeIf { it in resolutions }
        if (qualityMatch != null) work = work.replace(qualityMatch.value, " ")
        val se = Regex("(?i)\\bS(\\d{1,2})\\s*E(\\d{1,3})\\b").find(work)
        val xe = Regex("(?i)\\b(\\d{1,2})\\s*[xX×]\\s*(\\d{1,3})\\b").find(work)
        val seasonEpisode = Regex("(?i)\\b(?:season|الموسم)\\s*(\\d{1,2})\\s*(?:episode|ep|الحلقة)\\s*(\\d{1,3})\\b").find(work)
        val ep = Regex("(?i)\\b(?:EP|EPISODE|الحلقة)\\s*[-._ ]*(\\d{1,3})\\b").find(work)
        val season = se?.groupValues?.get(1)?.toIntOrNull()
            ?: xe?.groupValues?.get(1)?.toIntOrNull()
            ?: seasonEpisode?.groupValues?.get(1)?.toIntOrNull()
            ?: if (isFolder) parseSeason(work) else null
        val part = if (isFolder) parsePart(work) else null
        var episode = se?.groupValues?.get(2)?.toIntOrNull()
            ?: xe?.groupValues?.get(2)?.toIntOrNull()
            ?: seasonEpisode?.groupValues?.get(2)?.toIntOrNull()
            ?: ep?.groupValues?.get(1)?.toIntOrNull()
        val numeric = Regex("^(\\d{1,3})$").find(work.trim())
        if (numeric != null && quality == null) {
            if (isFolder) return ParsedTitle(work, year, numeric.value.toInt(), null, part, quality, "الموسم ${numeric.value}")
            if (file) episode = numeric.value.toInt()
        }
        val dotted = Regex("^(\\d{1,3})\\.(\\d{1,3})$").find(work.trim())
        if (dotted != null && quality == null && !isFolder) episode = dotted.groupValues[2].toIntOrNull()
        val trailing = Regex("(?<=\\s)(\\d{1,3})$").find(work.trim())
        if (trailing != null && episode == null && quality == null && !isFolder) {
            episode = trailing.value.toIntOrNull()
            work = work.trim().removeSuffix(trailing.value).trim()
        }
        var title = work.replace(Regex("[._]+"), " ")
            .replace(Regex("(?i)\\b(?:S\\d{1,2}\\s*E\\d{1,3}|EP(?:ISODE)?[ ._-]?\\d{1,3}|الحلقة\\s*\\d{1,3})\\b"), " ")
            .replace(Regex("(?i)\\b\\d{1,2}\\s*[xX×]\\s*\\d{1,3}\\b"), " ")
            .replace(Regex("(?i)\\b(?:season|الموسم)\\s*\\d{1,2}\\s*(?:episode|ep|الحلقة)\\s*\\d{1,3}\\b"), " ")
            .replace(Regex("(?i)\\bS\\d{1,2}\\b"), " ")
            .replace(Regex("(?i)\\b(?:الموسم|موسم|season|الجزء|جزء|part|cd|disc)\\s*[\\wء-ي]+\\b"), " ")
            .replace(Regex("(?i)\\b(?:\\d{3,4}[pi]|4k|8k|web[- ]?dl|webrip|bluray|brrip|hdr|x26[45]|hevc|aac|proper|repack)\\b"), " ")
            .replace(Regex("(?i)\\s*[-–:]?\\s*(movie|series|film|فيلم|مسلسل)\\s*$"), " ")
            .replace(Regex("\\[[^\\]]*\\]"), " ").replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("\\s+"), " ").trim(' ', '-', '_')
        if (year == null) year = Regex("\\b((?:19|20)\\d{2})\\b").find(title)?.groupValues?.get(1)?.toIntOrNull()
        if (title.isBlank()) title = base
        val label = when {
            season != null && episode != null -> "S%02dE%02d".format(season, episode)
            episode != null -> "الحلقة $episode"
            part != null -> "الجزء $part"
            else -> title
        }
        return ParsedTitle(title, year, season, episode, part, quality, label)
    }

    fun clean(raw: String, context: String = "auto"): ParsedTitle = clean(raw, context == "folder" || (context == "auto" && raw.substringAfterLast('.', "").lowercase() !in videoExtensions))
    fun parseSeason(name: String): Int? {
        val n = normalizeArabic(name)
        Regex("(?i)(?:الموسم|موسم)\\s*(.+)$").find(n)?.groupValues?.get(1)?.let { ordinal(it)?.let { v -> return v } }
        Regex("(?i)(?:season|s)\\s*(\\d{1,2})\\b").find(n)?.groupValues?.get(1)?.let { return it.toIntOrNull() }
        return Regex("^(\\d{1,2})$").find(n.trim())?.groupValues?.get(1)?.toIntOrNull()
    }
    fun parsePart(name: String): Int? {
        val n = normalizeArabic(name)
        Regex("(?i)(?:الجزء|جزء)\\s*(.+)$").find(n)?.groupValues?.get(1)?.let { ordinal(it)?.let { v -> return v } }
        Regex("(?i)(?:part|cd|disc)\\s*(\\d{1,2})\\b").find(n)?.groupValues?.get(1)?.let { return it.toIntOrNull() }
        return null
    }
    fun normalized(raw: String): String = normalizeArabic(clean(raw).title).lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").replace(Regex("\\s+"), " ").trim()
    fun identity(raw: String): String = normalized(raw)
    private fun normalizeArabic(v: String): String = v.replace('أ','ا').replace('إ','ا').replace('آ','ا').replace('ى','ي').replace('ة','ه').replace(Regex("[ًٌٍَُِّْ]"), "").replace(Regex("\\s+"), " ").trim()
    private fun ordinal(raw: String): Int? = normalizeArabic(raw).lowercase().trim().toIntOrNull() ?: mapOf("اول" to 1, "اولي" to 1, "ثاني" to 2, "ثانيه" to 2, "ثالث" to 3, "ثالثه" to 3, "رابع" to 4, "خامس" to 5, "سادس" to 6, "سابع" to 7, "ثامن" to 8, "تاسع" to 9, "عاشر" to 10, "حادي عشر" to 11, "ثاني عشر" to 12)[normalizeArabic(raw).lowercase().trim()]
}

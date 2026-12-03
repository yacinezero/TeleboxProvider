package com.telebox

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.io.File
import kotlin.math.abs

object MetadataManager {
    private const val POSITIVE_TTL = 30L * 24 * 60 * 60 * 1000
    private const val NEGATIVE_TTL = 24L * 60 * 60 * 1000
    private val mapper = jacksonObjectMapper()
    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()
    private val semaphore = Semaphore(4)
    private data class Cached(val expiresAt: Long, val value: String?)
    private val cache = ConcurrentHashMap<String, Cached>()

    suspend fun cachedPoster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? {
        val parsed = TitleParser.clean(title)
        val key = cacheKey(parsed.title, year ?: parsed.year, isSeries)
        val now = System.currentTimeMillis()
        cache[key]?.takeIf { it.expiresAt > now }?.let { return it.value }
        readDisk(key, now)?.let { disk ->
            cache[key] = Cached(disk.first, disk.second)
            return disk.second
        }
        return null
    }

    suspend fun poster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? {
        val parsed = TitleParser.clean(title)
        val normalized = TitleParser.normalized(parsed.title)
        val effectiveYear = year ?: parsed.year
        val key = cacheKey(normalized, effectiveYear, isSeries)
        val now = System.currentTimeMillis()
        cache[key]?.takeIf { it.expiresAt > now }?.let { return it.value }
        readDisk(key, now)?.let { disk ->
            cache[key] = Cached(disk.first, disk.second)
            return disk.second
        }
        val result = semaphore.withPermit {
            findPoster(parsed.title, effectiveYear, isSeries, tmdbKey)
        }
        cache[key] = Cached(now + if (result == null) NEGATIVE_TTL else POSITIVE_TTL, result)
        writeDisk(key, now + if (result == null) NEGATIVE_TTL else POSITIVE_TTL, result)
        return result
    }

    private fun diskFile(key: String): File? = TeleboxProvider.appContext?.let {
        File(File(File(it.cacheDir, "telebox"), "posters"), "${key.hashCode()}.cache")
    }

    private fun readDisk(key: String, now: Long): Pair<Long, String?>? = runCatching {
        val file = diskFile(key) ?: return null
        if (!file.exists()) return null
        val lines = file.readLines()
        val expires = lines.firstOrNull()?.toLongOrNull() ?: return null
        if (expires <= now) return null
        expires to lines.drop(1).joinToString("\n").takeUnless { it == "__NULL__" }
    }.getOrNull()

    private fun writeDisk(key: String, expires: Long, value: String?) = runCatching {
        val file = diskFile(key) ?: return@runCatching Unit
        file.parentFile?.mkdirs()
        file.writeText("$expires\n${value ?: "__NULL__"}")
    }

    private fun cacheKey(title: String, year: Int?, isSeries: Boolean): String =
        "${TitleParser.normalized(title)}:${year ?: 0}:${if (isSeries) "series" else "movie"}"

    private fun findPoster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String): String? {
        if (isSeries) {
            findTvMaze(title, year)?.let { return it }
            findImdb(title, year, series = true)?.let { return it }
        } else {
            findImdb(title, year, series = false)?.let { return it }
        }
        if (tmdbKey.isNotBlank()) findTmdb(title, year, isSeries, tmdbKey)?.let { return it }
        findWikipedia(title, year)?.let { return it }
        return null
    }

    suspend fun posterAndCache(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = "") =
        poster(title, year, isSeries, tmdbKey)

    private fun findWikipedia(title: String, year: Int?): String? {
        val root = runCatching { get("https://en.wikipedia.org/api/rest_v1/page/summary/${encode(title)}") }.getOrNull()
            ?: return null
        val candidate = root.path("title").asText("")
        if (!accepted(candidate, title, year, year)) return null
        return sequenceOf(
            root.path("originalimage").path("source").asText(""),
            root.path("thumbnail").path("source").asText("")
        ).firstOrNull { it.startsWith("http") }
    }

    suspend fun plot(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? {
        if (isSeries) {
            runCatching { get("https://api.tvmaze.com/search/shows?q=${encode(title)}") }
                .getOrNull()?.asSequence()?.mapNotNull { item ->
                    val show = item.path("show")
                    if (accepted(show.path("name").asText(""), title,
                            show.path("premiered").asText("").take(4).toIntOrNull(), year))
                        show.path("summary").asText("").replace(Regex("<[^>]*>"), "").trim().takeIf { it.isNotBlank() }
                    else null
                }?.firstOrNull()?.let { return it }
        }
        val wiki = runCatching { get("https://en.wikipedia.org/api/rest_v1/page/summary/${encode(title)}") }.getOrNull()
        if (wiki != null && accepted(wiki.path("title").asText(""), title, year, year))
            wiki.path("extract").asText("").takeIf { it.isNotBlank() }?.let { return it }
        if (tmdbKey.isNotBlank()) {
            val kind = if (isSeries) "tv" else "movie"
            val root = runCatching { get("https://api.themoviedb.org/3/search/$kind?api_key=${encode(tmdbKey)}&query=${encode(title)}&language=en") }.getOrNull()
            root?.path("results")?.asSequence()?.mapNotNull { item ->
                val candidate = item.path("title").asText(item.path("name").asText(""))
                if (accepted(candidate, title, null, year)) item.path("overview").asText("").takeIf { it.isNotBlank() } else null
            }?.firstOrNull()?.let { return it }
        }
        return null
    }

    private fun findTvMaze(title: String, year: Int?): String? {
        val root = runCatching { get("https://api.tvmaze.com/search/shows?q=${encode(title)}") }.getOrNull()
            ?: return null
        return root.elements().asSequence()
            .mapNotNull { item ->
                val show = item.path("show")
                val candidate = show.path("name").asText("")
                if (!accepted(candidate, title, show.path("premiered").asText("").take(4).toIntOrNull(), year)) null
                else show.path("image").path("original").asText("").takeIf { it.startsWith("http") }
            }
            .firstOrNull()
    }

    private fun findImdb(title: String, year: Int?, series: Boolean): String? {
        val first = title.firstOrNull()?.lowercaseChar() ?: return null
        val root = runCatching {
            get("https://v2.sg.media-imdb.com/suggestion/$first/${encode(title)}.json")
        }.getOrNull() ?: return null
        return root.path("d").asSequence()
            .filter { item ->
                val qid = item.path("qid").asText("")
                if (series) qid == "tvSeries" else qid == "movie"
            }
            .filter { item ->
                accepted(item.path("l").asText(""), title, item.path("y").asInt(0).takeIf { it > 0 }, year)
            }
            .mapNotNull { it.path("i").path("imageUrl").asText("").takeIf { it.startsWith("http") } }
            .firstOrNull()
            ?.replace("_V1_.jpg", "_V1_QL75_UX500_.jpg")
    }

    private fun findTmdb(title: String, year: Int?, isSeries: Boolean, key: String): String? {
        val kind = if (isSeries) "tv" else "movie"
        val url = "https://api.themoviedb.org/3/search/$kind?api_key=${encode(key)}&query=${encode(title)}&language=en"
        val root = runCatching { get(url) }.getOrNull() ?: return null
        return root.path("results").asSequence().mapNotNull { item ->
            val candidate = item.path("title").asText(item.path("name").asText(""))
            val date = item.path("release_date").asText(item.path("first_air_date").asText(""))
            val poster = item.path("poster_path").asText("")
            if (accepted(candidate, title, date.take(4).toIntOrNull(), year) && poster.isNotBlank()) {
                "https://image.tmdb.org/t/p/w500$poster"
            } else null
        }.firstOrNull()
    }

    private fun accepted(candidate: String, requested: String, candidateYear: Int?, requestedYear: Int?): Boolean {
        val left = TitleParser.normalized(candidate)
        val right = TitleParser.normalized(requested)
        if (left.isBlank() || right.isBlank()) return false
        val a = left.split(" ").filter { it.isNotBlank() }.toSet()
        val b = right.split(" ").filter { it.isNotBlank() }.toSet()
        val jaccard = if (a.isEmpty() && b.isEmpty()) 1.0 else a.intersect(b).size.toDouble() / a.union(b).size
        val charRatio = levenshteinSimilarity(left, right)
        val exactTokens = a == b
        val containment = (a.containsAll(b) || b.containsAll(a)) &&
            (requestedYear == null || candidateYear == null || abs(candidateYear - requestedYear) <= 1)
        if (!exactTokens && jaccard < 0.6 && charRatio < 0.85 && !containment) return false
        if (jaccard < 0.5) return false
        return requestedYear == null || candidateYear == null || abs(candidateYear - requestedYear) <= 1
    }

    private fun levenshteinSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isBlank() || b.isBlank()) return 0.0
        var previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val current = IntArray(b.length + 1)
            current[0] = i + 1
            for (j in b.indices) {
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + if (a[i] == b[j]) 0 else 1
                )
            }
            previous = current
        }
        return 1.0 - previous[b.length].toDouble() / maxOf(a.length, b.length)
    }

    private fun get(url: String): JsonNode? = client.newCall(
        Request.Builder().url(url).header("User-Agent", TeleboxProvider.BROWSER_UA).build()
    ).execute().use { response ->
        if (!response.isSuccessful) null else response.body?.string()?.let(mapper::readTree)
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
}

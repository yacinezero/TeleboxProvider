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
import kotlin.math.abs

object MetadataManager {
    private const val POSITIVE_TTL = 30L * 24 * 60 * 60 * 1000
    private const val NEGATIVE_TTL = 24L * 60 * 60 * 1000
    private const val PLACEHOLDER = "https://www.linkbox.to/favicon.ico"
    private val mapper = jacksonObjectMapper()
    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(2, TimeUnit.SECONDS)
        .build()
    private val semaphore = Semaphore(4)
    private data class Cached(val expiresAt: Long, val value: String?)
    private val cache = ConcurrentHashMap<String, Cached>()

    suspend fun poster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? {
        val parsed = TitleParser.clean(title)
        val normalized = TitleParser.normalized(parsed.title)
        val effectiveYear = year ?: parsed.year
        val key = "$normalized:${effectiveYear ?: 0}:${if (isSeries) "series" else "movie"}"
        val now = System.currentTimeMillis()
        cache[key]?.takeIf { it.expiresAt > now }?.let { return it.value ?: PLACEHOLDER }
        val result = semaphore.withPermit {
            findPoster(parsed.title, effectiveYear, isSeries, tmdbKey)
        }
        cache[key] = Cached(now + if (result == null) NEGATIVE_TTL else POSITIVE_TTL, result)
        return result ?: PLACEHOLDER
    }

    private fun findPoster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String): String? {
        if (isSeries) {
            findTvMaze(title, year)?.let { return it }
            findImdb(title, year, series = true)?.let { return it }
        } else {
            findImdb(title, year, series = false)?.let { return it }
        }
        if (tmdbKey.isNotBlank()) findTmdb(title, year, isSeries, tmdbKey)?.let { return it }
        return null
    }

    private fun findTvMaze(title: String, year: Int?): String? {
        val root = runCatching { get("https://api.tvmaze.com/search/shows?q=${encode(title)}") }.getOrNull()
            ?: return null
        return root.path("results").asSequence()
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
        val charRatio = sequenceSimilarity(left, right)
        if (maxOf(jaccard, charRatio) < 0.8) return false
        return requestedYear == null || candidateYear == null || abs(candidateYear - requestedYear) <= 1
    }

    private fun sequenceSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val longest = if (a.length >= b.length) a else b
        val shortest = if (a.length >= b.length) b else a
        if (longest.isBlank()) return 0.0
        return longest.windowed(shortest.length.coerceAtLeast(1), 1)
            .maxOfOrNull { window ->
                window.zip(shortest).count { it.first == it.second }.toDouble() / shortest.length
            } ?: 0.0
    }

    private fun get(url: String): JsonNode? = client.newCall(
        Request.Builder().url(url).header("User-Agent", TeleboxProvider.BROWSER_UA).build()
    ).execute().use { response ->
        if (!response.isSuccessful) null else response.body?.string()?.let(mapper::readTree)
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
}

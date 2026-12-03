package com.telebox

import android.content.Context
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

object MetadataManager {
    private const val POS = 30L * 24 * 3600 * 1000
    private const val NEG = 24L * 3600 * 1000
    private val mapper = jacksonObjectMapper()
    private val client = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS).build()
    private val sem = Semaphore(4)
    private data class Entry(val exp: Long, val poster: String?, val plot: String?)
    private val mem = ConcurrentHashMap<String, Entry>()
    @Volatile private var disk: File? = null

    fun attach(ctx: Context) {
        disk = File(ctx.cacheDir, "telebox-meta.json")
        runCatching { mapper.readTree(disk!!.readText()).fields().forEach { (k, v) -> mem[k] = Entry(v.path("exp").asLong(), v.path("p").asText("").ifBlank { null }, v.path("s").asText("").ifBlank { null }) } }
    }
    private fun save() = runCatching {
        val root = mapper.createObjectNode()
        mem.forEach { (k, v) -> root.putObject(k).put("exp", v.exp).put("p", v.poster ?: "").put("s", v.plot ?: "") }
        disk?.parentFile?.mkdirs(); disk?.writeText(mapper.writeValueAsString(root))
    }
    private fun key(title: String, year: Int?, series: Boolean) = "${TitleParser.normalized(title)}:${year ?: 0}:${if (series) "s" else "m"}"

    fun cachedPoster(title: String, isSeries: Boolean): String? {
        val p = TitleParser.clean(title, true)
        return mem[key(p.title, p.year, isSeries)]?.takeIf { it.exp > System.currentTimeMillis() }?.poster
    }
    suspend fun cachedPoster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? = cachedPoster(title, isSeries)
    suspend fun poster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? = entry(title, year, isSeries, tmdbKey).poster
    suspend fun posterAndCache(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? = poster(title, year, isSeries, tmdbKey)
    suspend fun plot(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? = entry(title, year, isSeries, tmdbKey).plot

    private suspend fun entry(title: String, year: Int?, series: Boolean, tmdbKey: String): Entry {
        val p = TitleParser.clean(title, true); val y = year ?: p.year; val k = key(p.title, y, series); val now = System.currentTimeMillis()
        mem[k]?.takeIf { it.exp > now }?.let { return it }
        val fetched = sem.withPermit { fetch(p.title, y, series, tmdbKey) }
        val result = Entry(now + if (fetched.poster == null && fetched.plot == null) NEG else POS, fetched.poster, fetched.plot)
        mem[k] = result; save(); return result
    }
    private fun fetch(title: String, year: Int?, series: Boolean, tmdbKey: String): Entry {
        var poster: String? = null; var plot: String? = null
        if (series) tvMaze(title, year)?.let { poster = it.first; plot = it.second }
        if (poster == null) imdb(title, year, series)?.let { poster = it }
        if (tmdbKey.isNotBlank() && (poster == null || plot == null)) tmdb(title, year, series, tmdbKey)?.let { if (poster == null) poster = it.first; if (plot == null) plot = it.second }
        if (poster == null || plot == null) wikipedia(title, year)?.let { if (poster == null) poster = it.first; if (plot == null) plot = it.second }
        return Entry(0, poster, plot)
    }
    private fun tvMaze(title: String, year: Int?): Pair<String?, String?>? {
        val root = runCatching { get("https://api.tvmaze.com/search/shows?q=${enc(title)}") }.getOrNull() ?: return null
        if (!root.isArray) return null
        return root.elements().asSequence().mapNotNull { item ->
            val show = item.path("show"); val name = show.path("name").asText(""); val y = show.path("premiered").asText("").take(4).toIntOrNull()
            if (!accepted(name, title, y, year)) null else show.path("image").path("original").asText("").ifBlank { null } to show.path("summary").asText("").replace(Regex("<[^>]*>"), "").ifBlank { null }
        }.firstOrNull()
    }
    private fun imdb(title: String, year: Int?, series: Boolean): String? {
        val first = title.firstOrNull()?.lowercaseChar() ?: return null
        val root = runCatching { get("https://v2.sg.media-imdb.com/suggestion/$first/${enc(title)}.json") }.getOrNull() ?: return null
        return root.path("d").elements().asSequence().filter { it.path("qid").asText("") == if (series) "tvSeries" else "movie" }.filter { accepted(it.path("l").asText(""), title, it.path("y").asInt(0).takeIf { y -> y > 0 }, year) }.mapNotNull { it.path("i").path("imageUrl").asText("").ifBlank { null } }.firstOrNull()
    }
    private fun tmdb(title: String, year: Int?, series: Boolean, key: String): Pair<String?, String?>? {
        val kind = if (series) "tv" else "movie"; val root = runCatching { get("https://api.themoviedb.org/3/search/$kind?api_key=${enc(key)}&query=${enc(title)}&language=en") }.getOrNull() ?: return null
        return root.path("results").elements().asSequence().mapNotNull { item ->
            val name = item.path("title").asText(item.path("name").asText("")); val y = item.path("release_date").asText(item.path("first_air_date").asText("")).take(4).toIntOrNull(); val p = item.path("poster_path").asText("").ifBlank { null }
            if (!accepted(name, title, y, year)) null else (p?.let { "https://image.tmdb.org/t/p/w500$it" } to item.path("overview").asText("").ifBlank { null })
        }.firstOrNull()
    }
    private fun wikipedia(title: String, year: Int?): Pair<String?, String?>? {
        val root = runCatching { get("https://en.wikipedia.org/api/rest_v1/page/summary/${enc(title)}") }.getOrNull() ?: return null
        if (!accepted(root.path("title").asText(""), title, null, year)) return null
        val p = root.path("originalimage").path("source").asText("").ifBlank { root.path("thumbnail").path("source").asText("") }.ifBlank { null }
        return p to root.path("extract").asText("").ifBlank { null }
    }
    private fun accepted(candidate: String, requested: String, cy: Int?, ry: Int?): Boolean {
        val a = TitleParser.normalized(candidate); val b = TitleParser.normalized(requested); if (a.isBlank() || b.isBlank()) return false
        val aa = a.split(" ").toSet(); val bb = b.split(" ").toSet(); val jac = aa.intersect(bb).size.toDouble() / aa.union(bb).size.coerceAtLeast(1); val lev = 1.0 - levenshtein(a, b).toDouble() / max(a.length, b.length).coerceAtLeast(1)
        return max(jac, lev) >= 0.6 && (ry == null || cy == null || abs(cy - ry) <= 1)
    }
    private fun levenshtein(a: String, b: String): Int { var p = IntArray(b.length + 1) { it }; for (i in a.indices) { val c = IntArray(b.length + 1); c[0] = i + 1; for (j in b.indices) c[j + 1] = minOf(c[j] + 1, p[j + 1] + 1, p[j] + if (a[i] == b[j]) 0 else 1); p = c }; return p[b.length] }
    private fun get(url: String): JsonNode? = client.newCall(Request.Builder().url(url).header("User-Agent", TeleboxProvider.BROWSER_UA).build()).execute().use { if (!it.isSuccessful) null else it.body?.string()?.let(mapper::readTree) }
    private fun enc(v: String) = URLEncoder.encode(v, Charsets.UTF_8.name())
}

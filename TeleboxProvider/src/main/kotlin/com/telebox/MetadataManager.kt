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
import kotlin.math.min

object MetadataManager {
    private const val POS = 30L * 24 * 3600 * 1000
    private const val NEG = 24L * 3600 * 1000
    private val mapper = jacksonObjectMapper()
    private val client = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build()
    private val sem = Semaphore(8)
    private data class Entry(val exp: Long, val poster: String?, val plot: String?)
    private val mem = ConcurrentHashMap<String, Entry>()
    @Volatile private var disk: File? = null

    fun attach(ctx: Context) {
        disk = File(ctx.cacheDir, "telebox-meta.json")
        runCatching { mapper.readTree(disk!!.readText()).fields().forEach { (k, v) -> mem[k] = Entry(v.path("exp").asLong(), v.path("p").asText("").ifBlank { null }, v.path("s").asText("").ifBlank { null }) } }
    }
    private fun save() = runCatching {
        val root = mapper.createObjectNode(); mem.forEach { (k, v) -> root.putObject(k).put("exp", v.exp).put("p", v.poster ?: "").put("s", v.plot ?: "") }
        disk?.parentFile?.mkdirs(); disk?.writeText(mapper.writeValueAsString(root))
    }
    private fun key(title: String, year: Int?, series: Boolean) = "${TitleParser.normalized(title)}:${year ?: 0}:${if (series) "s" else "m"}"
    fun cachedPoster(title: String, isSeries: Boolean): String? { val p = TitleParser.clean(title, true); return mem[key(p.title, p.year, isSeries)]?.takeIf { it.exp > System.currentTimeMillis() }?.poster }
    suspend fun cachedPoster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? = cachedPoster(title, isSeries)
    suspend fun poster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? = entry(title, year, isSeries, tmdbKey).poster
    suspend fun posterAndCache(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? = poster(title, year, isSeries, tmdbKey)
    suspend fun plot(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? = entry(title, year, isSeries, tmdbKey).plot

    private suspend fun entry(title: String, year: Int?, series: Boolean, tmdbKey: String): Entry {
        val p = TitleParser.clean(title, true); val y = year ?: p.year; val k = key(p.title, y, series); val now = System.currentTimeMillis()
        mem[k]?.takeIf { it.exp > now }?.let { return it }
        val f = sem.withPermit { fetch(p.title, y, series, tmdbKey) }
        val e = Entry(now + if (f.poster == null && f.plot == null) NEG else POS, f.poster, f.plot); mem[k] = e; save(); return e
    }
    private fun fetch(title: String, year: Int?, series: Boolean, tmdbKey: String): Entry {
        var poster: String? = null; var plot: String? = null
        if (series) tvMaze(title, year)?.let { poster = it.first; plot = it.second }
        if (poster == null) imdb(title, year, series)?.let { poster = it }
        if (tmdbKey.isNotBlank()) tmdb(title, year, series, tmdbKey, "ar")?.let { if (poster == null) poster = it.first; if (plot == null) plot = it.second }
        wikipediaAr(title)?.let {
            if (poster == null) poster = it.first
            if (it.second != null) plot = it.second
        }
        wikipedia(title, "en")?.let { if (poster == null) poster = it.first; if (plot == null) plot = it.second }
        if (poster == null || plot == null) wikipediaSearch(title)?.let {
            if (poster == null) poster = it.first
            if (plot == null) plot = it.second
        }
        if (plot == null && series) tvMaze(title, year)?.let { plot = it.second }
        return Entry(0, poster, plot)
    }
    private fun tvMaze(title: String, year: Int?): Pair<String?, String?>? {
        val root = get("https://api.tvmaze.com/search/shows?q=${enc(title)}") ?: return null
        if (!root.isArray) return null
        return root.elements().asSequence().mapNotNull { item ->
            val show = item.path("show"); val name = show.path("name").asText(""); val y = show.path("premiered").asText("").take(4).toIntOrNull()
            if (!accepted(name, title, y, year)) null else show.path("image").path("original").asText("").ifBlank { null } to show.path("summary").asText("").replace(Regex("<[^>]*>"), "").ifBlank { null }
        }.firstOrNull()
    }
    private fun imdb(title: String, year: Int?, series: Boolean): String? {
        val first = title.firstOrNull()?.lowercaseChar() ?: return null
        fun parse(root: JsonNode?): String? = root?.path("d")?.elements()?.asSequence()
            ?.filter { it.path("qid").asText("") == if (series) "tvSeries" else "movie" }
            ?.filter { accepted(it.path("l").asText(""), title, it.path("y").asInt(0).takeIf { y -> y > 0 }, year) }
            ?.mapNotNull { it.path("i").path("imageUrl").asText("").ifBlank { null } }
            ?.firstOrNull()
        return parse(get("https://v2.sg.media-imdb.com/suggestion/$first/${enc(title)}.json"))
            ?: parse(get("https://v3.sg.media-imdb.com/suggestion/$first/${enc(title)}.json"))
    }
    private fun tmdb(title: String, year: Int?, series: Boolean, key: String, lang: String): Pair<String?, String?>? {
        val kind = if (series) "tv" else "movie"; val root = get("https://api.themoviedb.org/3/search/$kind?api_key=${enc(key)}&query=${enc(title)}&language=$lang") ?: return null
        return root.get("results")?.elements()?.asSequence()?.mapNotNull { item ->
            val name = item.path("title").asText(item.path("name").asText("")); val y = item.path("release_date").asText(item.path("first_air_date").asText("")).take(4).toIntOrNull()
            if (!accepted(name, title, y, year)) null else item.path("poster_path").asText("").ifBlank { null }?.let { p -> "https://image.tmdb.org/t/p/w500$p" to item.path("overview").asText("").ifBlank { null } }
        }?.firstOrNull()
    }
    private fun wikipedia(title: String, lang: String, trust: Boolean = false): Pair<String?, String?>? {
        val root = get("https://$lang.wikipedia.org/api/rest_v1/page/summary/${enc(title)}") ?: return null
        if (lang == "en" && !trust && !accepted(root.path("title").asText(""), title, null, null)) return null
        val p = root.path("originalimage").path("source").asText("").ifBlank { root.path("thumbnail").path("source").asText("") }.ifBlank { null }
        return p to root.path("extract").asText("").ifBlank { null }
    }
    private fun wikipediaSearch(title: String): Pair<String?, String?>? {
        val root = get("https://en.wikipedia.org/w/rest.php/v1/search/title?q=${enc(title)}&limit=3") ?: return null
        val key = root.path("pages").elements().asSequence()
            .mapNotNull { it.path("key").asText("").ifBlank { null } }
            .firstOrNull() ?: return null
        return wikipedia(key, "en", trust = true)
    }
    private fun wikipediaAr(title: String): Pair<String?, String?>? {
        val ll = get("https://en.wikipedia.org/w/api.php?action=query&titles=${enc(title)}&prop=langlinks&lllang=ar&format=json&redirects=1") ?: return null
        val arTitle = ll.path("query").path("pages").elements().asSequence().mapNotNull { it.path("langlinks").firstOrNull()?.path("*")?.asText("") }.firstOrNull() ?: return null
        return wikipedia(arTitle, "ar")
    }
    private fun accepted(candidate: String, requested: String, cy: Int?, ry: Int?): Boolean {
        val l = TitleParser.normalized(candidate); val r = TitleParser.normalized(requested); if (l.isBlank() || r.isBlank()) return false
        val a = l.split(" ").filter { it.isNotBlank() }.toSet(); val b = r.split(" ").filter { it.isNotBlank() }.toSet(); val jac = if (a.isEmpty() && b.isEmpty()) 1.0 else a.intersect(b).size.toDouble() / a.union(b).size.coerceAtLeast(1); val lev = 1.0 - levenshtein(l, r).toDouble() / max(l.length, r.length).coerceAtLeast(1)
        return max(jac, lev) >= 0.6 && (ry == null || cy == null || abs(cy - ry) <= 1)
    }
    private fun levenshtein(a: String, b: String): Int { var p = IntArray(b.length + 1) { it }; for (i in a.indices) { val c = IntArray(b.length + 1); c[0] = i + 1; for (j in b.indices) c[j + 1] = minOf(c[j] + 1, p[j + 1] + 1, p[j] + if (a[i] == b[j]) 0 else 1); p = c }; return p[b.length] }
    private fun get(url: String): JsonNode? {
        repeat(2) { attempt ->
            val raw = runCatching { client.newCall(Request.Builder().url(url).header("User-Agent", TeleboxProvider.BROWSER_UA).build()).execute().use { if (it.isSuccessful) it.body?.string() else null } }.getOrNull()
            if (raw != null) return runCatching { mapper.readTree(raw) }.getOrNull()
            if (attempt == 0) Thread.sleep(300)
        }
        return null
    }
    private fun enc(v: String) = URLEncoder.encode(v, Charsets.UTF_8.name())
}

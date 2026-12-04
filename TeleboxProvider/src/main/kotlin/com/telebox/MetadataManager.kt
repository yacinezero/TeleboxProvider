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
    private const val NEG_NOMATCH = 6L * 3600 * 1000
    private const val NEG_ERROR = 60L * 1000
    private val mapper = jacksonObjectMapper()
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()
    private val sem = Semaphore(10)
    private data class Entry(val exp: Long, val poster: String?, val plot: String?)
    private data class Fetch(val poster: String?, val plot: String?, val hadError: Boolean)
    private val mem = ConcurrentHashMap<String, Entry>()
    @Volatile private var disk: File? = null

    fun attach(ctx: Context) {
        disk = File(ctx.cacheDir, "telebox-meta.json")
        runCatching {
            if (!disk!!.exists()) return@runCatching
            mapper.readTree(disk!!.readText()).fields().forEach { (k, v) ->
                val entry = Entry(
                    v.path("exp").asLong(),
                    v.path("p").asText("").ifBlank { null },
                    v.path("s").asText("").ifBlank { null }
                )
                if (entry.poster != null || entry.plot != null) {
                    mem[k] = entry
                    if (!k.startsWith("v713:")) mem["v713:$k"] = entry
                }
            }
        }
    }

    private fun save() = runCatching {
        val root = mapper.createObjectNode()
        mem.forEach { (k, v) ->
            root.putObject(k).put("exp", v.exp).put("p", v.poster ?: "").put("s", v.plot ?: "")
        }
        disk?.parentFile?.mkdirs()
        disk?.writeText(mapper.writeValueAsString(root))
    }

    private fun key(title: String, year: Int?, series: Boolean) =
        "v713:${TitleParser.normalized(title)}:${year ?: 0}:${if (series) "s" else "m"}"

    fun cachedPoster(title: String, isSeries: Boolean): String? {
        val p = TitleParser.clean(title, isFolder = true)
        return mem[key(p.title, p.year, isSeries)]
            ?.takeIf { it.exp > System.currentTimeMillis() }?.poster
    }

    suspend fun cachedPoster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? {
        val p = TitleParser.clean(title, isFolder = true)
        return mem[key(p.title, year ?: p.year, isSeries)]
            ?.takeIf { it.exp > System.currentTimeMillis() }?.poster
    }

    suspend fun poster(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? =
        entry(title, year, isSeries, tmdbKey, requirePoster = true).poster

    suspend fun posterAndCache(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? =
        poster(title, year, isSeries, tmdbKey)

    suspend fun plot(title: String, year: Int?, isSeries: Boolean, tmdbKey: String = ""): String? =
        entry(title, year, isSeries, tmdbKey, requirePlot = true).plot

    private suspend fun entry(
        title: String,
        year: Int?,
        isSeries: Boolean,
        tmdbKey: String,
        requirePoster: Boolean = false,
        requirePlot: Boolean = false
    ): Entry {
        val p = TitleParser.clean(title, isFolder = true)
        val y = year ?: p.year
        val cacheKey = key(p.title, y, isSeries)
        val now = System.currentTimeMillis()
        mem[cacheKey]?.takeIf { it.exp > now }?.let { cached ->
            val posterReady = !requirePoster || cached.poster != null
            val plotReady = !requirePlot || cached.plot != null
            if (posterReady && plotReady) return cached
        }
        val fetched = sem.withPermit { fetch(p.title, y, isSeries, tmdbKey) }
        val previous = mem[cacheKey]
        val merged = Entry(
            now,
            fetched.poster ?: previous?.poster,
            fetched.plot ?: previous?.plot
        )
        val ttl = if (merged.poster != null || merged.plot != null) POS
        else if (fetched.hadError) NEG_ERROR else NEG_NOMATCH
        return merged.copy(exp = now + ttl).also {
            mem[cacheKey] = it
            save()
        }
    }

    private fun fetch(title: String, year: Int?, isSeries: Boolean, tmdbKey: String): Fetch {
        var poster: String? = null
        var plot: String? = null
        var responded = 0
        var errors = 0
        fun <T> use(result: List<T>?): List<T> {
            if (result == null) errors++ else responded++
            return result ?: emptyList()
        }

        if (isSeries) use(tvMaze(title, year)).firstOrNull()?.let {
            poster = it.first
            plot = it.second
        }
        if (poster == null) use(imdb(title, year, isSeries)).firstOrNull()?.let { poster = it }
        if (poster == null || plot == null) use(wikipediaSearch(title, year)).firstOrNull()?.let {
            if (poster == null) poster = it.first
            if (plot == null) plot = it.second
        }
        if (poster == null || plot == null) use(wikipedia(title, "en", false)).firstOrNull()?.let {
            if (poster == null) poster = it.first
            if (plot == null) plot = it.second
        }
        if (tmdbKey.isNotBlank()) use(tmdb(title, year, isSeries, tmdbKey, "ar")).firstOrNull()?.let {
            if (poster == null) poster = it.first
            if (plot == null) plot = it.second
        }
        use(arSearch(title)).firstOrNull()?.let { if (it.second != null) plot = it.second }
        use(wikipediaAr(title)).firstOrNull()?.let { if (it.second != null) plot = it.second }
        if (plot == null) use(wikipedia(title, "en", true)).firstOrNull()?.let { plot = it.second }
        return Fetch(poster, plot, errors > 0 && responded == 0)
    }

    private fun tvMaze(title: String, year: Int?): List<Pair<String?, String?>>? {
        val root = get("https://api.tvmaze.com/search/shows?q=${enc(title)}") ?: return null
        if (!root.isArray) return emptyList()
        return root.elements().asSequence().mapNotNull { item ->
            val show = item.path("show")
            val name = show.path("name").asText("")
            val premiered = show.path("premiered").asText("").take(4).toIntOrNull()
            if (!accepted(name, title, premiered, year)) null else
                show.path("image").path("original").asText("").ifBlank { null } to
                    show.path("summary").asText("").replace(Regex("<[^>]*>"), "").ifBlank { null }
        }.toList()
    }

    private fun imdb(title: String, year: Int?, series: Boolean): List<String>? {
        val first = title.firstOrNull()?.lowercaseChar() ?: return emptyList()
        val root = get("https://v2.sg.media-imdb.com/suggestion/$first/${enc(title)}.json")
            ?: get("https://v3.sg.media-imdb.com/suggestion/$first/${enc(title)}.json")
            ?: return null
        return root.path("d").elements().asSequence()
            .filter { it.path("qid").asText("") == if (series) "tvSeries" else "movie" }
            .filter { accepted(it.path("l").asText(""), title, it.path("y").asInt(0).takeIf { y -> y > 0 }, year) }
            .mapNotNull { it.path("i").path("imageUrl").asText("").ifBlank { null } }
            .map { it.replace("_V1_.jpg", "_V1_QL75_UX500_.jpg") }
            .toList()
    }

    private fun tmdb(title: String, year: Int?, series: Boolean, key: String, lang: String): List<Pair<String?, String?>>? {
        val kind = if (series) "tv" else "movie"
        val root = get("https://api.themoviedb.org/3/search/$kind?api_key=${enc(key)}&query=${enc(title)}&language=$lang") ?: return null
        return root.path("results").elements().asSequence().mapNotNull { item ->
            val name = item.path("title").asText(item.path("name").asText(""))
            val premiered = item.path("release_date").asText(item.path("first_air_date").asText("")).take(4).toIntOrNull()
            if (!accepted(name, title, premiered, year)) null else
                item.path("poster_path").asText("").ifBlank { null }?.let { p ->
                    "https://image.tmdb.org/t/p/w500$p" to item.path("overview").asText("").ifBlank { null }
                }
        }.toList()
    }

    private fun wikipedia(title: String, lang: String, trust: Boolean): List<Pair<String?, String?>>? {
        val root = get("https://$lang.wikipedia.org/api/rest_v1/page/summary/${enc(title)}") ?: return null
        val name = root.path("title").asText("")
        if (lang == "en" && !trust && !accepted(name, title, null, null)) return emptyList()
        val poster = root.path("originalimage").path("source").asText("").ifBlank {
            root.path("thumbnail").path("source").asText("").ifBlank { null }
        }
        val summary = root.path("extract").asText("").ifBlank { null }
        return if (poster == null && summary == null) emptyList() else listOf(poster to summary)
    }

    private fun wikipediaSearch(title: String, year: Int?): List<Pair<String?, String?>>? {
        val query = if (year != null) "$title $year film" else title
        val root = get("https://en.wikipedia.org/w/rest.php/v1/search/title?q=${enc(query)}&limit=3") ?: return null
        val pageKey = root.path("pages").elements().asSequence()
            .mapNotNull { it.path("key").asText("").ifBlank { null } }.firstOrNull()
            ?: return emptyList()
        return wikipedia(pageKey, "en", true) ?: emptyList()
    }

    private fun arSearch(title: String): List<Pair<String?, String?>>? {
        val root = get("https://ar.wikipedia.org/w/rest.php/v1/search/title?q=${enc(title)}&limit=3") ?: return null
        val pageKey = root.path("pages").elements().asSequence()
            .mapNotNull { it.path("key").asText("").ifBlank { null } }.firstOrNull()
            ?: return emptyList()
        return wikipedia(pageKey, "ar", true) ?: emptyList()
    }

    private fun wikipediaAr(title: String): List<Pair<String?, String?>>? {
        val root = get("https://en.wikipedia.org/w/api.php?action=query&titles=${enc(title)}&prop=langlinks&lllang=ar&format=json&redirects=1") ?: return null
        val arTitle = root.path("query").path("pages").elements().asSequence()
            .mapNotNull { it.path("langlinks").firstOrNull()?.path("*")?.asText("") }
            .firstOrNull() ?: return emptyList()
        return wikipedia(arTitle, "ar", true) ?: emptyList()
    }

    private fun accepted(candidate: String, requested: String, candidateYear: Int?, requestedYear: Int?): Boolean {
        val left = TitleParser.normalized(candidate)
        val right = TitleParser.normalized(requested)
        if (left.isBlank() || right.isBlank()) return false
        val a = left.split(" ").filter { it.isNotBlank() }.toSet()
        val b = right.split(" ").filter { it.isNotBlank() }.toSet()
        val jac = if (a.isEmpty() && b.isEmpty()) 1.0 else a.intersect(b).size.toDouble() / a.union(b).size.coerceAtLeast(1)
        val lev = 1.0 - levenshtein(left, right).toDouble() / max(left.length, right.length).coerceAtLeast(1)
        if (max(jac, lev) < 0.6) return false
        return requestedYear == null || candidateYear == null || abs(candidateYear - requestedYear) <= 1
    }

    private fun levenshtein(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            d[i][j] = min(
                min(d[i - 1][j] + 1, d[i][j - 1] + 1),
                d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
            )
        }
        return d[a.length][b.length]
    }

    private fun get(url: String): JsonNode? {
        repeat(2) { attempt ->
            val raw = runCatching {
                client.newCall(Request.Builder().url(url)
                    .header("User-Agent", TeleboxProvider.BROWSER_UA).build())
                    .execute().use { if (it.isSuccessful) it.body?.string() else null }
            }.getOrNull()
            if (raw != null) return runCatching { mapper.readTree(raw) }.getOrNull()
            if (attempt == 0) Thread.sleep(250)
        }
        return null
    }

    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())
}

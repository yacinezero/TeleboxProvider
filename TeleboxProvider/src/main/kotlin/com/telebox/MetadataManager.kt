package com.telebox

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object MetadataManager {
    data class Resolved(
        val poster: String?,
        val plot: String?,
        val lang: String?,
        val hadError: Boolean,
        val noMatch: Boolean,
        val posterCandidates: List<String> = poster?.let { listOf(it) } ?: emptyList()
    )

    private val mapper = jacksonObjectMapper()
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .addInterceptor(NetLog())
        .build()

    suspend fun poster(title: String, year: Int?, series: Boolean, tmdbKey: String): String? =
        PosterWorker.request(title, year, series, tmdbKey).await().poster

    suspend fun plot(title: String, year: Int?, series: Boolean, tmdbKey: String): String? =
        PosterWorker.request(title, year, series, tmdbKey).await().plot

    suspend fun posterAndCache(title: String, year: Int?, series: Boolean, tmdbKey: String): String? =
        PosterWorker.request(title, year, series, tmdbKey).await().poster

    fun cachedPoster(title: String, year: Int?, series: Boolean, tmdbKey: String): String? =
        PosterStore.getPoster(PosterStore.key(title, year, series))

    suspend fun resolve(title: String, year: Int?, series: Boolean, tmdbKey: String): Resolved {
        val parsed = TitleParser.clean(title, isFolder = true)
        val effectiveYear = year ?: parsed.year
        val (latin, arabic) = splitBilingual(parsed.title)
        val latinTitle = latin ?: parsed.title
        val arabicTitle = arabic ?: latinTitle
        val canonical = canonical(latinTitle, effectiveYear, series)
        val queryTitle = canonical.first
        val queryYear = canonical.second
        val sources = mutableListOf<String>()
        val candidates = mutableListOf<String>()
        Trace.d("resolve", "title=$title latin=$latinTitle arabic=$arabicTitle canonical=$queryTitle year=$queryYear series=$series")
        var poster: String? = null
        var plotEn: String? = null
        var plotAr: String? = null
        var responded = 0
        var errors = 0

        fun <T> use(source: String, result: List<T>?): List<T> {
            if (result == null) {
                errors++
                PosterStore.record(source, false)
                sources += "$source:error"
            } else {
                responded++
                PosterStore.record(source, true)
                sources += "$source:${if (result.isEmpty()) "empty" else "ok"}"
            }
            return result ?: emptyList()
        }

        if (series) use("tvmaze", tvMaze(queryTitle, queryYear)).firstOrNull()?.let {
            it.first?.let { value -> candidates += value }
            poster = it.first
            plotEn = it.second
        }
        if (poster == null) use("imdb", imdb(queryTitle, queryYear, series)).firstOrNull()?.let {
            candidates += it
            poster = it
        }
        if (poster == null || plotEn == null) use("wikisearch", wikiSearch(queryTitle, queryYear, series)).firstOrNull()?.let {
            it.first?.let { value -> candidates += value }
            if (poster == null) poster = it.first
            if (plotEn == null) plotEn = it.second
        }
        if (poster == null || plotEn == null) use("wiki", wiki(queryTitle, "en", false)).firstOrNull()?.let {
            it.first?.let { value -> candidates += value }
            if (poster == null) poster = it.first
            if (plotEn == null) plotEn = it.second
        }
        // Home folders do not always carry a reliable category. Try the TV catalogue
        // as a fallback instead of forcing every unknown folder through movie matching.
        if (!series && (poster == null || plotEn == null)) {
            use("tvmaze-fallback", tvMaze(queryTitle, queryYear)).firstOrNull()?.let {
                it.first?.let { value -> candidates += value }
                if (poster == null) poster = it.first
                if (plotEn == null) plotEn = it.second
            }
        }
        if (tmdbKey.isNotBlank() && (poster == null || plotEn == null)) use("tmdb", tmdb(queryTitle, queryYear, series, tmdbKey, "en")).firstOrNull()?.let {
            it.first?.let { value -> candidates += value }
            if (poster == null) poster = it.first
            if (plotEn == null) plotEn = it.second
        }
        if (tmdbKey.isNotBlank() && poster == null) {
            use("tmdb-opposite", tmdb(queryTitle, queryYear, !series, tmdbKey, "en")).firstOrNull()?.let {
                it.first?.let { value -> candidates += value }
                poster = it.first
                if (plotEn == null) plotEn = it.second
            }
        }

        // Arabic description is deliberately independent of plotEn.
        if (tmdbKey.isNotBlank()) use("tmdb-ar", tmdb(arabicTitle, queryYear, series, tmdbKey, "ar")).firstOrNull()?.let {
            it.first?.let { value -> candidates += value }
            if (it.second != null) plotAr = it.second
        }
        if (plotAr == null) use("wiki-ar-link", wikiArViaLanglinks(queryTitle, queryYear, series)).firstOrNull()?.let {
            it.first?.let { value -> candidates += value }
            if (it.second != null) plotAr = it.second
        }
        if (plotAr == null) use("wiki-ar-search", wikiArSearch(arabicTitle, queryYear, series)).firstOrNull()?.let {
            it.first?.let { value -> candidates += value }
            if (it.second != null) plotAr = it.second
        }
        if (plotAr == null && plotEn != null) plotAr = machineTranslate(plotEn)

        val plot = plotAr ?: plotEn
        val lang = if (plotAr != null) "ar" else if (plotEn != null) "en" else null
        val selectedPoster = poster
        Trace.decision(title, emptyList(), parsed.title, queryTitle, sources, candidates, PosterHosts.host(selectedPoster), lang)
        return Resolved(
            selectedPoster,
            plot,
            lang,
            errors > 0 && responded == 0,
            responded > 0 && selectedPoster == null && plot == null,
            candidates.distinct()
        )
    }

    private fun splitBilingual(name: String): Pair<String?, String?> {
        val parts = name.split(Regex("\\s[-–—]\\s")).map { it.trim() }.filter { it.isNotBlank() }
        val ar = parts.firstOrNull { Regex("[\\u0600-\\u06FF]").containsMatchIn(it) }
        val lat = parts.firstOrNull { !Regex("[\\u0600-\\u06FF]").containsMatchIn(it) }
        return lat to ar
    }

    private fun canonical(title: String, year: Int?, series: Boolean): Pair<String, Int?> {
        if (!PosterStore.allow("imdb-canonical")) return title to year
        val first = title.firstOrNull()?.lowercaseChar() ?: return title to year
        val root = get("https://v2.sg.media-imdb.com/suggestion/$first/${enc(title)}.json")
            ?: return title to year
        val hit = root.path("d").elements().asSequence().firstOrNull {
            it.path("qid").asText("") == (if (series) "tvSeries" else "movie") &&
                accepted(it.path("l").asText(""), title, it.path("y").asInt(0).takeIf { v -> v > 0 }, year)
        } ?: return title to year
        val result = hit.path("l").asText("").ifBlank { title } to
            (hit.path("y").asInt(0).takeIf { it > 0 } ?: year)
        PosterStore.record("imdb-canonical", true)
        return result
    }

    private fun tvMaze(title: String, year: Int?): List<Pair<String?, String?>>? {
        if (!PosterStore.allow("tvmaze")) return emptyList()
        val root = get("https://api.tvmaze.com/search/shows?q=${enc(title)}") ?: return null
        if (!root.isArray) return emptyList()
        return root.elements().asSequence().mapNotNull { item ->
            val show = item.path("show")
            val name = show.path("name").asText("")
            val candidateYear = show.path("premiered").asText("").take(4).toIntOrNull()
            if (!accepted(name, title, candidateYear, year)) null else
                show.path("image").path("original").asText("").ifBlank { null } to
                    show.path("summary").asText("").replace(Regex("<[^>]*>"), "").ifBlank { null }
        }.toList()
    }

    private fun imdb(title: String, year: Int?, series: Boolean): List<String>? {
        if (!PosterStore.allow("imdb")) return emptyList()
        val first = title.firstOrNull()?.lowercaseChar() ?: return emptyList()
        val root = get("https://v2.sg.media-imdb.com/suggestion/$first/${enc(title)}.json")
            ?: get("https://v3.sg.media-imdb.com/suggestion/$first/${enc(title)}.json")
            ?: return null
        return root.path("d").elements().asSequence()
            .filter { it.path("qid").asText("") == if (series) "tvSeries" else "movie" }
            .filter { accepted(it.path("l").asText(""), title, it.path("y").asInt(0).takeIf { v -> v > 0 }, year) }
            .mapNotNull { it.path("i").path("imageUrl").asText("").ifBlank { null } }
            .map { it.replace("_V1_.jpg", "_V1_QL75_UX500_.jpg") }
            .toList()
    }

    private fun tmdb(title: String, year: Int?, series: Boolean, key: String, lang: String): List<Pair<String?, String?>>? {
        if (!PosterStore.allow("tmdb")) return emptyList()
        val kind = if (series) "tv" else "movie"
        val root = get("https://api.themoviedb.org/3/search/$kind?api_key=${enc(key)}&query=${enc(title)}&language=$lang") ?: return null
        return root.path("results").elements().asSequence().mapNotNull { item ->
            val name = item.path("title").asText(item.path("name").asText(""))
            val candidateYear = item.path("release_date").asText(item.path("first_air_date").asText("")).take(4).toIntOrNull()
            if (!accepted(name, title, candidateYear, year)) null else
                item.path("poster_path").asText("").ifBlank { null }?.let { posterPath ->
                    "https://image.tmdb.org/t/p/w500$posterPath" to item.path("overview").asText("").ifBlank { null }
                }
        }.toList()
    }

    private fun wiki(title: String, lang: String, trust: Boolean): List<Pair<String?, String?>>? {
        if (!PosterStore.allow("wiki-$lang")) return emptyList()
        val root = get("https://$lang.wikipedia.org/api/rest_v1/page/summary/${enc(title)}") ?: return null
        val name = root.path("title").asText("")
        if (lang == "en" && !trust && !accepted(name, title, null, null)) return emptyList()
        val poster = root.path("originalimage").path("source").asText("").ifBlank {
            root.path("thumbnail").path("source").asText("").ifBlank { null }
        }
        val plot = root.path("extract").asText("").ifBlank { null }
        return if (poster == null && plot == null) emptyList() else listOf(poster to plot)
    }

    private fun wikiSearch(title: String, year: Int?, series: Boolean): List<Pair<String?, String?>>? {
        if (!PosterStore.allow("wikisearch")) return emptyList()
        val kind = if (series) "TV series" else "film"
        val query = "$title $kind${year?.let { " $it" }.orEmpty()}"
        val rest = get("https://en.wikipedia.org/w/rest.php/v1/search/title?q=${enc(query)}&limit=3")
        val restKey = rest?.path("pages")?.elements()?.asSequence()
            ?.mapNotNull { it.path("key").asText("").ifBlank { null } }?.firstOrNull()
        val api = if (restKey == null) get("https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch=${enc(query)}&srlimit=3&format=json") else null
        val key = restKey ?: api?.path("query")?.path("search")?.elements()?.asSequence()
            ?.mapNotNull { it.path("title").asText("").ifBlank { null } }?.firstOrNull()
            ?: return emptyList()
        return wiki(key, "en", true) ?: emptyList()
    }

    private fun wikiArViaLanglinks(title: String, year: Int?, series: Boolean): List<Pair<String?, String?>>? {
        if (!PosterStore.allow("wiki-ar-link")) return emptyList()
        val root = get("https://en.wikipedia.org/w/api.php?action=query&titles=${enc(title)}&prop=langlinks&lllang=ar&format=json&redirects=1") ?: return null
        val arabicTitle = root.path("query").path("pages").elements().asSequence()
            .mapNotNull { it.path("langlinks").firstOrNull()?.path("*")?.asText("") }.firstOrNull()
            ?: return emptyList()
        return wiki(arabicTitle, "ar", true) ?: emptyList()
    }

    private fun wikiArSearch(title: String, year: Int?, series: Boolean): List<Pair<String?, String?>>? {
        if (!PosterStore.allow("wiki-ar-search")) return emptyList()
        val kind = if (series) "مسلسل" else "فيلم"
        val query = "$title $kind${year?.let { " $it" }.orEmpty()}"
        val rest = get("https://ar.wikipedia.org/w/rest.php/v1/search/title?q=${enc(query)}&limit=3")
        val restKey = rest?.path("pages")?.elements()?.asSequence()
            ?.mapNotNull { it.path("key").asText("").ifBlank { null } }?.firstOrNull()
        val api = if (restKey == null) get("https://ar.wikipedia.org/w/api.php?action=query&list=search&srsearch=${enc(query)}&srlimit=3&format=json") else null
        val key = restKey ?: api?.path("query")?.path("search")?.elements()?.asSequence()
            ?.mapNotNull { it.path("title").asText("").ifBlank { null } }?.firstOrNull()
            ?: return emptyList()
        return wiki(key, "ar", true) ?: emptyList()
    }

    private fun machineTranslate(text: String): String? {
        if (!PosterStore.allow("mt")) return null
        val root = get("https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=ar&dt=t&q=${enc(text.take(1200))}")
            ?: run { PosterStore.record("mt", false); return null }
        PosterStore.record("mt", true)
        return root.path(0).elements().asSequence().mapNotNull { it.path(0).asText("").ifBlank { null } }
            .joinToString("").ifBlank { null }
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
            d[i][j] = min(min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        }
        return d[a.length][b.length]
    }

    private fun get(url: String): JsonNode? {
        repeat(2) { attempt ->
            val raw = runCatching {
                client.newCall(Request.Builder().url(url).header("User-Agent", TeleboxProvider.BROWSER_UA).build())
                    .execute().use { if (it.isSuccessful) it.body?.string() else null }
            }.getOrNull()
            if (raw != null) return runCatching { mapper.readTree(raw) }.getOrNull()
            if (attempt == 0) Thread.sleep(250L)
        }
        return null
    }

    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())
}

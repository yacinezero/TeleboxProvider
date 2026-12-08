package com.telebox

import android.content.Context
import android.net.Uri
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.io.File

/**
 * Linkbox public-share provider.
 *
 * Paste a public Linkbox share URL into CloudStream search. The provider calls
 * share_out_list and uses data.list[].url as the direct media URL. This is the
 * only download flow currently verified from an independent client.
 */
class TeleboxProvider : MainAPI() {
    override var mainUrl = "https://www.linkbox.to"
    override var name = "Telebox / Linkbox"
    override var lang = "all"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Others)
    override val hasMainPage = true
    override val hasQuickSearch = true
    private var dynamicRows: List<MainPageData>? = null
    override val mainPage: List<MainPageData>
        get() = dynamicRows ?: listOf(
            mainPage("telebox:category:all", "Linkbox files", true),
            mainPage("telebox:category:movies", "أفلام", true),
            mainPage("telebox:category:series", "مسلسلات أجنبية", true),
            mainPage("telebox:category:anime", "أنمي", true)
        )

    private val mapper = jacksonObjectMapper()
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .addInterceptor(NetLog())
        .build()
    private val folderSemaphore = Semaphore(6)
    private val homeDiscoveryMutex = Mutex()
    private val accountListMutexes = ConcurrentHashMap<String, Mutex>()
    private val posterWarmupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val posterScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val posterJobs = ConcurrentHashMap<String, Deferred<String?>>()

    private data class CachedList(val expiresAt: Long, val items: List<JsonNode>)
    private val accountListCache = ConcurrentHashMap<String, CachedList>()
    private val homeDiscoveryCache = ConcurrentHashMap<String, CachedList>()
    private val publicHomeCache = ConcurrentHashMap<String, CachedList>()
    private val homeCategoryCache = ConcurrentHashMap<String, String>()
    private val homeChainCache = ConcurrentHashMap<String, String>()

    private val savedShareUrl: String
        get() = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(TeleboxPlugin.KEY_SHARE_URL, "")?.trim().orEmpty()

    private val savedToken: String
        get() = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(TeleboxPlugin.KEY_TOKEN, "")?.trim().orEmpty()

    private val savedEmail: String
        get() = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(TeleboxPlugin.KEY_EMAIL, "").orEmpty().trim()

    private val hasPrivateLogin: Boolean
        get() = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
            ?.let { it.getString(TeleboxPlugin.KEY_EMAIL, "").orEmpty().isNotBlank() &&
                it.getString(TeleboxPlugin.KEY_PASSWORD, "").orEmpty().isNotBlank() } == true

    private val postersEnabled: Boolean
        get() = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
            ?.getBoolean(TeleboxPlugin.KEY_POSTERS_ENABLED, true) != false

    private val tmdbKey: String
        get() = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(TeleboxPlugin.KEY_TMDB_KEY, "").orEmpty().trim()

    private fun rootPid(): String = appContext
        ?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
        ?.getString(TeleboxPlugin.KEY_FOLDER_ID, "0").orEmpty()

    private suspend fun posterFor(node: JsonNode, isSeries: Boolean = true): String? {
        if (!postersEnabled) return null
        return MetadataManager.posterAndCache(displayName(node), TitleParser.clean(displayName(node)).year, isSeries, tmdbKey)
    }

    private fun randomRowsEnabled(): Boolean = appContext
        ?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
        ?.getBoolean(TeleboxPlugin.KEY_RANDOM_ROWS, true) == true

    private fun categoryMatches(node: JsonNode, category: String): Boolean {
        if (category == "all") return true
        val text = displayName(node).lowercase()
        return when (category) {
            "movies" -> listOf("movie", "film", "افلام", "أفلام", "فيلم").any(text::contains)
            "series" -> listOf("series", "مسلسل", "مسلسلات", "show").any(text::contains)
            "anime" -> listOf("anime", "انمي", "أنمي").any(text::contains)
            "cartoon" -> listOf("cartoon", "كرتون", "رسوم").any(text::contains)
            else -> true
        }
    }

    private fun categoryFromName(node: JsonNode): String? {
        val text = displayName(node).lowercase()
        return when {
            listOf("anime", "animation", "انمي", "أنمي").any(text::contains) -> "anime"
            listOf("cartoon", "cartoons", "رسوم", "كرتون").any(text::contains) -> "cartoon"
            listOf("series", "مسلسل", "مسلسلات", "show").any(text::contains) -> "series"
            listOf("movie", "film", "افلام", "أفلام", "فيلم").any(text::contains) -> "movies"
            else -> null
        }
    }

    private fun homeNodeKey(node: JsonNode): String = "${node.path("id").asText()}:${itemId(node)}"

    private fun isGenericContainer(node: JsonNode): Boolean {
        if (!isDirectory(node)) return false
        val title = displayName(node).trim().lowercase()
        return title in setOf(
            "anime", "animation", "cartoon", "cartoons", "movies", "movie", "films", "film",
            "series", "tv series", "tv", "shows", "foreign", "international", "content",
            "أنمي", "انمي", "رسوم", "كرتون", "أفلام", "افلام", "فيلم", "مسلسلات", "مسلسل",
            "أجنبي", "اجنبي", "محتوى", "مجلد", "folder", "كرتون", "رسوم"
        ) || title.matches(Regex("^(?:ب?[- ]*)?(?:افلام|أفلام|فيلم|مسلسلات|مسلسل|انمي|أنمي|anime|series|movies|films|cartoon|كرتون|رسوم)(?:[- ].*)?$"))
    }

    private fun isStructuralFolder(node: JsonNode): Boolean {
        val title = displayName(node).trim()
        return TitleParser.parseSeason(title) != null || TitleParser.parsePart(title) != null || Regex("^\\d{1,2}$").matches(title)
    }

    private fun isCategoryContainer(node: JsonNode): Boolean =
        isGenericContainer(node) || categoryFromName(node) != null

    private suspend fun isWorkFolder(node: JsonNode, depth: Int = 0): Boolean {
        if (!isDirectory(node) || depth > 2) return false
        val children = accountList(node.path("id").asText())
        if (children.any(::isVideoFile)) return true
        return children.filter { isDirectory(it) && !isStructuralFolder(it) }
            .any { runCatching { isWorkFolder(it, depth + 1) }.getOrDefault(false) }
    }

    private suspend fun discoverWorkFolders(nodes: List<JsonNode>): List<JsonNode> = coroutineScope {
        nodes.map { node ->
            async {
                folderSemaphore.withPermit {
                    val found = runCatching { isWorkFolder(node) }
                        .getOrDefault(false)
                    if (found) node else null
                }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun collectHomeNodes(
        pid: String,
        category: String,
        depth: Int = 0,
        insideCategoryContainer: Boolean = false,
        inheritedCategory: String? = null,
        folderPath: String = ""
    ): List<JsonNode> = coroutineScope {
        if (depth > 3) return@coroutineScope emptyList()
        val nodes = accountList(pid)
        val direct = if (category == "all" && !insideCategoryContainer) nodes.filter(::isVideoFile) else emptyList()
        // لا نفحص محتوى كل مجلد هنا؛ ذلك يحوّل الصفحة إلى N+1 طلبات ويؤخر ظهورها.
        // التحقق التفصيلي وقراءة المواسم والحلقات يتم عند فتح بطاقة العمل داخل load().
        val workFolders = nodes.filter {
            isDirectory(it) && !isGenericContainer(it) && !isStructuralFolder(it) &&
                insideCategoryContainer && (inheritedCategory == category || category == "all")
        }
        (direct + workFolders).forEach { node ->
            val workCategory = inheritedCategory ?: if (category == "all") null else category
            workCategory?.let { homeCategoryCache[homeNodeKey(node)] = it }
            if (folderPath.isNotBlank()) homeChainCache[homeNodeKey(node)] = folderPath
        }
        val containers = nodes.filter { isDirectory(it) && isCategoryContainer(it) }
        val nested = containers.map { container ->
            async {
                folderSemaphore.withPermit {
                    val rootCategory = categoryFromName(container)
                    val matchesCategory = category == "all" || rootCategory == category
                    val childCategory = categoryFromName(container) ?: inheritedCategory
                    if (matchesCategory) runCatching {
                        collectHomeNodes(
                            container.path("id").asText(), category, depth + 1, true, childCategory,
                            if (folderPath.isBlank()) displayName(container) else "$folderPath / ${displayName(container)}"
                        )
                    }.getOrDefault(emptyList()) else emptyList()
                }
            }
        }.awaitAll().flatten()
        (workFolders + direct + nested)
            .distinctBy { "${it.path("id").asText()}:${itemId(it)}" }
            .distinctBy { TitleParser.identity(displayName(it)) }
            .take(500)
    }

    private suspend fun homeNodesForRoot(pid: String): List<JsonNode> {
        val key = "home:$savedEmail:$pid"
        val now = System.currentTimeMillis()
        homeDiscoveryCache[key]?.takeIf { it.expiresAt > now }?.let { return it.items }
        return homeDiscoveryMutex.withLock {
            val refreshedNow = System.currentTimeMillis()
            homeDiscoveryCache[key]?.takeIf { it.expiresAt > refreshedNow }?.items
                ?: collectHomeNodes(pid, "all").also {
                    homeDiscoveryCache[key] = CachedList(refreshedNow + 60_000L, it)
                }
        }
    }

    private suspend fun homeNodesForCategory(pid: String, category: String): List<JsonNode> {
        val key = "home:$savedEmail:$pid:$category"
        val now = System.currentTimeMillis()
        homeDiscoveryCache[key]?.takeIf { it.expiresAt > now }?.let { return it.items }
        return homeDiscoveryMutex.withLock {
            val refreshedNow = System.currentTimeMillis()
            homeDiscoveryCache[key]?.takeIf { it.expiresAt > refreshedNow }?.items
                ?: collectHomeNodes(pid, category).also {
                    homeDiscoveryCache[key] = CachedList(refreshedNow + 60_000L, it)
                }
        }
    }

    private fun posterDeferred(title: String, year: Int?, series: Boolean): Deferred<String?> {
        val key = "${TitleParser.normalized(title)}:${year ?: 0}:${if (series) "s" else "m"}"
        return posterJobs.computeIfAbsent(key) {
            posterScope.async { MetadataManager.poster(title, year, series, tmdbKey) }.also { d -> d.invokeOnCompletion { posterJobs.remove(key) } }
        }
    }

    private suspend fun isSeriesNode(node: JsonNode, category: String, publicToken: String? = null): Boolean {
        if (category == "series" || category == "anime" || category == "cartoon") return true
        if (publicToken != null || !isDirectory(node)) return false
        val kids = runCatching { accountList(node.path("id").asText()) }.getOrDefault(emptyList())
        return kids.count { isVideoFile(it) } > 1
    }

    private suspend fun homeCards(nodes: List<JsonNode>, publicToken: String?, category: String, page: Int = 0): List<SearchResponse> = coroutineScope {
        val selected = nodes.filter { category == "all" || publicToken != null || homeCategoryCache[homeNodeKey(it)] == category }
        val ordered = (if (randomRowsEnabled()) selected.shuffled() else selected.sortedByDescending { nodeDate(it) }).drop(page.coerceAtLeast(0) * 48).take(48)
        ordered.map { node -> async {
            val title = cleanName(node)
            val series = category == "series" || category == "anime" || category == "cartoon" ||
                homeCategoryCache[homeNodeKey(node)] == "series"
            val year = TitleParser.clean(title, true).year
            val key = PosterStore.key(title, year, series)
            val started = System.currentTimeMillis()
            var rec = PosterStore.get(key)
            if (rec?.poster == null && postersEnabled) {
                rec = withTimeoutOrNull(2_500L) {
                    PosterWorker.request(title, year, series, tmdbKey).await()
                } ?: run {
                    PosterWorker.request(title, year, series, tmdbKey)
                    PosterStore.get(key)
                }
            }
            Trace.d("home", "key=$key series=$series storeHit=${rec != null} waitedMs=${System.currentTimeMillis() - started} posterNull=${rec?.poster == null}")
            val poster = if (postersEnabled) rec?.poster else null
            val url = publicToken?.let { nodeUrl(it, node) } ?: accountNodeUrl(node, homeChainCache[homeNodeKey(node)])
            newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster }
        } }.awaitAll()
    }

    private suspend fun warmVisibleHomePosters(
        nodes: List<JsonNode>,
        publicToken: String?,
        category: String,
        page: Int
    ) = coroutineScope {
        val selected = nodes.filter { category == "all" || publicToken != null || homeCategoryCache[homeNodeKey(it)] == category }
        val visible = (if (randomRowsEnabled()) selected.shuffled() else selected.sortedByDescending { nodeDate(it) })
            .drop(page.coerceAtLeast(0) * 48).take(12)
        visible.map { node ->
            async {
                val title = cleanName(node)
                val series = category == "series" || category == "anime" || category == "cartoon" ||
                    homeCategoryCache[homeNodeKey(node)] == "series"
                val year = TitleParser.clean(title, true).year
                if (postersEnabled) PosterWorker.request(title, year, series, tmdbKey).await()
            }
        }.awaitAll()
    }

    private fun nodeDate(node: JsonNode): Long {
        val names = listOf("utime", "updateTime", "updatedAt", "ctime", "createTime", "createdAt", "mtime")
        return names.asSequence().mapNotNull { key ->
            node.path(key).asText("").toLongOrNull() ?: node.path(key).asLong(0).takeIf { it > 0 }
        }.firstOrNull() ?: 0L
    }

    private fun seasonFromPath(path: String): Int? =
        path.split("/").asReversed().asSequence()
            .mapNotNull { TitleParser.parseSeason(it.trim()) ?: TitleParser.parsePart(it.trim()) }
            .firstOrNull()

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun shareParts(link: String): Pair<String, String> {
        val uri = Uri.parse(link.trim())
        val host = uri.host.orEmpty().lowercase()
        val segments = uri.pathSegments
        val tokenIndex = segments.indexOfLast { it.isNotBlank() }
        val shareToken = if (tokenIndex >= 0) segments[tokenIndex] else ""
        if (shareToken.isBlank() || !(host.contains("linkbox") || host == "lbx.zone")) {
            throw ErrorLoadingException("الصق رابط مشاركة Linkbox عام في خانة البحث")
        }
        return shareToken to (uri.getQueryParameter("pid") ?: "0")
    }

    private fun nodeUrl(token: String, node: JsonNode): String {
        val id = node.path("id").asLong(0)
        val itemId = itemId(node)
        return if (isDirectory(node)) {
            "$mainUrl/d/$token?pid=$id&tb=folder"
        } else {
            "$mainUrl/telebox-file?itemId=${encode(itemId)}&shareToken=${encode(token)}&name=${encode(displayName(node))}"
        }
    }

    private fun accountNodeUrl(node: JsonNode, chain: String? = null): String {
        val id = node.path("id").asLong(0)
        val item = itemId(node)
        return if (isDirectory(node)) {
            "$mainUrl/telebox-account/folder/$id?name=${encode(displayName(node))}" + (chain?.takeIf { it.isNotBlank() }?.let { "&chain=${encode(it)}" } ?: "")
        } else "$mainUrl/telebox-account/file/${encode(item)}?pid=${encode(node.path("pid").asText("0"))}&name=${encode(displayName(node))}"
    }

    private fun parseNodeUrl(url: String): Pair<String, String>? {
        val uri = Uri.parse(url)
        if (!(uri.host.orEmpty().contains("linkbox", true) || uri.host == "lbx.zone")) return null
        val token = uri.pathSegments.lastOrNull().orEmpty()
        val pid = uri.getQueryParameter("pid").orEmpty()
        if (token.isBlank() || pid.isBlank()) return null
        return token to pid
    }

    private fun fileItemId(url: String): String? {
        val uri = Uri.parse(url)
        if (uri.scheme == "telebox-file") return uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
        if (uri.host.orEmpty().contains("linkbox", true) && uri.pathSegments.firstOrNull() == "telebox-account" && uri.pathSegments.getOrNull(1) == "file") {
            return uri.pathSegments.getOrNull(2)?.takeIf { it.isNotBlank() }
        }
        if (uri.host.orEmpty().contains("linkbox", true) && uri.path == "/telebox-file") {
            return uri.getQueryParameter("itemId")?.takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun accountFilePid(url: String): String? {
        val uri = Uri.parse(url)
        if (uri.host.orEmpty().contains("linkbox", true) &&
            uri.pathSegments.firstOrNull() == "telebox-account" &&
            uri.pathSegments.getOrNull(1) == "file") {
            return uri.getQueryParameter("pid")?.takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun embeddedUrl(url: String): String? = Uri.parse(url).getQueryParameter("url")

    private fun itemId(node: JsonNode): String =
        listOf("item_id", "itemId", "item_rid", "itemRid", "rid")
            .asSequence()
            .map { node.path(it).asText("") }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()

    private fun isDirectory(node: JsonNode): Boolean {
        val type = node.path("type").asText("").lowercase()
        return type == "dir" || type == "sdir" || type == "folder" || type == "directory" || type == "1" ||
            (node.path("id").asText("").isNotBlank() && itemId(node).isBlank())
    }

    private fun accountFolderId(url: String): String? {
        val uri = Uri.parse(url)
        if (uri.scheme == "telebox-account" && uri.host == "folder") {
            return uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
        }
        if (uri.host.orEmpty().contains("linkbox", true) && uri.pathSegments.firstOrNull() == "telebox-account" && uri.pathSegments.getOrNull(1) == "folder") {
            return uri.pathSegments.getOrNull(2)?.takeIf { it.isNotBlank() }
        }
        if (uri.host.orEmpty().contains("linkbox", true) && uri.path == "/telebox-account") {
            return uri.getQueryParameter("pid")?.takeIf { it.isNotBlank() }
        }
        return null
    }

    private suspend fun fileDetail(itemId: String): String? {
        val context = appContext
        val tokenValue = if (context != null) {
            runCatching { LinkboxSession.webToken(context) }.getOrNull()
        } else null
        val token = (tokenValue ?: savedToken).takeIf { it.isNotBlank() }?.let { "&token=${encode(it)}" }.orEmpty()
        val url = "$mainUrl/api/file/detail?itemId=${encode(itemId)}&needUser=1&needTpInfo=1&platform=web&pf=web&lan=en$token"
        val request = Request.Builder().url(url).header("User-Agent", BROWSER_UA).build()
        val body = http.newCall(request).execute().use { response -> response.body?.string().orEmpty() }
        val root = mapper.readTree(body)
        val item = root.path("data").path("itemInfo")
        return directUrl(item) ?: directUrlDeep(item)
    }

    private suspend fun publicShareList(link: String): List<JsonNode> {
        val (shareToken, pid) = shareParts(link)
        return listByTokenPid(shareToken, pid)
    }

    private suspend fun publicHomeList(link: String): List<JsonNode> {
        val key = "public-home:$link"
        val now = System.currentTimeMillis()
        publicHomeCache[key]?.takeIf { it.expiresAt > now }?.let { return it.items }
        return homeDiscoveryMutex.withLock {
            val refreshedNow = System.currentTimeMillis()
            publicHomeCache[key]?.takeIf { it.expiresAt > refreshedNow }?.items
                ?: publicShareList(link).also {
                    publicHomeCache[key] = CachedList(refreshedNow + 60_000L, it)
                }
        }
    }

    private suspend fun collectPublicHomeNodes(
        token: String,
        pid: String,
        category: String,
        depth: Int = 0,
        insideCategory: Boolean = false,
        inheritedCategory: String? = null
    ): List<JsonNode> {
        if (depth > 4) return emptyList()
        val nodes = listByTokenPid(token, pid)
        val result = mutableListOf<JsonNode>()
        val currentCategory = inheritedCategory ?: nodes.firstOrNull { isCategoryContainer(it) }
            ?.let(::categoryFromName)
        nodes.filter { isVideoFile(it) && (category == "all" || currentCategory == category) }
            .forEach(result::add)
        nodes.filter { isDirectory(it) && !isStructuralFolder(it) && !isCategoryContainer(it) }
            .filter { category == "all" || insideCategory && currentCategory == category }
            .forEach(result::add)
        nodes.filter { isDirectory(it) }.forEach { child ->
            val childCategory = categoryFromName(child) ?: currentCategory
            if (category == "all" || childCategory == category || insideCategory && currentCategory == category) {
                result += collectPublicHomeNodes(
                    token, child.path("id").asText(), category, depth + 1,
                    insideCategory = insideCategory || childCategory != null,
                    inheritedCategory = childCategory
                )
            }
        }
        return result.distinctBy { "${it.path("id").asText()}:${itemId(it)}" }
            .distinctBy { TitleParser.identity(displayName(it)) }
            .take(500)
    }

    private suspend fun listByTokenPid(shareToken: String, pid: String): List<JsonNode> {
        val token = savedToken.takeIf { it.isNotBlank() }?.let { "&token=${encode(it)}" }.orEmpty()
        val url = "$mainUrl/api/file/share_out_list/?pageSize=50&shareToken=${encode(shareToken)}&pid=${encode(pid)}$token"
        val request = Request.Builder().url(url).header("User-Agent", "CloudStream-TeleboxProvider/1").build()
        val body = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ErrorLoadingException("Linkbox API HTTP ${response.code}")
            response.body?.string() ?: throw ErrorLoadingException("Linkbox API returned an empty response")
        }
        val root = mapper.readTree(body)
        if (!root.has("data")) throw ErrorLoadingException("رابط المشاركة غير صالح أو منتهي")
        return root.path("data").path("list").toList()
    }

    private suspend fun accountList(pid: String, forceRefresh: Boolean = false): List<JsonNode> {
        val key = "$savedEmail:$pid"
        val mutex = accountListMutexes.computeIfAbsent(key) { Mutex() }
        return mutex.withLock { accountListFresh(pid, forceRefresh) }
    }

    private fun shouldRefreshAccountList(pid: String): Boolean {
        val cached = accountListCache["$savedEmail:$pid"] ?: return true
        val fetchedAt = cached.expiresAt - 5 * 60 * 1000L
        return System.currentTimeMillis() - fetchedAt >= 60_000L
    }

    private fun listDiskFile(pid: String): File? = appContext?.let { context ->
        File(File(File(context.cacheDir, "telebox-lists"), savedEmail.hashCode().toString()), "$pid.json")
    }

    private suspend fun accountListFresh(pid: String, forceRefresh: Boolean = false): List<JsonNode> {
        val context = appContext ?: throw ErrorLoadingException("CloudStream Context غير متاح")
        val cacheKey = "$savedEmail:$pid"
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            accountListCache[cacheKey]?.takeIf { it.expiresAt > now }?.let { return it.items }
            val diskLines = runCatching { listDiskFile(pid)?.takeIf { it.exists() }?.readLines() }.getOrNull()
            val diskTime = diskLines?.firstOrNull()?.toLongOrNull() ?: 0L
            val diskRaw = diskLines?.drop(1)?.joinToString("\n")
            if (diskRaw != null && now - diskTime < 5 * 60 * 1000L) {
                val diskItems = runCatching { mapper.readTree(diskRaw).toList() }.getOrDefault(emptyList())
                if (diskItems.isNotEmpty()) {
                    accountListCache[cacheKey] = CachedList(diskTime + 5 * 60 * 1000L, diskItems)
                    return diskItems
                }
            }
        }
        val result = mutableListOf<JsonNode>()
        var webToken = LinkboxSession.webToken(context)
        var retriedSession = false
        var page = 1
        while (page <= 100) {
            val url = "$mainUrl/api/file/my_file_list/web?pid=${encode(pid)}&pageNo=$page&pageSize=100&sortField=utime&sortAsc=0&platform=web&pf=web&lan=en&token=${encode(webToken)}"
            val request = Request.Builder().url(url).header("User-Agent", BROWSER_UA).build()
            val body = http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw ErrorLoadingException("Linkbox account API HTTP ${response.code}")
                response.body?.string().orEmpty()
            }
            val root = mapper.readTree(body)
            if (root.path("status").asInt(0) != 1) {
                val message = root.path("msg").asText("")
                val authFailure = message.contains(Regex("token|expired|login|auth", RegexOption.IGNORE_CASE))
                if (authFailure && !retriedSession) {
                    LinkboxSession.invalidate(context)
                    webToken = LinkboxSession.webToken(context, force = true)
                    retriedSession = true
                    continue
                }
                throw ErrorLoadingException(if (message.isBlank()) "جلسة Linkbox منتهية أو غير صالحة" else "Linkbox: $message")
            }
            val pageItems = root.path("data").path("list").toList()
                .filter { it.path("pid").asText(pid) == pid }
            result += pageItems
            if (pageItems.size < 100 || page >= 20) break
            page++
        }
        val immutable = result.toList()
        accountListCache[cacheKey] = CachedList(System.currentTimeMillis() + 5 * 60 * 1000L, immutable)
        runCatching {
            listDiskFile(pid)?.let { file ->
                file.parentFile?.mkdirs()
                file.writeText("${System.currentTimeMillis()}\n${mapper.writeValueAsString(immutable)}")
            }
        }
        return immutable
    }

    private suspend fun accountListLegacy(pid: String): List<JsonNode> {
        val url = "$mainUrl/api/open/file_search?pid=${encode(pid)}&name=&pageNo=1&pageSize=1000&token=${encode(savedToken)}"
        val request = Request.Builder().url(url).header("User-Agent", "CloudStream-TeleboxProvider/1").build()
        val body = http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ErrorLoadingException("Linkbox account API HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
        val root = mapper.readTree(body)
        if (root.path("status").asInt(0) != 1) throw ErrorLoadingException("Token أو Folder ID غير صالح")
        return root.path("data").path("list").toList()
    }

    private suspend fun collectVideos(
        token: String,
        pid: String,
        folderPath: String,
        depth: Int,
        output: MutableList<Pair<JsonNode, String>>
    ) {
        if (depth > 12 || output.size >= 2000) return
        for (node in listByTokenPid(token, pid)) {
            val name = displayName(node)
            val path = if (folderPath.isBlank()) name else "$folderPath / $name"
            if (isDirectory(node)) {
                collectVideos(token, node.path("id").asText(), path, depth + 1, output)
            } else if (node.path("type").asText().lowercase() == "video" || itemId(node).isNotBlank()) {
                output += node to path
            }
        }
    }

    private fun displayName(node: JsonNode): String =
        node.path("name").asText(node.path("fileName").asText("Unnamed file"))

    private fun cleanName(node: JsonNode): String =
        TitleParser.clean(displayName(node), isFolder = isDirectory(node)).title.ifBlank { displayName(node) }

    private fun directUrl(node: JsonNode): String? =
        listOf("url", "downloadUrl", "dlink", "download_url").asSequence()
            .map { node.path(it).asText("") }
            .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }

    private fun cdnOk(url: String): Boolean = runCatching {
        http.newCall(Request.Builder().url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "$mainUrl/")
            .header("Range", "bytes=0-1")
            .build()).execute().use { it.code in 200..299 }
    }.getOrDefault(false)

    private fun tsFresh(url: String): Boolean {
        val ts = Uri.parse(url).getQueryParameter("ts")?.toLongOrNull() ?: return true
        return System.currentTimeMillis() / 1000 < ts - 60
    }

    private fun withFilename(url: String, name: String): String {
        if (name.isBlank() || url.contains("filename=", true)) return url
        return Uri.parse(url).buildUpon().appendQueryParameter("filename", name).build().toString()
    }

    private fun directUrlDeep(node: JsonNode): String? {
        if (node.isObject) {
            val preferred = node.fields().asSequence()
                .filter { entry ->
                    entry.key.contains("url", true) || entry.key.contains("link", true) ||
                        entry.key.contains("play", true) || entry.key.contains("download", true)
                }
                .map { it.value.asText("") }
                .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
            if (preferred != null) return preferred
            val nested = node.fields().asSequence()
                .mapNotNull { directUrlDeep(it.value) }
                .firstOrNull()
            if (nested != null) return nested
        } else if (node.isArray) {
            val nested = node.asSequence().mapNotNull { directUrlDeep(it) }.firstOrNull()
            if (nested != null) return nested
        }
        return null
    }

    private fun cloudThumbnail(node: JsonNode): String? {
        val keys = setOf("thumb", "thumbnail", "thumburl", "thumbnailurl", "cover", "coverurl", "poster", "posterurl", "preview", "previewurl", "image", "imageurl", "vgroup")
        fun scan(value: JsonNode, depth: Int): String? {
            if (depth > 4) return null
            if (value.isObject) {
                value.fields().forEach { (key, child) ->
                    val lowerKey = key.lowercase()
                    if (lowerKey in keys || lowerKey.contains("thumb") || lowerKey.contains("cover") || lowerKey.contains("poster")) {
                        val url = child.asText("")
                        if (url.startsWith("http://") || url.startsWith("https://")) return url
                    }
                    scan(child, depth + 1)?.let { return it }
                }
            } else if (value.isArray) {
                value.forEach { scan(it, depth + 1)?.let { url -> return url } }
            }
            return null
        }
        val direct = scan(node, 0)
        if (direct != null) return direct
        val ext = node.path("ext_json").asText("").takeIf { it.trim().startsWith("{") || it.trim().startsWith("[") }
            ?: node.path("extJson").asText("")
        return ext.takeIf { it.isNotBlank() }?.let { raw -> runCatching { scan(mapper.readTree(raw), 0) }.getOrNull() }
    }

    private fun nodePlot(node: JsonNode): String? {
        val keys = setOf("plot", "summary", "synopsis", "description", "intro", "desc")
        fun scan(value: JsonNode, depth: Int): String? {
            if (depth > 3) return null
            if (value.isObject) {
                value.fields().forEach { (key, child) ->
                    if (key.lowercase() in keys) child.asText("").replace(Regex("<[^>]*>"), "").trim()
                        .takeIf { it.isNotBlank() }?.let { return it }
                    scan(child, depth + 1)?.let { return it }
                }
            } else if (value.isArray) value.forEach { scan(it, depth + 1)?.let { return it } }
            return null
        }
        return scan(node, 0)
    }

    private fun cloudDurationSeconds(node: JsonNode): Int? {
        val keys = setOf("duration", "durationSec", "durationSeconds", "length")
        fun scan(value: JsonNode, depth: Int): Int? {
            if (depth > 3) return null
            if (value.isObject) {
                value.fields().forEach { (key, child) ->
                    if (key.lowercase() in keys) {
                        val seconds = child.asInt(0).takeIf { it > 0 }
                            ?: child.asText("").filter { it.isDigit() }.toIntOrNull()?.takeIf { it > 0 }
                        if (seconds != null) return seconds
                    }
                    scan(child, depth + 1)?.let { return it }
                }
            } else if (value.isArray) {
                value.forEach { scan(it, depth + 1)?.let { seconds -> return seconds } }
            }
            return null
        }
        return scan(node, 0)
    }

    private suspend fun collectSearchWorks(
        pid: String,
        depth: Int = 0,
        inheritedCategory: String? = null,
        output: MutableList<JsonNode> = mutableListOf()
    ): List<JsonNode> {
        if (depth > 3) return output
        val nodes = accountList(pid)
        if (depth == 0) output += nodes.filter(::isVideoFile)
        nodes.filter { isDirectory(it) && isGenericContainer(it) }.forEach { container ->
            val category = categoryFromName(container) ?: inheritedCategory
            collectSearchWorks(container.path("id").asText(), depth + 1, category, output)
        }
        val workCandidates = nodes.filter { isDirectory(it) && !isGenericContainer(it) && !isStructuralFolder(it) }
        for (work in discoverWorkFolders(workCandidates)) {
            inheritedCategory?.let { homeCategoryCache[homeNodeKey(work)] = it }
            output.add(work)
        }
        return output.distinctBy { TitleParser.identity(displayName(it)) }
    }

    private fun normalizedQuery(value: String): String = TitleParser.normalized(value)

    suspend fun warmPosters() {
        val link = savedShareUrl
        val token = if (link.isNotBlank()) runCatching { shareParts(link).first }.getOrNull() else null
        val pid = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)?.getString(TeleboxPlugin.KEY_FOLDER_ID, "0").orEmpty()
        val nodes = runCatching {
            if (link.isNotBlank()) publicHomeList(link)
            else if (hasPrivateLogin) homeNodesForRoot(pid)
            else emptyList()
        }.getOrDefault(emptyList())
        nodes.take(24).forEach { node ->
            val title = cleanName(node)
            val series = runCatching { isSeriesNode(node, "all", token) }.getOrDefault(false)
            posterDeferred(title, TitleParser.clean(title, true).year, series)
        }
    }

    suspend fun warmRoot() {
        if (!hasPrivateLogin || savedShareUrl.isNotBlank()) return
        val roots = accountList(rootPid()).filter { isDirectory(it) && !isStructuralFolder(it) }
        if (roots.isEmpty()) return
        dynamicRows = listOf(mainPage("telebox:category:all", "Linkbox files", true)) +
            roots.map { mainPage("telebox:root:${it.path("id").asText()}", displayName(it), true) }
        PosterWorker.warm(
            roots.take(24).map { node ->
                cleanName(node) to TitleParser.clean(cleanName(node), true).year
            }, false, tmdbKey
        )
    }

    fun startWarmup() {
        posterWarmupScope.launch {
            runCatching { warmRoot() }
            runCatching { warmPosters() }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data.startsWith("telebox:root:")) {
            if (!hasPrivateLogin || savedShareUrl.isNotBlank()) return newHomePageResponse(emptyList(), false)
            val rowId = request.data.substringAfter("telebox:root:")
            val rootNode = accountList(rootPid()).firstOrNull { it.path("id").asText() == rowId }
            val nodes = if (rootNode == null) emptyList() else collectHomeNodes(rowId, "all", 0, true, null, displayName(rootNode))
            val items = homeCards(nodes, null, "all", page)
            return newHomePageResponse(listOf(HomePageList(request.name, items)), false)
        }
        val category = request.data.substringAfter("telebox:category:", "all")
            .let { if (it == "foreign-series") "series" else it }
        val link = savedShareUrl
        if (link.isBlank() && !hasPrivateLogin) return newHomePageResponse(emptyList(), false)
        val items = if (link.isNotBlank()) {
            val (token, rootPid) = shareParts(link)
            val nodes = if (category == "all") publicHomeList(link)
            else collectPublicHomeNodes(token, rootPid, category)
            withTimeoutOrNull(8_000L) { warmVisibleHomePosters(nodes, token, category, page) }
            homeCards(nodes, token, category, page)
        } else {
            val pid = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
                ?.getString(TeleboxPlugin.KEY_FOLDER_ID, "0").orEmpty()
            val nodes = if (category == "all") homeNodesForRoot(pid)
            else homeNodesForCategory(pid, category)
            withTimeoutOrNull(8_000L) { warmVisibleHomePosters(nodes, null, category, page) }
            homeCards(nodes, null, category, page)
        }
        return newHomePageResponse(listOf(HomePageList(request.name, items)), false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val link = if (query.trim().startsWith("http", true)) query.trim() else savedShareUrl
        if (link.isNotBlank()) {
            val nodes = publicShareList(link)
            val (token, _) = shareParts(link)
            return nodes.map { node ->
                val poster = posterFor(node, isSeries = isDirectory(node))
                newMovieSearchResponse(cleanName(node), nodeUrl(token, node), TvType.Movie) { posterUrl = poster }
            }
        }
        if (!hasPrivateLogin) throw ErrorLoadingException("أدخل البريد والمرور للحساب الخاص أو رابطاً عاماً")
        val pid = appContext?.getSharedPreferences(TeleboxPlugin.PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(TeleboxPlugin.KEY_FOLDER_ID, "0").orEmpty()
        val wanted = normalizedQuery(query)
        if (wanted.isBlank()) return emptyList()
        val candidates = collectSearchWorks(pid)
        val ranked = candidates.asSequence()
            .map { node ->
                val title = cleanName(node)
                val normalized = normalizedQuery(title)
                val score = when {
                    normalized == wanted -> 3
                    normalized.split(' ').containsAll(wanted.split(' ').filter { it.isNotBlank() }) -> 2
                    normalized.contains(wanted) || wanted.contains(normalized) -> 1
                    else -> 0
                }
                node to score
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(30)
            .toList()
        val results = mutableListOf<SearchResponse>()
        for ((node, _) in ranked) {
            val isSeries = homeCategoryCache[homeNodeKey(node)] != "movies"
            val title = cleanName(node)
            val poster = MetadataManager.cachedPoster(title, TitleParser.clean(title, true).year, isSeries, tmdbKey)
            if (poster == null) posterWarmupScope.launch { posterFor(node, isSeries) }
            results += newMovieSearchResponse(title, accountNodeUrl(node), TvType.Movie) { posterUrl = poster }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val accountPid = accountFolderId(url)
        if (accountPid != null) {
            val uri = Uri.parse(url)
            val openedName = uri.getQueryParameter("name").orEmpty()
            val chain = uri.getQueryParameter("chain").orEmpty().split(" / ").filter { it.isNotBlank() }
            val seasonContext = TitleParser.parseSeason(openedName) ?: TitleParser.parsePart(openedName)
            val children = accountList(accountPid)
            val workName = resolveWorkTitle(openedName, chain, children)
            val work = TitleParser.clean(workName, true)
            val videos = collectWorkVideos(accountPid, seasonContext)
            if (videos.isEmpty()) throw ErrorLoadingException("لا توجد ملفات فيديو داخل هذا المجلد")
            val groups = videos.groupBy { (node, season) ->
                val parsed = TitleParser.clean(displayName(node), false)
                "${parsed.title.lowercase()}|${parsed.season ?: season}|${parsed.episode ?: -1}"
            }
            val combos = videos.map { (node, season) ->
                val parsed = TitleParser.clean(displayName(node), false)
                Triple(parsed.season ?: season, parsed.episode, parsed.quality)
            }.distinct()
            val isSeries = combos.size > 1 && combos.any { it.second != null }
            val seasonsFound = videos.map { (node, season) ->
                TitleParser.clean(displayName(node), false).season ?: season
            }.toSet().sorted()
            Trace.d("load", "workTitle=${work.title} groups=${groups.size} seasons=$seasonsFound episodes=${videos.size} isSeries=$isSeries")
            val metadataPoster = if (postersEnabled) MetadataManager.poster(work.title, work.year, isSeries, tmdbKey) else null
            val hero = metadataPoster ?: videos.firstOrNull()?.let { cloudThumbnail(it.first) }
            val plot = withTimeoutOrNull(6000L) { MetadataManager.plot(work.title, work.year, isSeries, tmdbKey) }
            if (!isSeries) {
                val members = groups.values.firstOrNull().orEmpty().map { it.first }
                val node = members.firstOrNull() ?: videos.first().first
                return newMovieLoadResponse(work.title, url, TvType.Movie, variantData(members)) {
                    posterUrl = hero; year = work.year; this.plot = nodePlot(node) ?: plot
                }
            }
            val episodes = groups.values.map { group ->
                val node = group.first().first
                val season = group.first().second
                val parsed = TitleParser.clean(displayName(node), false)
                newEpisode(variantData(group.map { it.first }), {
                    name = parsed.label
                    posterUrl = cloudThumbnail(node) ?: hero
                    runTime = cloudDurationSeconds(node)
                    this.season = parsed.season ?: season
                    this.episode = parsed.episode ?: 1
                }, false)
            }.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 1 }))
            return newTvSeriesLoadResponse(work.title, url, TvType.TvSeries, episodes) {
                posterUrl = hero; year = work.year
                this.plot = plot ?: videos.firstOrNull()?.let { nodePlot(it.first) }
            }
        }
        val (token, pid) = parseNodeUrl(url) ?: return newMovieLoadResponse("Linkbox file", url, TvType.Movie, url)
        val videos = mutableListOf<Pair<JsonNode, String>>()
        collectVideos(token, pid, "", 0, videos)
        val ordered = videos.sortedWith(compareBy<Pair<JsonNode, String>>({ seasonFromPath(it.second) ?: TitleParser.clean(it.second.substringAfterLast("/"), false).season ?: 1 }, { TitleParser.clean(it.second.substringAfterLast("/"), false).episode ?: Int.MAX_VALUE }, { naturalSortKey(it.second) }))
        if (ordered.size == 1) {
            val (node, path) = ordered.first(); val parsed = TitleParser.clean(path.substringAfterLast("/"), false)
            val poster = if (postersEnabled) MetadataManager.poster(parsed.title, parsed.year, false, tmdbKey) else null
            val plot = withTimeoutOrNull(6000L) { MetadataManager.plot(parsed.title, parsed.year, false, tmdbKey) }
            val hero = poster ?: cloudThumbnail(node)
            return newMovieLoadResponse(parsed.title, url, TvType.Movie, nodeUrl(token, node)) { posterUrl = hero; year = parsed.year; this.plot = plot }
        }
        val workTitle = resolvePublicWorkTitle(ordered); val work = TitleParser.clean(workTitle, true)
        val poster = if (postersEnabled) MetadataManager.poster(work.title, work.year, true, tmdbKey) else null
        val plot = withTimeoutOrNull(6000L) { MetadataManager.plot(work.title, work.year, true, tmdbKey) }
        val episodes = ordered.map { (node, path) ->
            val parsed = TitleParser.clean(path.substringAfterLast("/"), false)
            val season = parsed.season ?: seasonFromPath(path) ?: 1
            Trace.d("load", "public path=$path season=$season episode=${parsed.episode}")
            newEpisode(nodeUrl(token, node), { name = parsed.label; posterUrl = cloudThumbnail(node) ?: poster; runTime = cloudDurationSeconds(node); this.season = season; this.episode = parsed.episode ?: 1 }, false)
        }
        return newTvSeriesLoadResponse(work.title, url, TvType.TvSeries, episodes) {
            posterUrl = poster; year = work.year
            this.plot = plot ?: ordered.firstOrNull()?.let { nodePlot(it.first) }
        }
    }

    private suspend fun collectWorkVideos(pid: String, seasonContext: Int?, depth: Int = 0): List<Pair<JsonNode, Int>> {
        if (depth > 4) return emptyList()
        val nodes = accountList(pid)
        val out = mutableListOf<Pair<JsonNode, Int>>()
        nodes.filter { isVideoFile(it) }.forEach { out += it to (seasonContext ?: 1) }
        // Season/Part folders are structural, not category containers; recurse into them.
        nodes.filter { isDirectory(it) && (!isCategoryContainer(it) || isStructuralFolder(it)) }.forEach { folder ->
            val name = displayName(folder)
            val structural = isStructuralFolder(folder)
            val category = !structural && isCategoryContainer(folder)
            Trace.d("descend", "pid=${folder.path("id").asText()} name=$name structural=$structural category=$category descended=${!category}")
            val childSeason = TitleParser.parseSeason(name) ?: TitleParser.parsePart(name) ?: seasonContext ?: 1
            out += collectWorkVideos(folder.path("id").asText(), childSeason, depth + 1)
            Trace.d("descend", "name=$name videosFound=${out.size}")
        }
        return out
    }

    private fun variantData(members: List<JsonNode>): String {
        val root = mapper.createArrayNode()
        members.forEach { node ->
            root.addObject().apply {
                put("pid", node.path("pid").asText("0"))
                put("id", itemId(node))
                put("q", TitleParser.clean(displayName(node), false).quality ?: 0)
            }
        }
        return android.util.Base64.encodeToString(mapper.writeValueAsBytes(root), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
    }

    private suspend fun collectAccountVideos(
        pid: String,
        folderPath: String,
        depth: Int,
        season: Int,
        output: MutableList<Triple<JsonNode, String, Int>>
    ) {
        coroutineScope {
        if (depth > 12 || output.size >= 2000) return@coroutineScope
        val nodes = accountList(pid)
        val folders = nodes.filter { isDirectory(it) }
        val videoNodes = nodes.filter { !isDirectory(it) && isVideoFile(it) }
        for (node in videoNodes) {
            val name = displayName(node)
            val path = if (folderPath.isBlank()) name else "$folderPath / $name"
            output += Triple(node, path, season)
        }
        folders.mapIndexed { index, node ->
            async {
                folderSemaphore.withPermit {
                    val child = mutableListOf<Triple<JsonNode, String, Int>>()
                    val namedSeason = TitleParser.clean(displayName(node)).season
                    val childSeason = namedSeason ?: if (depth == 0) index + 1 else season
                    collectAccountVideos(
                        node.path("id").asText(),
                        if (folderPath.isBlank()) displayName(node) else "$folderPath / ${displayName(node)}",
                        depth + 1,
                        childSeason,
                        child
                    )
                    child
                }
            }
        }.awaitAll().forEach { output += it }
        }
    }

    private fun isVideoFile(node: JsonNode): Boolean {
        val type = node.path("type").asText("").lowercase()
        val name = displayName(node).lowercase()
        return itemId(node).isNotBlank() && (
            type == "video" || type == "vid" ||
                listOf(".mp4", ".mkv", ".webm", ".avi", ".mov", ".m4v", ".ts", ".m3u8").any(name::endsWith)
            )
    }

    private fun naturalSortKey(value: String): String = value.lowercase()
        .replace(Regex("\\d+")) { it.value.padStart(8, '0') }

    private fun workTitleFromPath(path: String): String {
        val first = path.split(" / ").firstOrNull().orEmpty()
        return TitleParser.clean(first).title.ifBlank { "Telebox" }
    }

    private fun usableTitle(value: String): Boolean {
        val parsed = TitleParser.clean(value, isFolder = true)
        return parsed.title.isNotBlank() && parsed.quality == null && !Regex("^\\d{1,4}$").matches(parsed.title.trim())
    }

    private fun resolveWorkTitle(openedName: String, chain: List<String>, children: List<JsonNode>): String {
        (chain.asReversed() + openedName).firstOrNull(::usableTitle)?.let {
            return TitleParser.clean(it, isFolder = true).title
        }
        val bases = children.filter(::isVideoFile)
            .map { TitleParser.clean(displayName(it), false).title }
            .filter { it.isNotBlank() }
        bases.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?.takeIf(::usableTitle)?.let { return it }
        return openedName
    }

    private fun resolvePublicWorkTitle(ordered: List<Pair<JsonNode, String>>): String {
        val firstPath = ordered.firstOrNull()?.second.orEmpty().split(Regex("\\s*/\\s*|\\s+\\|\\s+")).filter { it.isNotBlank() }
        firstPath.dropLast(1).asReversed().firstOrNull(::usableTitle)?.let {
            return TitleParser.clean(it, isFolder = true).title
        }
        val bases = ordered.map { TitleParser.clean(it.second.substringAfterLast("/"), false).title }
            .filter { it.isNotBlank() }
        return bases.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?.takeIf(::usableTitle) ?: "Telebox"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val decoded = runCatching { mapper.readTree(android.util.Base64.decode(data, android.util.Base64.URL_SAFE)) }.getOrNull()
        if (decoded != null && decoded.isArray && decoded.size() > 0 && decoded[0].has("id")) {
            var emitted = 0
            decoded.elements().asSequence().groupBy { it.path("pid").asText("0") }.forEach { (pid, items) ->
                var list = accountList(pid, forceRefresh = true)
                items.forEach { item ->
                    val id = item.path("id").asText()
                    var node = list.firstOrNull { itemId(it) == id }
                    var url = node?.let { directUrl(it) }
                    if (url == null || !tsFresh(url)) {
                        list = accountList(pid, forceRefresh = true)
                        node = list.firstOrNull { itemId(it) == id }
                        url = node?.let { directUrl(it) }
                    }
                    if (node == null || url == null) return@forEach
                    val finalUrl = withFilename(url, displayName(node))
                    if (!cdnOk(finalUrl)) return@forEach
                    val q = item.path("q").asInt(0)
                    callback(newExtractorLink(source = name, name = "Linkbox ${q}p", url = finalUrl, type = ExtractorLinkType.VIDEO) {
                        referer = mainUrl; headers = mapOf("User-Agent" to BROWSER_UA)
                        quality = when (q) { 1080 -> Qualities.P1080.value; 720 -> Qualities.P720.value; 480 -> Qualities.P480.value; else -> Qualities.Unknown.value }
                    })
                    emitted++
                }
            }
            if (emitted > 0) return true
        }
        val direct = when {
            embeddedUrl(data)?.let { it.startsWith("http://") || it.startsWith("https://") } == true -> embeddedUrl(data)
            fileItemId(data) != null -> {
                val id = fileItemId(data)!!
                val fileName = Uri.parse(data).getQueryParameter("name").orEmpty()
                val fresh = accountFilePid(data)?.let { pid ->
                    accountList(pid, forceRefresh = shouldRefreshAccountList(pid))
                        .firstOrNull { itemId(it) == id }?.let { directUrl(it) }
                }
                withFilename(fresh ?: fileDetail(id).orEmpty(), fileName)
                    .takeIf { it.startsWith("http") }
            }
            (data.startsWith("http://") || data.startsWith("https://")) &&
                !data.contains("linkbox", true) && !data.contains("lbx.zone", true) -> data
            else -> null
        } ?: throw ErrorLoadingException("Linkbox لم يعُد رابط تشغيل مباشر لهذا الملف")
        callback(
            newExtractorLink(
                source = name,
                name = "Linkbox direct link",
                url = direct,
                type = if (direct.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                referer = mainUrl
                headers = mapOf(
                    "User-Agent" to BROWSER_UA,
                    "Accept" to "*/*",
                    "Accept-Language" to "en-US,en;q=0.9"
                )
                quality = Qualities.Unknown.value
            }
        )
        return true
    }

    companion object {
        const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"
        @Volatile
        var appContext: Context? = null

        fun reloadSettings() {
            // Settings are read from SharedPreferences on every request.
        }
    }
}

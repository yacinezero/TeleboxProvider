package com.telebox

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

object PosterWorker {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inflight = ConcurrentHashMap<String, Deferred<PosterStore.Rec>>()

    fun request(title: String, year: Int?, series: Boolean, tmdbKey: String): Deferred<PosterStore.Rec> {
        val key = PosterStore.key(title, year, series)
        PosterStore.get(key)?.takeIf { it.poster != null && !PosterStore.posterRetryAllowed(key) }?.let {
            return CompletableDeferred(it)
        }
        return inflight.computeIfAbsent(key) {
            scope.async { resolveWithRetry(key, title, year, series, tmdbKey, 0) }
                .also { deferred -> deferred.invokeOnCompletion { inflight.remove(key) } }
        }
    }

    private suspend fun resolveWithRetry(
        key: String,
        title: String,
        year: Int?,
        series: Boolean,
        tmdbKey: String,
        attempt: Int
    ): PosterStore.Rec {
        val result = MetadataManager.resolve(title, year, series, tmdbKey)
        Trace.d("worker", "title=$title year=$year series=$series attempt=$attempt hadError=${result.hadError} noMatch=${result.noMatch} poster=${result.poster != null} candidates=${result.posterCandidates.size} host=${PosterHosts.host(result.poster)} plotLang=${result.lang}")
        val now = System.currentTimeMillis()
        val recordExp = now + when {
                result.poster != null || result.plot != null -> 30L * 24 * 3600_000L
                result.hadError -> 60_000L
                else -> 6 * 3600_000L
            }
        val posterExp = now + when {
            result.poster != null -> 30L * 24 * 3600_000L
            result.hadError -> 60_000L
            else -> 6 * 3600_000L
        }
        val record = PosterStore.Rec(recordExp, result.poster, result.plot, result.lang, posterExp, result.posterCandidates)
        PosterStore.put(key, record)
        if (result.poster == null && result.hadError && attempt < 3) {
            scope.launch {
                delay(60_000L * (attempt + 1))
                request(title, year, series, tmdbKey)
            }
        }
        return record
    }

    fun warm(nodes: List<Pair<String, Int?>>, series: Boolean, tmdbKey: String) {
        scope.launch {
            nodes.chunked(8).forEach { chunk ->
                chunk.forEach { (title, year) -> request(title, year, series, tmdbKey) }
                delay(400L)
            }
        }
    }
}

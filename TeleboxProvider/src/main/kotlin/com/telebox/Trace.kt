package com.telebox

import android.util.Log
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object Trace {
    fun d(stage: String, message: String) =
        Log.d("TeleboxTrace", "$stage | $message")

    fun decision(raw: String, chain: List<String>, work: String, canon: String?,
                 sources: List<String>, candidates: List<String>, host: String?, lang: String?) {
        Log.d("TeleboxDecision", "raw=$raw chain=$chain work=$work canon=$canon sources=$sources cand=$candidates host=$host lang=$lang")
    }
}

class NetLog : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val started = System.currentTimeMillis()
        val request = chain.request()
        val response = chain.proceed(request)
        Trace.d("net", "${request.url.host}${request.url.encodedPath} code=${response.code} ms=${System.currentTimeMillis() - started}")
        return response
    }
}

object PosterHosts {
    private val bad = ConcurrentHashMap<String, Long>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    fun host(url: String?): String? = runCatching { URL(url ?: return null).host }.getOrNull()

    fun ok(url: String): Boolean {
        val host = host(url) ?: return false
        val until = bad[host] ?: 0L
        if (System.currentTimeMillis() < until) return false
        val good = runCatching {
            client.newCall(Request.Builder().url(url).head()
                .header("User-Agent", TeleboxProvider.BROWSER_UA).build())
                .execute().use { it.code in 200..299 }
        }.getOrDefault(false)
        if (!good) bad[host] = System.currentTimeMillis() + 10 * 60_000L
        return good
    }

    fun pick(candidates: List<String>): String? =
        candidates.asSequence().filter { it.isNotBlank() }.firstOrNull(::ok)
            ?: candidates.firstOrNull { it.isNotBlank() }
}

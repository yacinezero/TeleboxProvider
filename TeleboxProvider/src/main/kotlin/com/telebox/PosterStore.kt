package com.telebox

import android.content.Context
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File
import java.util.concurrent.ConcurrentHashMap

object PosterStore {
    data class Rec(val exp: Long, val poster: String?, val plot: String?, val lang: String?)
    private val mapper = jacksonObjectMapper()
    private val mem = ConcurrentHashMap<String, Rec>()
    private var disk: File? = null
    private data class Health(var fails: Int = 0, var until: Long = 0)
    private val health = ConcurrentHashMap<String, Health>()

    fun attach(ctx: Context) {
        disk = File(ctx.cacheDir, "telebox-posters.json")
        runCatching {
            if (!disk!!.exists()) return@runCatching
            mapper.readTree(disk!!.readText()).fields().forEach { (k, v) ->
                mem[k] = Rec(
                    v.path("exp").asLong(),
                    v.path("p").asText("").ifBlank { null },
                    v.path("s").asText("").ifBlank { null },
                    v.path("l").asText("").ifBlank { null }
                )
            }
        }
    }

    private fun save() = runCatching {
        val root = mapper.createObjectNode()
        mem.forEach { (k, v) ->
            root.putObject(k).put("exp", v.exp).put("p", v.poster ?: "")
                .put("s", v.plot ?: "").put("l", v.lang ?: "")
        }
        disk?.parentFile?.mkdirs()
        disk?.writeText(mapper.writeValueAsString(root))
    }

    fun key(title: String, year: Int?, series: Boolean) =
        "${TitleParser.normalized(title)}:${year ?: 0}:${if (series) "s" else "m"}"

    fun get(key: String): Rec? = mem[key]?.takeIf { it.exp > System.currentTimeMillis() }
    fun put(key: String, record: Rec) { mem[key] = record; save() }
    fun putError(key: String) = put(key, Rec(System.currentTimeMillis() + 60_000L, null, null, null))
    fun putNoMatch(key: String) = put(key, Rec(System.currentTimeMillis() + 6 * 3600_000L, null, null, null))

    fun allow(source: String): Boolean {
        val h = health[source] ?: return true
        return h.fails < 3 || System.currentTimeMillis() > h.until
    }

    fun record(source: String, ok: Boolean) {
        val h = health.computeIfAbsent(source) { Health() }
        if (ok) {
            h.fails = 0
            h.until = 0
        } else {
            h.fails++
            if (h.fails >= 3) h.until = System.currentTimeMillis() + 10 * 60_000L
        }
    }
}

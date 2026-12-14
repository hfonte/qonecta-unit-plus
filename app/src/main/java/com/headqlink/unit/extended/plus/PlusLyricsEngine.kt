package com.headqlink.unit.extended.plus

import com.headqlink.unit.bridgehost.UnitHttpBridge
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Motor puro de letras sincronizadas para **Qonecta Unit+ › Karaoke** (portado de Qonecta+ `Lyrics.java`):
 * consulta el catálogo abierto gratuito **LRCLIB** (`lrclib.net`, sin clave ni cuenta), parsea marcas
 * LRC `[mm:ss.xx]` y `[offset:]`, limpia sufijos de plataformas (`- Remastered`, `(feat. …)`,
 * `• Audio sin pérdida`) y encuentra en tiempo real la línea exacta por búsqueda binaria.
 */
object PlusLyricsEngine {

    private const val API_BASE = "https://lrclib.net/api/"
    private const val DURATION_SLACK_S = 6

    data class Line(val ms: Long, val text: String)

    data class Result(
        val trackName: String = "",
        val artistName: String = "",
        val durationSec: Int = 0,
        val synced: List<Line> = emptyList(),
        val plain: String = "",
        val instrumental: Boolean = false,
    ) {
        val found: Boolean get() = synced.isNotEmpty() || plain.isNotBlank() || instrumental
    }

    private val TIME_RX = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET_RX = Regex("""^\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val TITLE_JUNK_RX = Regex(
        """\s*(?:-\s*(?:\d{4}\s+)?(?:remaster(?:ed)?|remasterizad[oa]|live|en vivo|en directo|radio edit|single version|mono|stereo|versi[oó]n|version|edit|mix|acoustic|ac[uú]stic[oa])\b.*|[(\[](?:feat\.?|ft\.?|with|con|remaster|from|de la|live|en vivo|en directo)[^)\]]*[)\]])""",
        setOf(RegexOption.IGNORE_CASE),
    )

    private val cache = object : LinkedHashMap<String, Result>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Result>?): Boolean = size > 40
    }

    /** Parsea un texto LRC en líneas ordenadas por timestamp (con soporte para múltiples marcas y `[offset:]`). */
    fun parseLrc(lrc: String?): List<Line> {
        if (lrc.isNullOrBlank()) return emptyList()
        val out = ArrayList<Line>()
        var offsetMs = 0L
        for (raw in lrc.replace("\r", "").split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val offMatch = OFFSET_RX.find(line)
            if (offMatch != null) {
                offsetMs = offMatch.groupValues[1].replace("+", "").toLongOrNull() ?: 0L
                continue
            }
            val times = ArrayList<Long>()
            var pos = 0
            while (pos < line.length) {
                val m = TIME_RX.matchAt(line, pos) ?: break
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                var ms = min * 60_000L + sec * 1_000L
                val frac = m.groupValues[3]
                if (frac.isNotEmpty()) {
                    val f = frac.toLongOrNull() ?: 0L
                    ms += (f * 10.0.pow((3 - frac.length).coerceAtLeast(0))).roundToLong()
                }
                times.add(ms)
                pos = m.range.last + 1
            }
            if (times.isEmpty()) continue
            val txt = line.substring(pos).trim()
            for (t in times) {
                out.add(Line((t - offsetMs).coerceAtLeast(0L), txt))
            }
        }
        out.sortBy { it.ms }
        return out
    }

    /** Devuelve el índice de la línea activa en el instante `ms`, o `-1` si aún no empezó la primera. */
    fun indexAt(lines: List<Line>, ms: Long): Int {
        var lo = 0
        var hi = lines.lastIndex
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].ms <= ms) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }

    fun cleanTitle(title: String?): String {
        if (title.isNullOrBlank()) return ""
        val cleaned = TITLE_JUNK_RX.replace(title, "").trim()
        return cleaned.ifEmpty { title.trim() }
    }

    fun stripBadge(artist: String?): String {
        if (artist.isNullOrBlank()) return ""
        val a = artist.split(Regex("""\s+[•·]\s+"""))[0].trim()
        return a.ifEmpty { artist.trim() }
    }

    fun mainArtist(artist: String?): String {
        val stripped = stripBadge(artist)
        if (stripped.isEmpty()) return ""
        val a = stripped.split(Regex(""",|\s+feat\.?\s+|\s+ft\.?\s+""", RegexOption.IGNORE_CASE))[0].trim()
        return a.ifEmpty { stripped }
    }

    fun fromJson(o: JSONObject?): Result {
        if (o == null) return Result()
        return Result(
            trackName = o.optString("trackName", ""),
            artistName = o.optString("artistName", ""),
            durationSec = o.optDouble("duration", 0.0).toInt(),
            synced = parseLrc(if (o.isNull("syncedLyrics")) "" else o.optString("syncedLyrics", "")),
            plain = if (o.isNull("plainLyrics")) "" else o.optString("plainLyrics", "").trim(),
            instrumental = o.optBoolean("instrumental", false),
        )
    }

    fun pickBest(searchJson: String, durationSec: Int): Result {
        val arr = runCatching { JSONArray(searchJson) }.getOrNull() ?: return Result()
        var best: Result? = null
        var bestScore = Double.MAX_VALUE
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val r = fromJson(o)
            if (!r.found) continue
            val durDiff = if (durationSec > 0 && r.durationSec > 0) abs(r.durationSec - durationSec) else 0
            if (durationSec > 0 && durDiff > DURATION_SLACK_S && best != null) continue
            // Prioridad fuerte a letras sincronizadas
            val score = durDiff.toDouble() + (if (r.synced.isNotEmpty()) 0.0 else 50.0)
            if (score < bestScore) {
                bestScore = score
                best = r
            }
        }
        return best ?: Result()
    }

    /** Convierte una letra sincronizada en texto plano (usado con emisoras de Radio). */
    fun unsynced(r: Result): Result {
        if (r.plain.isNotBlank()) return r.copy(synced = emptyList())
        val joined = r.synced.map { it.text }.filter { it.isNotBlank() }.joinToString("\n").trim()
        return r.copy(synced = emptyList(), plain = joined)
    }

    /** Devuelve la letra en caché si ya se buscó antes, o `null` si todavía no. */
    fun cached(artist: String, title: String, durationSec: Int): Result? {
        val key = "${mainArtist(artist).lowercase()}|${cleanTitle(title).lowercase()}|$durationSec"
        return synchronized(cache) { cache[key] }
    }

    /** Busca letras en LRCLIB por artista + título (estrategia exacta de Qonecta+ `Lyrics.java`). */
    fun fetchForTrack(artist: String, title: String, album: String = "", durationSec: Int = 0): Result {
        val rawTitle = title.trim()
        val rawArtist = stripBadge(artist)
        val cleanT = cleanTitle(rawTitle)
        val cleanA = mainArtist(rawArtist)
        if (cleanT.isEmpty()) return Result()
        val key = "${cleanA.lowercase()}|${cleanT.lowercase()}|$durationSec"
        synchronized(cache) { cache[key]?.let { return it } }

        // 1. Búsqueda exacta /get tal cual (con artista y título completos como Qonecta+)
        if (rawArtist.isNotEmpty()) {
            val url = buildString {
                append(API_BASE).append("get?artist_name=").append(enc(rawArtist))
                append("&track_name=").append(enc(rawTitle))
                if (album.isNotBlank()) append("&album_name=").append(enc(album))
                if (durationSec > 0) append("&duration=").append(durationSec)
            }
            val raw = UnitHttpBridge.get(url)
            if (raw != null) {
                val res = fromJson(runCatching { JSONObject(raw) }.getOrNull())
                if (res.found) {
                    synchronized(cache) { cache[key] = res }
                    return res
                }
            }
        }

        // 2. Búsqueda /search con artista principal y título limpio
        val qUrl = if (cleanA.isNotEmpty()) {
            "${API_BASE}search?track_name=${enc(cleanT)}&artist_name=${enc(cleanA)}"
        } else {
            "${API_BASE}search?q=${enc(cleanT)}"
        }
        val searchRaw = UnitHttpBridge.get(qUrl)
        val res = if (searchRaw != null) pickBest(searchRaw, durationSec) else Result()
        if (res.found) {
            synchronized(cache) { cache[key] = res }
        }
        return res
    }

    /** Búsqueda manual por texto libre (p. ej. "Die With A Smile" o "Rosalia Despecha"). */
    fun searchFreeText(query: String): Result {
        val q = query.trim()
        if (q.isEmpty()) return Result()
        val key = "q|${q.lowercase()}"
        synchronized(cache) { cache[key]?.let { return it } }
        val raw = UnitHttpBridge.get("${API_BASE}search?q=${enc(q)}") ?: return Result()
        val res = pickBest(raw, 0)
        if (res.found) {
            synchronized(cache) { cache[key] = res }
        }
        return res
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}

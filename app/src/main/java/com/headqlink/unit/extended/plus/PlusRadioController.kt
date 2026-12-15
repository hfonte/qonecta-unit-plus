package com.headqlink.unit.extended.plus

import com.andrerinas.openheadunit.R
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import com.headqlink.unit.bridgehost.UnitHttpBridge
import com.headqlink.unit.extended.EvRouteEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

/**
 * Controlador singleton de Radio Online para **Qonecta Unit+**:
 * - Usa Media3 [ExoPlayer] con `AudioAttributes.USAGE_MEDIA` para seguir sonando con fluidez
 *   mientras vuelves a Android Auto o consultas «Coche».
 * - Incluye emisoras curadas listas al instante (ES/EU) + búsqueda abierta en `radio-browser.info`
 *   con respaldo entre servidores públicos. Sin cuentas ni claves.
 */
object PlusRadioController {

    data class Station(
        val id: String,
        val name: String,
        val url: String,
        val country: String = "PT",
        val tags: String = "",
        val favicon: String = "",
        val bitrateKbps: Int = 128,
    )

    data class PlaybackState(
        val station: Station? = null,
        val isPlaying: Boolean = false,
        val isBuffering: Boolean = false,
        val nowPlayingTitle: String = "",
        val error: String? = null,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    fun init(context: Context) {
        UnitHttpBridge.init(context.applicationContext)
    }

    /** `true` se a última `fetchStations` veio da rede; `false` se usou `STARTER_STATIONS` local. */
    @Volatile
    var lastFetchFromNetwork: Boolean = false

    private var player: ExoPlayer? = null
    private var currentQueue: List<Station> = emptyList()
    private var currentIndex: Int = -1
    private var currentStation: Station? = null
    /** URL ativa (pode ser http após fallback de https). */
    private var currentActiveUrl: String? = null
    /** Já tentou fallback https→http nesta estação? */
    private var retriedHttp: Boolean = false
    private val playSeqHolder = AtomicLong(0)
    private val playExecutor = Executors.newSingleThreadExecutor()

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.value = _state.value.copy(isPlaying = isPlaying, error = null)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val buffering = playbackState == Player.STATE_BUFFERING
            _state.value = _state.value.copy(
                isBuffering = buffering,
                isPlaying = player?.isPlaying == true,
            )
        }

        override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) {
            val raw = mediaMetadata.title?.toString()?.trim().orEmpty()
            if (raw != _state.value.nowPlayingTitle) {
                _state.value = _state.value.copy(nowPlayingTitle = raw)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            AppLog.w("[QU-PlusRadio] Playback error: ${error.errorCodeName}")
            val curUrl = currentActiveUrl
            if (curUrl != null && curUrl.startsWith("https://", ignoreCase = true) && !retriedHttp) {
                retriedHttp = true
                val httpUrl = curUrl.replaceFirst("https://", "http://")
                val p = player ?: return
                val st = currentStation
                if (st != null) {
                    prepareAndPlay(p, httpUrl, st)
                }
                return
            }
            _state.value = _state.value.copy(
                isPlaying = false,
                isBuffering = false,
                error = "${error.errorCodeName} (${error.cause?.message ?: error.localizedMessage ?: com.headqlink.unit.look.QStr.get(com.andrerinas.openheadunit.R.string.qy_radio_error)})",
            )
        }
    }

    /** Emisoras principales listas desde el primer segundo (sin esperar a internet para pintar la lista). */
    val STARTER_STATIONS: List<Station> = listOf(
        Station("es-ser", "Cadena SER", "https://playerservices.streamtheworld.com/api/livestream-redirect/CADENASER.mp3", "ES", "Noticias · Directo", "", 128),
        Station("es-los40", "LOS40", "https://playerservices.streamtheworld.com/api/livestream-redirect/LOS40.mp3", "ES", "Pop · Éxitos", "", 128),
        Station("es-los40c", "LOS40 Classic", "https://playerservices.streamtheworld.com/api/livestream-redirect/LOS40_CLASSIC.mp3", "ES", "Clásicos · 80s 90s", "", 128),
        Station("es-cope", "COPE", "https://flucast03-o-cloud.flumotion.com/cope/net1.mp3", "ES", "Actualidad · Deportes", "", 128),
        Station("es-c100", "Cadena 100", "https://flucast03-o-cloud.flumotion.com/cope/cadena100.mp3", "ES", "Pop · Variedad", "", 128),
        Station("es-rockfm", "Rock FM", "https://flucast03-o-cloud.flumotion.com/cope/rockfm.mp3", "ES", "Rock · Clásico", "", 128),
        Station("es-ondacero", "Onda Cero", "https://atres-live.ondacero.es/live/ondacero/bitrate_1.m3u8", "ES", "Noticias · Magazine", "", 128),
        Station("es-europafm", "Europa FM", "https://atres-live.europafm.com/live/europafm/bitrate_1.m3u8", "ES", "Pop · Dance", "", 128),
        Station("es-kissfm", "Kiss FM", "https://kissfm.kissfmradio.cires21.com/kissfm.mp3", "ES", "80s · 90s · Pop", "", 128),
        Station("es-rne1", "RNE Radio Nacional", "https://d1a7p8b4k2s5x1.cloudfront.net/out/v1/68e6b4f3971b4899891678f5c99848f2/index.m3u8", "ES", "Pública · Noticias", "", 128),
        Station("es-radio3", "RNE Radio 3", "https://rtvelivestream.akamaized.net/rtvesec/rne/rne_r3_main.m3u8", "ES", "Indie · Alternativa", "", 128),
        Station("es-marca", "Radio MARCA", "https://playerservices.streamtheworld.com/api/livestream-redirect/RADIOMARCA_NACIONAL.mp3", "ES", "Deportes · Directo", "", 128),
        Station("de-dlf", "Deutschlandfunk", "https://st01.sslstream.dlf.de/dlf/01/128/mp3/stream.mp3", "DE", "News · Kultur", "", 128),
        Station("de-antenne", "Antenne Bayern", "https://stream.antenne.de/antenne/stream/mp3", "DE", "Pop · Hits", "", 128),
        Station("at-oe3", "Hitradio Ö3", "https://orf-live.ors-shoutcast.at/oe3-q2a", "AT", "Pop · Hits", "", 128),
        Station("at-fm4", "Radio FM4", "https://orf-live.ors-shoutcast.at/fm4-q2a", "AT", "Alternative · Indie", "", 128),
        Station("uk-bbc1", "BBC Radio 1", "http://as-hls-ww-live.akamaized.net/pool_01505109/live/ww/bbc_radio_one/bbc_radio_one.isml/bbc_radio_one-audio%3d128000.norewind.m3u8", "GB", "Pop · Charts", "", 128),
        Station("uk-bbc2", "BBC Radio 2", "http://as-hls-ww-live.akamaized.net/pool_74208725/live/ww/bbc_radio_two/bbc_radio_two.isml/bbc_radio_two-audio%3d128000.norewind.m3u8", "GB", "Pop · Charts", "", 128),
        Station("uk-bbc4", "BBC Radio 4", "http://as-hls-ww-live.akamaized.net/pool_55057080/live/ww/bbc_radio_fourfm/bbc_radio_fourfm.isml/bbc_radio_fourfm-audio=320000.norewind.m3u8", "GB", "Notícias · Fala", "", 320),
        Station("uk-bbc5", "BBC Radio 5 Live", "http://as-hls-ww-live.akamaized.net/pool_89021708/live/ww/bbc_radio_five_live/bbc_radio_five_live.isml/bbc_radio_five_live-audio%3d128000.norewind.m3u8", "GB", "Desporto · Notícias", "", 128),
        Station("uk-bbc6", "BBC Radio 6 Music", "http://as-hls-ww-live.akamaized.net/pool_81827798/live/ww/bbc_6music/bbc_6music.isml/bbc_6music-audio%3d320000.norewind.m3u8", "GB", "Música · Alternativa", "", 320),
        Station("uk-bbcws", "BBC World Service", "https://stream.live.vc.bbcmedia.co.uk/bbc_world_service", "GB", "Internacional · Notícias", "", 56),
        Station("uk-heart80s", "Heart 80s", "https://media-ssl.musicradio.com/Heart80sMP3", "GB", "Pop · 80s", "", 128),
        Station("uk-heart90s", "Heart 90s", "https://media-ssl.musicradio.com/Heart90sMP3", "GB", "Pop · 90s", "", 128),
        Station("uk-capital", "Capital UK", "https://media-ssl.musicradio.com/CapitalUK", "GB", "Pop · Éxitos", "", 48),
        Station("uk-capital-ldn", "Capital FM London", "http://media-ice.musicradio.com/CapitalMP3", "GB", "Pop · Londres", "", 128),
        Station("uk-lbc", "LBC Radio", "http://media-sov.musicradio.com/LBC973MP3Low", "GB", "Conversação · Notícias", "", 48),
        Station("uk-talksport", "talkSPORT", "https://radio.talksport.com/stream", "GB", "Desporto · Direto", "", 63),
        Station("uk-gold", "Gold", "https://media-ssl.musicradio.com/GoldMP3", "GB", "Clássicos · 70s 80s", "", 128),
        Station("uk-smooth", "Smooth Chill", "https://media-ssl.musicradio.com/ChillMP3", "GB", "Suave · Relax", "", 128),
        Station("fr-fip", "FIP Radio", "https://icecast.radiofrance.fr/fip-midfi.mp3", "FR", "Eclectic · Jazz", "", 128),
        Station("pt-comercial", "Rádio Comercial", "https://stream-icy.bauermedia.pt/comercial.mp3", "PT", "Pop · Éxitos", "", 128),
        Station("pt-rfm", "RFM", "https://playerservices.streamtheworld.com/api/livestream-redirect/RFMAAC_SC", "PT", "Pop · Hits", "", 64),
        Station("pt-m80", "M80 Rádio", "https://stream-icy.bauermedia.pt/m80.mp3", "PT", "Clássicos · 70s 80s 90s", "", 128),
        Station("pt-tsf", "TSF Rádio Notícias", "http://directo.tsf.pt/tsfdirecto.mp3", "PT", "Notícias · Debate", "", 128),
        Station("pt-antena1", "Antena 1", "https://streaming-live.rtp.pt/liveradio/antena180a/playlist.m3u8?DVR", "PT", "Pública · Notícias · Cultura", "", 180),
        Station("pt-antena3", "Antena 3", "https://streaming-live.rtp.pt/liveradio/antena380a/playlist.m3u8?DVR", "PT", "Alternativa · Nova Música", "", 172),
        Station("pt-cidade", "Cidade FM", "https://stream-icy.bauermedia.pt/cidade.mp3", "PT", "Pop · Urbana", "", 128),
        Station("pt-renascenca", "Rádio Renascença", "https://playerservices.streamtheworld.com/api/livestream-redirect/RADIO_RENASCENCA_SC", "PT", "Notícias · Música", "", 64),
        Station("pt-megahits", "Mega Hits", "https://playerservices.streamtheworld.com/api/livestream-redirect/MEGA_HITS_SC", "PT", "Pop · Dance", "", 64),
        Station("pt-oceano", "RFM Oceano Pacífico", "https://23543.live.streamtheworld.com/OCEANPACIFICAAC.aac", "PT", "Soft · Clássicos", "", 64),
        Station("pt-smooth", "Smooth FM", "https://stream-icy.bauermedia.pt/smooth.mp3", "PT", "Suave · Clássicos", "", 128),
        Station("pt-observador", "Rádio Observador", "http://195.23.85.126:8455/stream", "PT", "Notícias", "", 128),
        Station("pt-m80ballads", "M80 Ballads", "https://stream-icy.bauermedia.pt/m80ballads.aac", "PT", "Baladas · Românticos", "", 127),
        Station("pt-m80portugal", "M80 Portugal", "https://stream-icy.bauermedia.pt/m80nacional.aac", "PT", "Pop · Portugal", "", 128),
    )

    private val API_MIRRORS = listOf(
        "https://all.api.radio-browser.info",
        "https://de1.api.radio-browser.info",
        "https://fi1.api.radio-browser.info",
        "https://nl1.api.radio-browser.info",
        "https://at1.api.radio-browser.info",
        "http://de1.api.radio-browser.info",
        "http://all.api.radio-browser.info",
        "http://nl1.api.radio-browser.info",
    )

    fun play(context: Context, queue: List<Station>, index: Int) {
        if (queue.isEmpty() || index !in queue.indices) return
        mainHandler.post {
            UnitHttpBridge.init(context.applicationContext)
            currentQueue = queue
            currentIndex = index
            val st = queue[index]
            currentStation = st
            currentActiveUrl = st.url
            retriedHttp = false
            val p = ensurePlayer(context.applicationContext)
            _state.value = PlaybackState(station = st, isPlaying = false, isBuffering = true, error = null)
            val seq = playSeqHolder.incrementAndGet()
            val url = st.url
            val isPlaylist = (url.endsWith(".pls", ignoreCase = true) || url.endsWith(".m3u", ignoreCase = true)) &&
                !url.endsWith(".m3u8", ignoreCase = true) && !url.contains("playlist.m3u8", ignoreCase = true)
            if (isPlaylist) {
                playExecutor.execute {
                    val resolved = resolvePlaylist(url)
                    mainHandler.post {
                        if (playSeqHolder.get() != seq) return@post
                        currentActiveUrl = resolved ?: url
                        prepareAndPlay(p, currentActiveUrl!!, st)
                    }
                }
            } else {
                prepareAndPlay(p, url, st)
            }
        }
    }

    private fun prepareAndPlay(p: ExoPlayer, url: String, st: Station) {
        try {
            p.stop()
            p.setMediaItem(MediaItem.fromUri(url))
            p.prepare()
            p.play()
        } catch (e: Exception) {
            _state.value = PlaybackState(station = st, isPlaying = false, isBuffering = false, error = e.message)
        }
    }

    /** Resolve um .pls/.m3u para o primeiro link de áudio http(s). */
    private fun resolvePlaylist(url: String): String? {
        return runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 QonectaUnitPlus/0.7")
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val isPls = url.endsWith(".pls", ignoreCase = true)
            val line = body.lineSequence().firstOrNull { l ->
                val t = l.trim()
                if (isPls) t.startsWith("File1=", ignoreCase = true) else
                    t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)
            } ?: return@runCatching null
            val trimmed = line.trim()
            return@runCatching if (isPls) trimmed.substringAfter('=').trim() else trimmed
        }.getOrNull()
    }

    fun togglePlayPause() {
        mainHandler.post {
            val p = player ?: return@post
            if (p.isPlaying) {
                p.pause()
            } else {
                p.play()
            }
        }
    }

    fun next(context: Context) {
        if (currentQueue.isEmpty()) return
        val nextIdx = (currentIndex + 1) % currentQueue.size
        play(context, currentQueue, nextIdx)
    }

    fun previous(context: Context) {
        if (currentQueue.isEmpty()) return
        val prevIdx = if (currentIndex <= 0) currentQueue.lastIndex else currentIndex - 1
        play(context, currentQueue, prevIdx)
    }

    fun stopAndRelease() {
        mainHandler.post {
            val p = player
            player = null
            runCatching {
                p?.removeListener(playerListener)
                p?.stop()
                p?.release()
            }
            _state.value = PlaybackState()
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun ensurePlayer(appCtx: Context): ExoPlayer {
        player?.let { return it }
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val renderersFactory = DefaultRenderersFactory(appCtx).setEnableDecoderFallback(true)
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
            .setUserAgent("Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 QonectaUnitPlus/0.7")
        val dataSourceFactory = DefaultDataSource.Factory(appCtx, httpFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        return ExoPlayer.Builder(appCtx, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also {
                it.setWakeMode(C.WAKE_MODE_NETWORK)
                it.addListener(playerListener)
                player = it
            }
    }

    /** Consulta abierta a `radio-browser.info` por país o búsqueda libre. Ejecutar en hilo secundario. */
    fun fetchStations(countryCode: String, query: String = ""): List<Station> {
        val cleanQ = query.trim()
        val path = if (cleanQ.isNotEmpty()) {
            "/json/stations/byname/${URLEncoder.encode(cleanQ, "UTF-8")}?limit=150&order=clickcount&reverse=true&hidebroken=true"
        } else {
            "/json/stations/search?countrycode=${URLEncoder.encode(countryCode.uppercase(), "UTF-8")}&order=clickcount&reverse=true&hidebroken=true&limit=150"
        }
        lastFetchFromNetwork = false
        for (base in API_MIRRORS) {
            val url = base + path
            val body = UnitHttpBridge.get(url, timeoutMs = 7_000)
                ?: directHttpGet(url, 6_000)
            if (body != null) {
                val parsed = parseRadioBrowserJson(body)
                if (parsed.isNotEmpty()) {
                    lastFetchFromNetwork = true
                    return parsed
                }
            }
        }
        lastFetchFromNetwork = false
        return STARTER_STATIONS.filter {
            cleanQ.isEmpty() && it.country.equals(countryCode, ignoreCase = true) ||
                cleanQ.isNotEmpty() && (it.name.contains(cleanQ, ignoreCase = true) || it.tags.contains(cleanQ, ignoreCase = true))
        }.ifEmpty { STARTER_STATIONS }
    }

    /** HTTP direto com HttpURLConnection (fallback quando UnitHttpBridge não responde). */
    private fun directHttpGet(url: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "QonectaUnitPlus/0.7 (Leapmotor C10)")
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Accept-Encoding", "gzip")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val raw = conn.inputStream
            val stream = if ("gzip".equals(conn.contentEncoding, ignoreCase = true)) {
                GZIPInputStream(raw)
            } else raw
            val maxBytes = 4L * 1024L * 1024L
            val sb = StringBuilder()
            val buf = CharArray(8192)
            var totalChars = 0L
            java.io.BufferedReader(java.io.InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                while (totalChars < maxBytes) {
                    val read = reader.read(buf)
                    if (read <= 0) break
                    val allowed = minOf(read.toLong(), maxBytes - totalChars).toInt()
                    sb.append(buf, 0, allowed)
                    totalChars += allowed
                }
            }
            sb.toString()
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun parseRadioBrowserJson(json: String): List<Station> {
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Station>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val url = o.optString("url_resolved").ifBlank { o.optString("url") }.trim()
            if (name.isEmpty() || url.isEmpty() || !url.startsWith("http")) continue
            // stream.live.vc.bbcmedia.co.uk/bbc_radio_* devolve HTML em vez de áudio; ignora.
            if (url.contains("stream.live.vc.bbcmedia.co.uk/bbc_radio_")) continue
            // bbc_world_service e demais http(s) são mantidas.
            val key = name.lowercase()
            if (!seen.add(key)) continue
            out.add(
                Station(
                    id = o.optString("stationuuid", url),
                    name = name,
                    url = url,
                    country = o.optString("countrycode", ""),
                    tags = o.optString("tags").split(",").take(2).joinToString(" · ") { it.trim() },
                    favicon = o.optString("favicon").trim(),
                    bitrateKbps = o.optInt("bitrate", 128),
                ),
            )
        }
        return out
    }

    /**
     * Downloads the user's playlist and reads its stations. If the URL is itself a live HLS stream
     * (an .m3u8 with #EXT-X- tags), it becomes a single station. Run off the main thread.
     */
    fun fetchM3u(url: String): List<Station> {
        val body = UnitHttpBridge.get(url, timeoutMs = 15_000) ?: directHttpGet(url, 15_000) ?: return emptyList()
        if (body.contains("#EXT-X-")) {
            val name = url.substringAfterLast('/').substringBefore('?').ifBlank { url }
            return listOf(Station(id = url, name = name, url = url, country = "", tags = "M3U"))
        }
        return parseM3u(body)
    }

    /** Reads an extended or plain .m3u: `#EXTINF:-1 tvg-logo="…" group-title="…",Name` followed by the URL. */
    fun parseM3u(text: String): List<Station> {
        val out = ArrayList<Station>()
        val seen = HashSet<String>()
        var pendingName = ""
        var pendingLogo = ""
        var pendingGroup = ""
        for (raw in text.lineSequence()) {
            val line = raw.trim().removePrefix("﻿")
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingName = line.substringAfter(',', "").trim()
                    pendingLogo = M3U_ATTR_LOGO.find(line)?.groupValues?.get(1).orEmpty()
                    pendingGroup = M3U_ATTR_GROUP.find(line)?.groupValues?.get(1).orEmpty()
                }
                line.startsWith("#") -> Unit
                line.startsWith("http://", ignoreCase = true) || line.startsWith("https://", ignoreCase = true) -> {
                    if (seen.add(line)) {
                        val name = pendingName.ifBlank { line.substringAfterLast('/').substringBefore('?').ifBlank { line } }
                        out.add(Station(id = line, name = name, url = line, country = "", tags = pendingGroup.ifBlank { "M3U" }, favicon = pendingLogo))
                    }
                    pendingName = ""
                    pendingLogo = ""
                    pendingGroup = ""
                }
                else -> Unit
            }
        }
        return out
    }

    private val M3U_ATTR_LOGO = Regex("tvg-logo=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val M3U_ATTR_GROUP = Regex("group-title=\"([^\"]*)\"", RegexOption.IGNORE_CASE)

    fun loadFavorites(settings: Settings): List<Station> {
        val arr = runCatching { JSONArray(settings.radioFavoritesJson) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Station>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            val name = o.optString("name")
            if (url.isNotEmpty() && name.isNotEmpty()) {
                out.add(
                    Station(
                        id = o.optString("id", url),
                        name = name,
                        url = url,
                        country = o.optString("country", ""),
                        tags = o.optString("tags", ""),
                        favicon = o.optString("favicon", ""),
                        bitrateKbps = o.optInt("bitrate", 128),
                    ),
                )
            }
        }
        return out
    }

    fun toggleFavorite(settings: Settings, station: Station): Boolean {
        val cur = loadFavorites(settings).toMutableList()
        val idx = cur.indexOfFirst { it.url == station.url }
        val added = if (idx >= 0) {
            cur.removeAt(idx)
            false
        } else {
            cur.add(0, station)
            true
        }
        val arr = JSONArray()
        for (s in cur) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("url", s.url)
                    .put("country", s.country)
                    .put("tags", s.tags)
                    .put("favicon", s.favicon)
                    .put("bitrate", s.bitrateKbps),
            )
        }
        settings.radioFavoritesJson = arr.toString()
        return added
    }
}

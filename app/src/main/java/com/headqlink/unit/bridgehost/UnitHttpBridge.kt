package com.headqlink.unit.bridgehost

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.andrerinas.openheadunit.utils.AppLog
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Cliente HTTP unificado para Qonecta Unit+ con respaldo automático mediante el **puente de datos
 * de Qonecta Companion**:
 * - Si el coche tiene Internet validado (SIM / Wi-Fi propio), consulta directamente y solo usa
 *   Companion como respaldo si falla la conexión directa.
 * - Si el coche NO tiene salida a Internet pero Qonecta Companion está conectado (Wi-Fi Direct o
 *   Bluetooth RFCOMM), enruta inmediatamente la petición por los datos móviles del teléfono sin
 *   esperar timeouts muertos.
 */
object UnitHttpBridge {

    private const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 QonectaUnitPlus/0.7"
    private const val MAX_BODY_BYTES = 12L * 1024L * 1024L

    data class Response(
        val status: Int,
        val body: String,
        val viaCompanion: Boolean,
    )

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Detección pasiva (solo lectura) de si el coche tiene salida a Internet validada. */
    fun hasValidatedDirectInternet(): Boolean {
        val ctx = appContext ?: return true
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        }.getOrDefault(true)
    }

    fun get(
        urlStr: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 9_000,
        userAgent: String = DEFAULT_USER_AGENT,
    ): String? = request(
        urlStr = urlStr,
        method = "GET",
        body = null,
        contentType = null,
        headers = headers,
        timeoutMs = timeoutMs,
        userAgent = userAgent,
    )?.body

    fun request(
        urlStr: String,
        method: String = "GET",
        body: String? = null,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 9_000,
        userAgent: String = DEFAULT_USER_AGENT,
    ): Response? {
        val startedMs = android.os.SystemClock.elapsedRealtime()
        var via = "none"
        val res = requestRouted(urlStr, method, body, contentType, headers, timeoutMs, userAgent) { via = it }
        // Host only: the query string carries the driver's coordinates and destinations.
        val host = runCatching { URL(urlStr).host }.getOrDefault("?")
        val codeStr = if (res != null) "ok ${res.status} ${res.body.length}B" else "FAILED"
        AppLog.i(
            "[QU-Http] $method $host via=$via $codeStr " +
                "in ${android.os.SystemClock.elapsedRealtime() - startedMs} ms",
        )
        return res
    }

    private fun requestRouted(
        urlStr: String,
        method: String,
        body: String?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
        userAgent: String,
        onVia: (String) -> Unit,
    ): Response? {
        val tailnet = isTailnetUrl(urlStr)
        // #162: a Tailscale address (Home Assistant at 100.x.y.z) is only reachable through the phone, where Tailscale
        // runs: the car can't install it. That relay is needed, not a data saving, so it ignores the data settings.
        val proxyReady = CompanionBridgeHost.canProxyHttp || (tailnet && CompanionBridgeHost.isConnected)
        val directLikely = hasValidatedDirectInternet()

        // Phone first when the driver wants to spare the car's data plan, or when the car has no
        // working internet; the car's own connection stays as the fallback.
        val preferPhone = appContext?.let { com.andrerinas.openheadunit.utils.Settings(it).preferPhoneInternet } ?: true
        // With the phone's gateway up, "direct" already leaves through the phone and is far faster
        // than relaying the request over the bridge.
        val gatewayUp = PhoneInternetRoute.isActive
        if (!gatewayUp && (preferPhone || !directLikely || tailnet) && proxyReady) {
            onVia("companion")
            proxyViaCompanion(urlStr, method, body, contentType, headers, timeoutMs, userAgent)?.let { return it }
        }

        // Intento directo (por la pasarela del móvil si está activa)
        onVia(if (gatewayUp) "phone-gateway" else "direct")
        directRequest(urlStr, method, body, contentType, headers, timeoutMs, userAgent)?.let { return it }

        // Respaldo automático por Companion si falló el intento directo
        if (proxyReady) {
            onVia("direct>companion")
            proxyViaCompanion(urlStr, method, body, contentType, headers, timeoutMs, userAgent)?.let { return it }
        }
        return null
    }

    /** Tailscale address: 100.64.0.0/10 or a MagicDNS name (*.ts.net). */
    fun isTailnetUrl(urlStr: String): Boolean {
        val host = runCatching { URL(urlStr).host }.getOrNull()?.lowercase()?.trimEnd('.') ?: return false
        if (host.endsWith(".ts.net")) return true
        val p = host.split('.')
        if (p.size != 4) return false
        val a = p[0].toIntOrNull() ?: return false
        val b = p[1].toIntOrNull() ?: return false
        return a == 100 && b in 64..127 && p.drop(2).all { (it.toIntOrNull() ?: -1) in 0..255 }
    }

    private fun proxyViaCompanion(
        urlStr: String,
        method: String,
        body: String?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
        userAgent: String = DEFAULT_USER_AGENT,
    ): Response? {
        val uaHeaders = if (headers.containsKey("User-Agent")) headers else headers + ("User-Agent" to userAgent)
        val res = CompanionBridgeHost.httpFetch(
            url = urlStr,
            method = method,
            body = body,
            contentType = contentType,
            headers = uaHeaders,
            timeoutMs = timeoutMs.coerceIn(4_000, 25_000),
        ) ?: return null
        if (res.status !in 200..299 || res.body.isEmpty()) return null
        return Response(status = res.status, body = res.body, viaCompanion = true)
    }

    private fun directRequest(
        urlStr: String,
        method: String,
        body: String?,
        contentType: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
        userAgent: String = DEFAULT_USER_AGENT,
    ): Response? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method.uppercase().ifBlank { "GET" }
                instanceFollowRedirects = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Accept-Encoding", "gzip")
                if (!contentType.isNullOrBlank()) setRequestProperty("Content-Type", contentType)
                for ((k, v) in headers) setRequestProperty(k, v)
                if (!body.isNullOrEmpty() && requestMethod != "GET") {
                    doOutput = true
                    OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(body) }
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val raw = conn.inputStream
            val stream = if ("gzip".equals(conn.contentEncoding, ignoreCase = true)) {
                GZIPInputStream(raw)
            } else raw
            val sb = StringBuilder()
            val buf = CharArray(8192)
            var totalChars = 0L
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                while (totalChars < MAX_BODY_BYTES) {
                    val read = reader.read(buf)
                    if (read <= 0) break
                    val allowed = minOf(read.toLong(), MAX_BODY_BYTES - totalChars).toInt()
                    sb.append(buf, 0, allowed)
                    totalChars += allowed
                }
            }
            Response(status = code, body = sb.toString(), viaCompanion = false)
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Descarga línea a línea con límite seguro de bytes para evitar OutOfMemoryError en listas M3U grandes.
     * Devuelve `true` si pudo abrir el flujo (aunque el callback corte antes del final).
     */
    @Volatile var lastStreamStatus: Int? = null
        private set

    fun streamLines(
        urlStr: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15_000,
        maxBytes: Long = MAX_BODY_BYTES,
        userAgent: String = DEFAULT_USER_AGENT,
        onLine: (String) -> Boolean,
    ): Boolean {
        lastStreamStatus = null
        val proxyReady = CompanionBridgeHost.canProxyHttp
        val directLikely = hasValidatedDirectInternet()
        if (!directLikely && proxyReady) {
            proxyViaCompanion(urlStr, "GET", null, null, headers, timeoutMs, userAgent)?.let { res ->
                lastStreamStatus = res.status
                var acc = 0L
                for (line in res.body.lineSequence()) {
                    acc += line.length + 1
                    if (!onLine(line) || acc >= maxBytes) break
                }
                return true
            }
        }

        var conn: HttpURLConnection? = null
        val directOk = try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Accept-Encoding", "gzip")
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            val code = conn.responseCode
            lastStreamStatus = code
            if (code !in 200..299) {
                false
            } else {
                val raw = conn.inputStream
                val stream = if ("gzip".equals(conn.contentEncoding, ignoreCase = true)) {
                    GZIPInputStream(raw)
                } else raw
                var readBytes = 0L
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8), 16_384).use { reader ->
                    while (readBytes < maxBytes) {
                        val line = reader.readLine() ?: break
                        readBytes += line.length + 1L
                        if (!onLine(line)) break
                    }
                }
                true
            }
        } catch (_: Throwable) {
            false
        } finally {
            conn?.disconnect()
        }

        if (directOk) return true
        if (proxyReady) {
            proxyViaCompanion(urlStr, "GET", null, null, headers, timeoutMs, userAgent)?.let { res ->
                lastStreamStatus = res.status
                var acc = 0L
                for (line in res.body.lineSequence()) {
                    acc += line.length + 1
                    if (!onLine(line) || acc >= maxBytes) break
                }
                return true
            }
        }
        return false
    }
}

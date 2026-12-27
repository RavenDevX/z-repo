package eu.kanade.tachiyomi.animeextension.en.oneanime

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tiny localhost-only HTTP proxy that:
 * 1) Decodes FlixCloud's XOR-obfuscated `.m3u8` playlists into standard `#EXTM3U`
 *    while pointing segments and keys directly at upstream HTTPS URLs.
 * 2) Proxies FlixCloud subtitle tracks with required Origin/Referer headers
 *    (avoiding 404s when players omit headers) and retries `subtitle_fallback_host`.
 */
internal object M3u8Proxy {

    private const val MAX_ENTRIES = 64

    private data class StreamEntry(
        val pk: ByteArray,
        val headers: Headers,
        val allowedHost: String,
        val allowedSubHosts: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    )

    private val entries = LinkedHashMap<String, StreamEntry>(MAX_ENTRIES, 0.75f, true)

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val workers by lazy {
        Executors.newFixedThreadPool(8) { runnable ->
            Thread(runnable, "oneanime-m3u8-worker").apply { isDaemon = true }
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    private val startLock = Any()

    private val uriAttrRegex = Regex("""URI="([^"]+)"""")

    fun register(masterUrl: String, pk: ByteArray, headers: Headers): String {
        ensureStarted()
        val parsed = masterUrl.toHttpUrlOrNull() ?: error("Invalid master URL")
        val id = UUID.randomUUID().toString().replace("-", "")
        synchronized(entries) {
            entries[id] = StreamEntry(pk.copyOf(), headers, parsed.host.lowercase())
            while (entries.size > MAX_ENTRIES) {
                val eldest = entries.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                }
            }
        }
        return id
    }

    fun masterUrl(id: String, targetUrl: String): String = proxyUrl(id, targetUrl)

    fun registerSubtitle(id: String, subUrl: String, fallbackHost: String? = null): String {
        ensureStarted()
        val parsed = subUrl.toHttpUrlOrNull() ?: return subUrl
        val entry = synchronized(entries) { entries[id] } ?: return subUrl
        entry.allowedSubHosts.add(parsed.host.lowercase())

        val cleanFallbackHost = fallbackHost?.trim()?.lowercase()
            ?.removePrefix("https://")?.removePrefix("http://")?.substringBefore("/")
            ?.takeIf { it.isNotBlank() && it != parsed.host.lowercase() }

        val fallbackUrl = if (cleanFallbackHost != null) {
            entry.allowedSubHosts.add(cleanFallbackHost)
            parsed.newBuilder().host(cleanFallbackHost).build().toString()
        } else {
            null
        }

        val ext = parsed.encodedPath.substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("ass", "ssa", "srt", "vtt", "sup") } ?: "ass"
        val encU = URLEncoder.encode(subUrl, "UTF-8")
        val fbParam = if (fallbackUrl != null) "&fb=${URLEncoder.encode(fallbackUrl, "UTF-8")}" else ""
        return "http://127.0.0.1:$port/s/$id/sub.$ext?u=$encU$fbParam"
    }

    private fun proxyUrl(id: String, targetUrl: String): String {
        val encoded = URLEncoder.encode(targetUrl, "UTF-8")
        return "http://127.0.0.1:$port/p/$id?u=$encoded"
    }

    private fun ensureStarted() {
        if (port > 0 && serverSocket?.isClosed == false) return
        synchronized(startLock) {
            if (port > 0 && serverSocket?.isClosed == false) return
            val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            Thread({
                while (!ss.isClosed) {
                    try {
                        val sock = ss.accept()
                        workers.execute { handleClient(sock) }
                    } catch (_: Exception) {
                        if (ss.isClosed) break
                    }
                }
            }, "oneanime-m3u8-proxy").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { sock ->
                sock.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    send(sock, 400, "text/plain", ByteArray(0), true)
                    return
                }
                val method = parts[0].uppercase()
                val headOnly = method == "HEAD"
                if (method != "GET" && !headOnly) {
                    send(sock, 405, "text/plain", ByteArray(0), true)
                    return
                }

                val fullPath = parts[1]
                val path = fullPath.substringBefore('?')
                val query = fullPath.substringAfter('?', "")
                val queryParams = parseQuery(query)

                when {
                    path.startsWith("/p/") -> handlePlaylist(sock, path, queryParams, headOnly)
                    path.startsWith("/s/") -> handleSubtitle(sock, path, queryParams, headOnly)
                    else -> send(sock, 404, "text/plain", ByteArray(0), headOnly)
                }
            }
        } catch (_: IOException) {
            // Player aborted or closed the localhost socket during seek/track switch.
        }
    }

    private fun handlePlaylist(sock: Socket, path: String, queryParams: Map<String, String>, headOnly: Boolean) {
        val id = path.removePrefix("/p/").substringBefore('/')
        val entry = synchronized(entries) { entries[id] }
        if (entry == null) {
            send(sock, 404, "text/plain", ByteArray(0), headOnly)
            return
        }

        val rawTarget = queryParams["u"] ?: run {
            send(sock, 400, "text/plain", ByteArray(0), headOnly)
            return
        }

        val targetHttp = rawTarget.toHttpUrlOrNull()
        if (targetHttp == null || targetHttp.scheme != "https" || !isAllowedHost(targetHttp.host, entry.allowedHost)) {
            send(sock, 403, "text/plain", ByteArray(0), headOnly)
            return
        }

        val req = Request.Builder().url(targetHttp).headers(entry.headers).build()
        val bodyText = try {
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    send(sock, res.code, "text/plain", ByteArray(0), headOnly)
                    return
                }
                res.body?.string().orEmpty()
            }
        } catch (_: Exception) {
            send(sock, 502, "text/plain", ByteArray(0), headOnly)
            return
        }

        val decoded = decodePlaylist(bodyText, entry.pk)
        if (!decoded.startsWith("#EXTM3U")) {
            send(sock, 502, "text/plain", ByteArray(0), headOnly)
            return
        }

        val rewritten = rewritePlaylist(decoded, targetHttp, id)
        send(sock, 200, "application/vnd.apple.mpegurl", rewritten.toByteArray(Charsets.UTF_8), headOnly)
    }

    private fun handleSubtitle(sock: Socket, path: String, queryParams: Map<String, String>, headOnly: Boolean) {
        val id = path.removePrefix("/s/").substringBefore('/')
        val entry = synchronized(entries) { entries[id] }
        if (entry == null) {
            send(sock, 404, "text/plain", ByteArray(0), headOnly)
            return
        }

        val candidates = listOfNotNull(queryParams["u"], queryParams["fb"]).filter { it.isNotBlank() }
        if (candidates.isEmpty()) {
            send(sock, 400, "text/plain", ByteArray(0), headOnly)
            return
        }

        var lastStatus = 502
        for (candidate in candidates) {
            val targetHttp = candidate.toHttpUrlOrNull() ?: continue
            if (targetHttp.scheme != "https" || !entry.allowedSubHosts.contains(targetHttp.host.lowercase())) {
                if (lastStatus == 502) lastStatus = 403
                continue
            }

            val req = Request.Builder().url(targetHttp).headers(entry.headers).build()
            val result = try {
                httpClient.newCall(req).execute().use { res ->
                    if (res.isSuccessful) {
                        val bytes = res.body?.bytes() ?: ByteArray(0)
                        val ct = subtitleContentType(targetHttp.encodedPath, res.header("Content-Type"))
                        Triple(200, ct, bytes)
                    } else {
                        lastStatus = res.code
                        null
                    }
                }
            } catch (_: Exception) {
                lastStatus = 502
                null
            }

            if (result != null) {
                send(sock, result.first, result.second, result.third, headOnly)
                return
            }
        }

        send(sock, lastStatus, "text/plain", ByteArray(0), headOnly)
    }

    private fun subtitleContentType(encodedPath: String, upstreamCt: String?): String {
        val lower = encodedPath.lowercase()
        return when {
            lower.endsWith(".ass") || lower.endsWith(".ssa") -> "text/x-ssa; charset=utf-8"
            lower.endsWith(".srt") -> "application/x-subrip; charset=utf-8"
            lower.endsWith(".vtt") -> "text/vtt; charset=utf-8"
            !upstreamCt.isNullOrBlank() -> upstreamCt
            else -> "application/octet-stream"
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq)
            val value = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrNull() ?: continue
            out[key] = value
        }
        return out
    }

    private fun isAllowedHost(host: String, allowedHost: String): Boolean {
        val h = host.lowercase()
        return h == allowedHost || h == "flixcloud.cc" || h.endsWith(".flixcloud.cc")
    }

    private fun decodePlaylist(raw: String, pk: ByteArray): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("#EXTM3U")) return trimmed
        val bytes = try {
            OneAnime.decodeBase64(trimmed)
        } catch (_: Exception) {
            return trimmed
        }
        if (pk.isEmpty()) return String(bytes, Charsets.UTF_8)
        for (i in bytes.indices) {
            bytes[i] = (bytes[i].toInt() xor (pk[i % pk.size].toInt() and 0xFF)).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun rewritePlaylist(playlist: String, baseHttp: okhttp3.HttpUrl, id: String): String {
        val sb = StringBuilder(playlist.length + 256)
        for (line in playlist.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val out = when {
                trimmed.startsWith("#") -> {
                    uriAttrRegex.replace(trimmed) { match ->
                        val orig = match.groupValues[1]
                        val resolved = baseHttp.resolve(orig)
                        if (resolved == null) {
                            match.value
                        } else if (resolved.encodedPath.lowercase().endsWith(".m3u8")) {
                            """URI="${proxyUrl(id, resolved.toString())}""""
                        } else {
                            """URI="$resolved""""
                        }
                    }
                }
                else -> {
                    val resolved = baseHttp.resolve(trimmed)
                    if (resolved == null) {
                        trimmed
                    } else if (resolved.encodedPath.lowercase().endsWith(".m3u8")) {
                        proxyUrl(id, resolved.toString())
                    } else {
                        resolved.toString()
                    }
                }
            }
            sb.append(out).append('\n')
        }
        return sb.toString()
    }

    private fun send(socket: Socket, status: Int, contentType: String, body: ByteArray, headOnly: Boolean) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Bad Gateway"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            val out = socket.getOutputStream()
            out.write(header.toByteArray(Charsets.ISO_8859_1))
            if (!headOnly && body.isNotEmpty()) {
                out.write(body)
            }
            out.flush()
        } catch (_: IOException) {
            // Client closed connection before response finished writing.
        }
    }
}

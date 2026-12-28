package eu.kanade.tachiyomi.animeextension.en.anipm

import okhttp3.Headers
import okhttp3.HttpUrl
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
 * Tiny localhost-only HTTP proxy for AniPM's Beta Server HLS playlists:
 * 1) Fetches `.m3u8` playlists with required Referer/User-Agent headers (and no Origin)
 *    while following redirects (e.g. legacy path -> `-v2` path).
 * 2) Rewrites nested `.m3u8` URIs to stay on this proxy using the final post-redirect URL.
 * 3) Appends `?x=.mp4` to disguised image-extension segment URLs (`.png`, `.jpg`, `.webp`,
 *    `.gif`, etc.) so modern FFmpeg/mpv `allowed_segment_extensions` checks accept them.
 */
internal object BetaM3u8Proxy {

    private const val MAX_ENTRIES = 64

    private val disguisedExtensions = setOf(
        "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico", "svg", "tif", "tiff", "avif",
    )

    private data class StreamEntry(
        val headers: Headers,
        val allowedHosts: MutableSet<String> = ConcurrentHashMap.newKeySet(),
    )

    private val entries = LinkedHashMap<String, StreamEntry>(MAX_ENTRIES, 0.75f, true)

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val workers by lazy {
        Executors.newFixedThreadPool(8) { runnable ->
            Thread(runnable, "anipm-beta-m3u8-worker").apply { isDaemon = true }
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    private val startLock = Any()

    private val uriAttrRegex = Regex("""URI="([^"]+)"""")

    fun register(initialUrl: String, finalUrl: String, headers: Headers): String {
        ensureStarted()
        val finalParsed = finalUrl.toHttpUrlOrNull() ?: error("Invalid master URL")
        val id = UUID.randomUUID().toString().replace("-", "")
        val entry = StreamEntry(headers)
        entry.allowedHosts.add(finalParsed.host.lowercase())
        initialUrl.toHttpUrlOrNull()?.host?.lowercase()?.let { entry.allowedHosts.add(it) }
        synchronized(entries) {
            entries[id] = entry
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

    fun masterUrl(id: String, targetUrl: String): String = proxyUrl(id, targetUrl, "master.m3u8")

    private fun proxyUrl(id: String, targetUrl: String, fileName: String = "playlist.m3u8"): String {
        val encoded = URLEncoder.encode(targetUrl, "UTF-8")
        return "http://127.0.0.1:$port/p/$id/$fileName?u=$encoded"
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
            }, "anipm-beta-m3u8-proxy").apply {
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
        if (targetHttp == null || targetHttp.scheme != "https" || !entry.allowedHosts.contains(targetHttp.host.lowercase())) {
            send(sock, 403, "text/plain", ByteArray(0), headOnly)
            return
        }

        val req = Request.Builder().url(targetHttp).headers(entry.headers).build()
        val fetched = try {
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    send(sock, res.code, "text/plain", ByteArray(0), headOnly)
                    return
                }
                val finalUrl = res.request.url
                if (finalUrl.scheme == "https") {
                    entry.allowedHosts.add(finalUrl.host.lowercase())
                }
                finalUrl to res.body?.string().orEmpty()
            }
        } catch (_: Exception) {
            send(sock, 502, "text/plain", ByteArray(0), headOnly)
            return
        }

        val (finalHttp, rawBody) = fetched
        val bodyText = rawBody.trim()
        if (!bodyText.startsWith("#EXTM3U")) {
            send(sock, 502, "text/plain", ByteArray(0), headOnly)
            return
        }

        val rewritten = rewritePlaylist(bodyText, finalHttp, id)
        send(sock, 200, "application/vnd.apple.mpegurl", rewritten.toByteArray(Charsets.UTF_8), headOnly)
    }

    private fun rewritePlaylist(playlist: String, baseHttp: HttpUrl, id: String): String {
        val sb = StringBuilder(playlist.length + 256)
        for (line in playlist.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val out = if (trimmed.startsWith("#")) {
                uriAttrRegex.replace(trimmed) { match ->
                    val orig = match.groupValues[1]
                    val resolved = baseHttp.resolve(orig)
                    if (resolved == null) {
                        match.value
                    } else if (isPlaylistUrl(resolved)) {
                        """URI="${proxyUrl(id, resolved.toString())}""""
                    } else {
                        """URI="${normalizeSegmentUrl(resolved)}""""
                    }
                }
            } else {
                val resolved = baseHttp.resolve(trimmed)
                if (resolved == null) {
                    trimmed
                } else if (isPlaylistUrl(resolved)) {
                    proxyUrl(id, resolved.toString())
                } else {
                    normalizeSegmentUrl(resolved)
                }
            }
            sb.append(out).append('\n')
        }
        return sb.toString()
    }

    private fun isPlaylistUrl(url: HttpUrl): Boolean =
        url.encodedPath.lowercase().endsWith(".m3u8")

    private fun normalizeSegmentUrl(url: HttpUrl): String {
        val ext = url.encodedPath.substringAfterLast('.', "").lowercase()
        if (ext !in disguisedExtensions) return url.toString()
        return url.newBuilder()
            .addQueryParameter("x", ".mp4")
            .build()
            .toString()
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

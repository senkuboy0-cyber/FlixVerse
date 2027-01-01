package com.castletv

import android.util.Base64
import com.lagradost.cloudstream3.app
import okhttp3.Request
import okhttp3.Response
import org.brotli.dec.BrotliInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors

/**
 * Castle TS segments carry every language as its own AAC stream inside one file.
 * Media3 reads HLS TS by stream type, so it keeps only one AAC stream and the player
 * never shows the other languages (androidx/media#2634, judged "bad media").
 *
 * This local proxy serves the playlist and its segments with the PMT rewritten to list
 * only one chosen audio PID (other audio packets are dropped), so every language gets
 * its own playable link in the internal player. No external app is needed.
 *
 * For a title with several audio languages it also serves a master playlist
 * (masterUrl): the video variant and every language are separate renditions of one
 * m3u8, so the player's own audio picker switches languages. The variant keeps the
 * video packets, each rendition one language's audio packets.
 *
 * The proxy also transparently decodes Brotli: the CDN sometimes forces
 * "Content-Encoding: br" on cached playlists and ignores Accept-Encoding, and OkHttp
 * only decodes gzip itself. Decoding here keeps probe() and rewritePlaylist() readable.
 *
 * Brotli decoding is done by the bundled org.brotli.dec sources (MIT license, see
 * src/main/java/org/brotli/dec/LICENSE): the CloudStream gradle plugin only dexes the
 * plugin's own classes, so a jar dependency would be missing at runtime.
 */
object CastleAudioProxy {

    data class AudioStream(val pid: Int, val language: String?)

    private val AUDIO_TYPES = setOf(0x03, 0x04, 0x0F, 0x11, 0x81, 0x87)
    private const val PACKET = 188
    private const val IO_BUFFER_SIZE = 64 * 1024
    private const val MAX_PROBE_PACKETS = 128

    @Volatile
    var upstreamHeaders: Map<String, String> = emptyMap()  // set by CastleTvProvider.loadLinks

    @Volatile
    private var server: ServerSocket? = null

    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "CastleAudioProxy").apply { isDaemon = true }
    }

    // ===================== Public API =====================

    /** Local playlist URL that plays [playlistUrl] with only [audioPid] as its audio. */
    fun playlistUrl(playlistUrl: String, audioPid: Int): String =
        "http://127.0.0.1:${port()}/p/$audioPid/${encode(playlistUrl)}/index.m3u8"

    /**
     * Local master playlist URL for [playlistUrl] at [quality] (480/720/1080): one m3u8
     * that lists every audio language as an audio track next to the video variant.
     */
    fun masterUrl(playlistUrl: String, quality: Int): String =
        "http://127.0.0.1:${port()}/m/$quality/${encode(playlistUrl)}/master.m3u8"

    /**
     * Audio streams listed in the PMT of the first segment of [playlistUrl],
     * empty when the playlist or the segment cannot be read.
     * Never throws: a probing failure must never break loadLinks.
     */
    fun probe(playlistUrl: String): List<AudioStream> {
        return try {
            val playlist = fetch(playlistUrl).toString(Charsets.UTF_8)
            if (!looksLikePlaylist(playlist)) return emptyList()
            val first = playlist.lineSequence().map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return emptyList()
            val segmentUrl = URL(URL(playlistUrl), first).toString()
            probeSegmentStreams(segmentUrl)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    // ===================== Content decoding =====================

    /**
     * The CDN sometimes serves cached playlists with "Content-Encoding: br" and ignores
     * Accept-Encoding entirely; OkHttp only decodes gzip itself, so Brotli is decoded here.
     * Catches Throwable (not just Exception): if decoding ever fails at runtime the raw
     * bytes are returned instead of killing the caller with an Error.
     */
    fun decodeIfBrotli(data: ByteArray, contentEncoding: String?): ByteArray {
        if (contentEncoding?.lowercase()?.contains("br") != true) return data
        return try {
            BrotliInputStream(data.inputStream()).use { it.readBytes() }
        } catch (_: Throwable) {
            data
        }
    }

    /** True when the text looks like a usable HLS playlist. */
    fun looksLikePlaylist(text: String): Boolean =
        text.contains("#EXTM3U") || text.contains("#EXTINF")

    /** Response body stream with Brotli decoding when the CDN sent "Content-Encoding: br". */
    private fun decodedStream(res: Response, raw: InputStream): InputStream =
        if (res.header("Content-Encoding")?.lowercase()?.contains("br") == true) {
            try { BrotliInputStream(raw) } catch (_: Throwable) { raw }
        } else raw

    // ===================== Server =====================

    @Synchronized
    private fun port(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        pool.execute {
            while (!s.isClosed) {
                try {
                    val client = s.accept()
                    pool.execute { handle(client) }
                } catch (_: Exception) {
                }
            }
        }
        return s.localPort
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = 30_000
                socket.tcpNoDelay = true
                socket.sendBufferSize = IO_BUFFER_SIZE
                val path = readRequestPath(socket.getInputStream()) ?: return
                val out = socket.getOutputStream()
                // /p/{pid}/{url}/index.m3u8  /s/{pid}/{url}/seg.ts  /a/{pid}/{url}/index.m3u8
                // /v/{url}/index.m3u8  /m/{quality}/{url}/master.m3u8
                val parts = path.trimStart('/').split('/')
                if (parts.size < 3) return respond(out, 404, "text/plain", "Not found".toByteArray())
                val kind = parts[0]
                // pid is the audio pid on p/a/s, the quality on m, unused on v
                val pid: Int
                val target: String
                when (kind) {
                    "v" -> {
                        pid = 0
                        target = decode(parts[1])
                    }
                    "p", "a", "s" -> {
                        pid = parts[1].toIntOrNull() ?: return respond(out, 400, "text/plain", "Bad pid".toByteArray())
                        target = decode(parts[2])
                    }
                    "m" -> {
                        pid = parts[1].toIntOrNull() ?: return respond(out, 400, "text/plain", "Bad quality".toByteArray())
                        target = decode(parts[2])
                    }
                    else -> return respond(out, 404, "text/plain", "Not found".toByteArray())
                }
                when (kind) {
                    // One language: video and that audio muxed into the same segments
                    "p" -> respond(out, 200, "application/vnd.apple.mpegurl", rewritePlaylist(target, pid))
                    // Audio-only rendition of one language, for the master playlist
                    "a" -> respond(out, 200, "application/vnd.apple.mpegurl", rewritePlaylist(target, -pid))
                    // Video-only variant, for the master playlist
                    "v" -> respond(out, 200, "application/vnd.apple.mpegurl", rewritePlaylist(target, 0))
                    // Master playlist: every language as an audio track (pid holds the quality)
                    "m" -> respond(out, 200, "application/vnd.apple.mpegurl", masterPlaylist(pid, target))
                    // pid > 0 muxed, pid == 0 video only, pid < 0 audio only
                    "s" -> streamSegment(target, pid, out)
                    else -> respond(out, 404, "text/plain", "Not found".toByteArray())
                }
            } catch (e: Exception) {
                try {
                    respond(socket.getOutputStream(), 502, "text/plain", (e.message ?: "error").toByteArray())
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun readRequestPath(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (buf.size() < 16_384) {
            val b = input.read()
            if (b < 0) break
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
        }
        val firstLine = buf.toString("UTF-8").lineSequence().firstOrNull() ?: return null
        // GET /path HTTP/1.1
        return firstLine.split(' ').getOrNull(1)?.substringBefore('?')
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val status = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Bad Gateway"
        }
        val head = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    // ===================== Upstream =====================

    /** Fetch [url] and Brotli-decode the body when the CDN sent "Content-Encoding: br". */
    private fun fetch(url: String): ByteArray {
        val request = Request.Builder().url(url).apply {
            upstreamHeaders.forEach { (k, v) -> header(k, v) }
        }.build()
        app.baseClient.newCall(request).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}")
            return decodeIfBrotli(res.body?.bytes() ?: ByteArray(0), res.header("Content-Encoding"))
        }
    }

    /** Reads only the initial packets of a segment until the PMT is found, avoiding full segment download. */
    private fun probeSegmentStreams(url: String): List<AudioStream> {
        val request = Request.Builder().url(url).apply {
            upstreamHeaders.forEach { (k, v) -> header(k, v) }
        }.build()
        app.baseClient.newCall(request).execute().use { res ->
            if (!res.isSuccessful) return emptyList()
            val rawIn = res.body?.byteStream() ?: return emptyList()
            val input = BufferedInputStream(decodedStream(res, rawIn), IO_BUFFER_SIZE)
            val packet = ByteArray(PACKET)
            var pmtPid: Int? = null

            repeat(MAX_PROBE_PACKETS) {
                if (readFully(input, packet) < PACKET) return emptyList()
                if (u(packet, 0) == 0x47) {
                    val pid = pidOf(packet, 0)
                    if (pmtPid == null && pid == 0) {
                        pmtPid = findPmtPid(packet)
                    } else if (pmtPid != null && pid == pmtPid) {
                        val streams = parsePmtAudioStreams(packet, 0)
                        if (streams.isNotEmpty()) return streams
                    }
                }
            }
            return emptyList()
        }
    }

    /**
     * Streams and filters a TS segment on-the-fly with minimal memory allocation and low latency.
     * keepPid > 0: video plus that audio (muxed); keepPid == 0: video only;
     * keepPid < 0: only the -keepPid audio stream. A pid the PMT does not list disables filtering.
     */
    private fun streamSegment(url: String, keepPid: Int, rawOut: OutputStream) {
        val request = Request.Builder().url(url).apply {
            upstreamHeaders.forEach { (k, v) -> header(k, v) }
        }.build()
        app.baseClient.newCall(request).execute().use { res ->
            if (!res.isSuccessful) {
                respond(rawOut, 502, "text/plain", "HTTP ${res.code}".toByteArray())
                return
            }
            val rawIn = res.body?.byteStream() ?: return
            val input = BufferedInputStream(decodedStream(res, rawIn), IO_BUFFER_SIZE)
            val out = BufferedOutputStream(rawOut, IO_BUFFER_SIZE)

            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/mp2t\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray(Charsets.US_ASCII))

            val packet = ByteArray(PACKET)
            val lookahead = ByteArrayOutputStream(8 * PACKET)
            var pmtPid: Int? = null
            var audio: List<AudioStream> = emptyList()
            var videoPid: Int? = null
            var allPids: Set<Int> = emptySet()
            var packetsRead = 0

            // Buffer only until the first PMT packet is encountered (typically 2 packets = 376 bytes)
            while (packetsRead < MAX_PROBE_PACKETS) {
                val n = readFully(input, packet)
                if (n <= 0) break
                lookahead.write(packet, 0, n)
                packetsRead++
                if (n < PACKET) break

                if (u(packet, 0) == 0x47) {
                    val pid = pidOf(packet, 0)
                    if (pmtPid == null && pid == 0) {
                        pmtPid = findPmtPid(packet)
                    } else if (pmtPid != null && pid == pmtPid) {
                        val streams = parsePmtStreams(packet, 0)
                        if (streams.isNotEmpty()) {
                            audio = streams.audio()
                            videoPid = streams.firstOrNull { it.type in VIDEO_TYPES }?.pid
                            allPids = streams.map { it.pid }.toSet()
                            break
                        }
                    }
                }
            }

            val initialBytes = lookahead.toByteArray()
            if (pmtPid == null) pmtPid = findPmtPid(initialBytes)
            if (audio.isEmpty() && pmtPid != null) {
                val streams = streamsOf(initialBytes)
                audio = streams.audio()
                videoPid = streams.firstOrNull { it.type in VIDEO_TYPES }?.pid
                allPids = streams.map { it.pid }.toSet()
            }

            // Muxed keeps the video and drops the other audio streams (unchanged behaviour);
            // the master playlist's video-only and audio-only modes drop everything else.
            val drop: Set<Int> = when {
                keepPid > 0 && audio.any { it.pid == keepPid } ->
                    audio.asSequence().map { it.pid }.filter { it != keepPid }.toSet()
                keepPid == 0 && videoPid != null -> allPids - videoPid
                keepPid < 0 && audio.any { it.pid == -keepPid } -> allPids - setOf(-keepPid)
                else -> emptySet()
            }
            val shouldFilter = pmtPid != null && drop.isNotEmpty()
            val resolvedPmtPid = pmtPid ?: -1

            // Flush initial buffered packets
            if (initialBytes.isNotEmpty()) {
                if (shouldFilter) {
                    writeFilteredBuffer(initialBytes, resolvedPmtPid, drop, out)
                } else {
                    out.write(initialBytes)
                }
            }

            // Stream remaining packets directly to the player without extra allocations
            while (true) {
                val n = readFully(input, packet)
                if (n <= 0) break
                if (n < PACKET || !shouldFilter || u(packet, 0) != 0x47) {
                    out.write(packet, 0, n)
                    continue
                }
                val pid = pidOf(packet, 0)
                when {
                    pid in drop -> Unit
                    pid == resolvedPmtPid && isUnitStart(packet, 0) -> {
                        out.write(rewritePmtPacket(packet, 0, drop))
                    }
                    else -> out.write(packet, 0, PACKET)
                }
            }
            out.flush()
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun writeFilteredBuffer(b: ByteArray, pmt: Int, drop: Set<Int>, out: OutputStream) {
        var i = 0
        while (i + PACKET <= b.size) {
            if (u(b, i) != 0x47) {
                out.write(b, i, PACKET)
                i += PACKET
                continue
            }
            val pid = pidOf(b, i)
            when {
                pid in drop -> Unit
                pid == pmt && isUnitStart(b, i) -> out.write(rewritePmtPacket(b, i, drop))
                else -> out.write(b, i, PACKET)
            }
            i += PACKET
        }
        if (i < b.size) {
            out.write(b, i, b.size - i)
        }
    }

    private fun rewritePlaylist(playlistUrl: String, pid: Int): ByteArray {
        val port = port()
        val text = fetch(playlistUrl).toString(Charsets.UTF_8)
        if (!looksLikePlaylist(text)) throw IllegalStateException("Not an HLS playlist")
        val base = URL(playlistUrl)
        return text.lineSequence().joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) {
                line
            } else {
                val abs = URL(base, t).toString()
                "http://127.0.0.1:$port/s/$pid/${encode(abs)}/seg.ts"
            }
        }.toByteArray(Charsets.UTF_8)
    }

    private const val B64_FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

    private fun encode(s: String): String =
        Base64.encodeToString(s.toByteArray(Charsets.UTF_8), B64_FLAGS)

    private fun decode(s: String): String =
        String(Base64.decode(s, B64_FLAGS), Charsets.UTF_8)

    // ===================== MPEG-TS =====================

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun pidOf(b: ByteArray, i: Int) = ((u(b, i + 1) and 0x1F) shl 8) or u(b, i + 2)

    private fun isUnitStart(b: ByteArray, i: Int) = (u(b, i + 1) and 0x40) != 0

    /** Offset of the payload of the packet at [i], or -1 when it has none. */
    private fun payloadStart(b: ByteArray, i: Int): Int {
        val afc = (u(b, i + 3) shr 4) and 3
        if (afc == 0 || afc == 2) return -1
        val off = i + 4 + if (afc == 3) 1 + u(b, i + 4) else 0
        return if (off < i + PACKET) off else -1
    }

    /** Offset of the PSI section in the packet at [i] (after the pointer field), or -1. */
    private fun sectionStart(b: ByteArray, i: Int): Int {
        if (!isUnitStart(b, i)) return -1
        val o = payloadStart(b, i)
        if (o < 0) return -1
        val s = o + 1 + u(b, o)
        return if (s + 12 < i + PACKET) s else -1
    }

    private fun findPmtPid(b: ByteArray): Int? {
        var i = 0
        while (i + PACKET <= b.size) {
            if (u(b, i) == 0x47 && pidOf(b, i) == 0) {
                val s = sectionStart(b, i)
                if (s >= 0) {
                    val len = ((u(b, s + 1) and 0x0F) shl 8) or u(b, s + 2)
                    val end = minOf(s + 3 + len - 4, i + PACKET)
                    var j = s + 8
                    while (j + 4 <= end) {
                        val program = (u(b, j) shl 8) or u(b, j + 1)
                        if (program != 0) return ((u(b, j + 2) and 0x1F) shl 8) or u(b, j + 3)
                        j += 4
                    }
                }
            }
            i += PACKET
        }
        return null
    }

    /** One elementary stream declared in a PMT. */
    data class PmtStream(val pid: Int, val type: Int, val language: String?)

    private val VIDEO_TYPES = setOf(0x01, 0x02, 0x10, 0x1B, 0x24, 0x42)

    private fun List<PmtStream>.audio(): List<AudioStream> =
        filter { it.type in AUDIO_TYPES }.map { AudioStream(it.pid, it.language) }

    /** Every elementary stream of the PMT packet at [i], with its language descriptor when present. */
    private fun parsePmtStreams(b: ByteArray, i: Int): List<PmtStream> {
        val s = sectionStart(b, i)
        if (s < 0) return emptyList()
        val out = mutableListOf<PmtStream>()
        val len = ((u(b, s + 1) and 0x0F) shl 8) or u(b, s + 2)
        val pil = ((u(b, s + 10) and 0x0F) shl 8) or u(b, s + 11)
        val end = minOf(s + 3 + len - 4, i + PACKET)
        var j = s + 12 + pil
        while (j + 5 <= end) {
            val type = u(b, j)
            val pid = ((u(b, j + 1) and 0x1F) shl 8) or u(b, j + 2)
            val esLen = ((u(b, j + 3) and 0x0F) shl 8) or u(b, j + 4)
            var lang: String? = null
            var k = j + 5
            while (k + 2 <= j + 5 + esLen && k + 2 <= end) {
                val tag = u(b, k)
                val dl = u(b, k + 1)
                if (tag == 0x0A && dl >= 3 && k + 5 <= end) {
                    lang = String(b, k + 2, 3, Charsets.US_ASCII)
                }
                k += 2 + dl
            }
            out.add(PmtStream(pid, type, lang))
            j += 5 + esLen
        }
        return out
    }

    /** Every PMT stream found in the buffered packets of [b] (after the lookahead window). */
    private fun streamsOf(b: ByteArray): List<PmtStream> {
        val pmt = findPmtPid(b) ?: return emptyList()
        var i = 0
        while (i + PACKET <= b.size) {
            if (u(b, i) == 0x47 && pidOf(b, i) == pmt) {
                val out = parsePmtStreams(b, i)
                if (out.isNotEmpty()) return out
            }
            i += PACKET
        }
        return emptyList()
    }

    private fun parsePmtAudioStreams(b: ByteArray, i: Int): List<AudioStream> {
        val s = sectionStart(b, i)
        if (s < 0) return emptyList()
        val out = mutableListOf<AudioStream>()
        val len = ((u(b, s + 1) and 0x0F) shl 8) or u(b, s + 2)
        val pil = ((u(b, s + 10) and 0x0F) shl 8) or u(b, s + 11)
        val end = minOf(s + 3 + len - 4, i + PACKET)
        var j = s + 12 + pil
        while (j + 5 <= end) {
            val type = u(b, j)
            val pid = ((u(b, j + 1) and 0x1F) shl 8) or u(b, j + 2)
            val esLen = ((u(b, j + 3) and 0x0F) shl 8) or u(b, j + 4)
            var lang: String? = null
            var k = j + 5
            while (k + 2 <= j + 5 + esLen && k + 2 <= end) {
                val tag = u(b, k)
                val dl = u(b, k + 1)
                if (tag == 0x0A && dl >= 3 && k + 5 <= end) {
                    lang = String(b, k + 2, 3, Charsets.US_ASCII)
                }
                k += 2 + dl
            }
            if (type in AUDIO_TYPES) out.add(AudioStream(pid, lang))
            j += 5 + esLen
        }
        return out
    }

    private fun audioStreams(b: ByteArray): List<AudioStream> {
        val pmt = findPmtPid(b) ?: return emptyList()
        var i = 0
        while (i + PACKET <= b.size) {
            if (u(b, i) == 0x47 && pidOf(b, i) == pmt) {
                val out = parsePmtAudioStreams(b, i)
                if (out.isNotEmpty()) return out
            }
            i += PACKET
        }
        return emptyList()
    }

    /** Keep video and [keepPid] only: rewrite every PMT and drop packets of the other audio streams. */
    private fun filterSegment(b: ByteArray, keepPid: Int): ByteArray {
        val pmt = findPmtPid(b) ?: return b
        val audio = audioStreams(b)
        if (audio.none { it.pid == keepPid }) return b
        val drop = audio.map { it.pid }.filter { it != keepPid }.toSet()

        val out = ByteArrayOutputStream(b.size)
        writeFilteredBuffer(b, pmt, drop, out)
        return out.toByteArray()
    }

    private fun rewritePmtPacket(b: ByteArray, i: Int, drop: Set<Int>): ByteArray {
        val packet = if (i == 0 && b.size == PACKET) b else b.copyOfRange(i, i + PACKET)
        val s = sectionStart(packet, 0)
        if (s < 0) return packet
        val len = ((u(packet, s + 1) and 0x0F) shl 8) or u(packet, s + 2)
        if (s + 3 + len > PACKET) return packet // section spans packets: leave untouched
        val pil = ((u(packet, s + 10) and 0x0F) shl 8) or u(packet, s + 11)
        val end = s + 3 + len - 4

        val section = ByteArrayOutputStream()
        section.write(packet, s, 12 + pil)
        var j = s + 12 + pil
        while (j + 5 <= end) {
            val pid = ((u(packet, j + 1) and 0x1F) shl 8) or u(packet, j + 2)
            val esLen = ((u(packet, j + 3) and 0x0F) shl 8) or u(packet, j + 4)
            if (pid !in drop) section.write(packet, j, 5 + esLen)
            j += 5 + esLen
        }
        val sec = section.toByteArray()
        val newLen = sec.size - 3 + 4
        sec[1] = ((u(sec, 1) and 0xF0) or ((newLen shr 8) and 0x0F)).toByte()
        sec[2] = (newLen and 0xFF).toByte()
        val crc = crc32Mpeg(sec)

        val result = ByteArray(PACKET) { 0xFF.toByte() }
        System.arraycopy(packet, 0, result, 0, s)
        System.arraycopy(sec, 0, result, s, sec.size)
        val c = s + sec.size
        result[c] = (crc ushr 24).toByte()
        result[c + 1] = (crc ushr 16).toByte()
        result[c + 2] = (crc ushr 8).toByte()
        result[c + 3] = crc.toByte()
        return result
    }

    private fun crc32Mpeg(d: ByteArray): Int {
        var crc = -1
        for (byte in d) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and Int.MIN_VALUE) != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
        }
        return crc
    }

    // ===================== Master playlist =====================

    /**
     * Master playlist for [playlistUrl]: one video variant plus one audio rendition per
     * language, all served by this proxy from the same segments. When the languages
     * cannot be read the upstream playlist is passed through unchanged.
     */
    private fun masterPlaylist(quality: Int, playlistUrl: String): ByteArray {
        val port = port()
        val audio = try {
            probe(playlistUrl)
        } catch (_: Throwable) {
            emptyList()
        }
        if (audio.isEmpty()) return fetch(playlistUrl)
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
        audio.forEachIndexed { index, stream ->
            val name = languageName(stream.language, index)
            sb.append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"$name\"")
            stream.language?.lowercase()?.let { code ->
                sb.append(",LANGUAGE=\"${LANGUAGE_ISO[code] ?: code}\"")
            }
            sb.append(if (index == 0) ",DEFAULT=YES,AUTOSELECT=YES" else ",AUTOSELECT=YES")
            sb.append(",URI=\"http://127.0.0.1:$port/a/${stream.pid}/${encode(playlistUrl)}/index.m3u8\"\n")
        }
        sb.append("#EXT-X-STREAM-INF:BANDWIDTH=${bandwidthOf(quality)},RESOLUTION=${resolutionOf(quality)},AUDIO=\"audio\"\n")
        sb.append("http://127.0.0.1:$port/v/${encode(playlistUrl)}/index.m3u8\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun resolutionOf(quality: Int): String = when (quality) {
        1080 -> "1920x1080"
        720 -> "1280x720"
        else -> "854x480"
    }

    private fun bandwidthOf(quality: Int): Int = when (quality) {
        1080 -> 4_128_000
        720 -> 2_528_000
        else -> 1_328_000
    }

    /** ISO 639-2 (the PMT language descriptor) to ISO 639-1, for the m3u8 LANGUAGE attribute. */
    private val LANGUAGE_ISO = mapOf(
        "hin" to "hi", "tam" to "ta", "tel" to "te", "kan" to "kn", "mal" to "ml",
        "ben" to "bn", "mar" to "mr", "pan" to "pa", "guj" to "gu", "ori" to "or",
        "urd" to "ur", "eng" to "en", "kor" to "ko", "jpn" to "ja", "chi" to "zh",
        "zho" to "zh", "spa" to "es", "fre" to "fr", "fra" to "fr", "ger" to "de",
        "deu" to "de", "rus" to "ru", "por" to "pt", "tur" to "tr", "ara" to "ar",
        "tha" to "th", "ind" to "id", "ita" to "it",
    )

    // ===================== Language names =====================

    private val LANGUAGE_NAMES = mapOf(
        "hin" to "Hindi", "tam" to "Tamil", "tel" to "Telugu", "kan" to "Kannada",
        "mal" to "Malayalam", "ben" to "Bengali", "mar" to "Marathi", "pan" to "Punjabi",
        "guj" to "Gujarati", "ori" to "Odia", "urd" to "Urdu", "eng" to "English",
        "kor" to "Korean", "jpn" to "Japanese", "chi" to "Chinese", "zho" to "Chinese",
        "spa" to "Spanish", "fre" to "French", "fra" to "French", "ger" to "German",
        "deu" to "German", "rus" to "Russian", "por" to "Portuguese", "tur" to "Turkish",
        "ara" to "Arabic", "tha" to "Thai", "ind" to "Indonesian", "ita" to "Italian",
    )

    fun languageName(code: String?, index: Int): String =
        code?.lowercase()?.let { LANGUAGE_NAMES[it] ?: it.uppercase() } ?: "Audio ${index + 1}"
}

package app.gaday.downloader

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

/**
 * Spotify links on Android.
 *
 * spotDL (used by the Windows app) is a Python program and cannot run inside an Android app, so this is a smaller
 * version of the same idea: read the song details from Spotify's public embed page, find each song on YouTube Music
 * (matching by title, artist and length), download that audio as MP3 with yt-dlp, and write the Spotify title,
 * artists, album and cover art into the file.
 *
 * Nothing here depends on Android, so it can be tested on a normal JVM.
 */
object Spotify {
    class SpotifyException(message: String) : Exception(message)

    private val linkRe = Regex(
        "(?:https?://open\\.spotify\\.com/(?:intl-[a-z-]+/)?|spotify:)(track|album|playlist|artist)[/:]([A-Za-z0-9]{10,32})",
        RegexOption.IGNORE_CASE,
    )
    private val shortRe = Regex("^https?://(?:spotify\\.link|spotify\\.app\\.link)/\\S+$", RegexOption.IGNORE_CASE)
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    private const val NOT_READ = "Couldn't read that Spotify link. Check that it is a public track, album, playlist or artist, and that you are online."

    fun parse(text: String): Pair<String, String>? =
        linkRe.find(text)?.let { it.groupValues[1].lowercase() to it.groupValues[2] }

    fun isShort(text: String) = shortRe.containsMatchIn(text.trim())

    fun canonical(text: String): String {
        val (kind, id) = parse(text) ?: throw SpotifyException("That is not a Spotify link.")
        return "https://open.spotify.com/$kind/$id"
    }

    class Song(
        val title: String,
        val artists: List<String>,
        val album: String,
        val seconds: Int,
        val cover: String?,
        val trackNo: Int,
        val trackTotal: Int,
        var source: String? = null,
    ) {
        val artist: String get() = artists.firstOrNull().orEmpty()
        val label: String get() = if (artist.isBlank()) title else "$artist - $title"
    }

    class Listing(val kind: String, val title: String, val owner: String, val cover: String?, val songs: List<Song>)

    // ------------------------------------------------------------ reading a link

    /** Reads a link. [parseJson] turns JSON text into Map / List / String / Number values. */
    fun read(url: String, parseJson: (String) -> Any?): Listing {
        val (kind, id) = parse(url) ?: throw SpotifyException("That is not a Spotify link.")
        val html = try {
            String(httpGet("https://open.spotify.com/embed/$kind/$id", 3_000_000), Charsets.UTF_8)
        } catch (e: Exception) {
            throw SpotifyException(NOT_READ)
        }
        return parseEmbed(html, kind, parseJson)
    }

    /** spotify.link/... addresses are redirects to the real open.spotify.com address. */
    fun expandShort(url: String): String {
        try {
            val conn = open(url, 12_000)
            val finalUrl = conn.url.toString()
            parse(finalUrl)?.let { return "https://open.spotify.com/${it.first}/${it.second}" }
            val head = String(conn.inputStream.use { it.readNBytesCompat(40_000) }, Charsets.UTF_8)
            parse(head)?.let { return "https://open.spotify.com/${it.first}/${it.second}" }
        } catch (_: Exception) {
        }
        throw SpotifyException("Couldn't open that Spotify short link. Open it in Spotify and copy the full link instead.")
    }

    fun parseEmbed(html: String, kind: String, parseJson: (String) -> Any?): Listing {
        val json = Regex("<script[^>]*id=\"__NEXT_DATA__\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1) ?: throw SpotifyException(NOT_READ)
        val root = try { parseJson(json) } catch (e: Exception) { throw SpotifyException(NOT_READ) }
        val entity = path(root, "props", "pageProps", "state", "data", "entity") as? Map<*, *>
            ?: deepFind(root) { it.containsKey("trackList") || (it.containsKey("artists") && it.containsKey("duration")) }
            ?: throw SpotifyException(NOT_READ)

        val cover = coverOf(entity)
        val name = text(entity["name"]).ifBlank { text(entity["title"]) }
        if (kind == "track" || (!entity.containsKey("trackList") && entity.containsKey("artists"))) {
            val artists = (entity["artists"] as? List<*>)?.map { text((it as? Map<*, *>)?.get("name")) }
                ?.filter { it.isNotBlank() }.orEmpty()
                .ifEmpty { splitArtists(text(entity["subtitle"])) }
            if (name.isBlank()) throw SpotifyException(NOT_READ)
            val song = Song(name, artists, text((entity["album"] as? Map<*, *>)?.get("name")), seconds(entity["duration"]), cover, 1, 1)
            return Listing("track", name, artists.joinToString(", "), cover, listOf(song))
        }

        val rows = entity["trackList"] as? List<*> ?: throw SpotifyException(NOT_READ)
        val owner = clean(text(entity["subtitle"]))
        val songs = ArrayList<Song>()
        for (row in rows) {
            val r = row as? Map<*, *> ?: continue
            val title = text(r["title"]).ifBlank { text(r["name"]) }
            if (title.isBlank()) continue
            songs.add(Song(title, splitArtists(text(r["subtitle"])), if (kind == "artist") "" else name, seconds(r["duration"]), cover, 0, 0))
        }
        if (songs.isEmpty()) throw SpotifyException("That Spotify link has no songs that can be downloaded.")
        val numbered = songs.mapIndexed { i, s -> Song(s.title, s.artists, s.album, s.seconds, s.cover, i + 1, songs.size) }
        return Listing(kind, name, owner, cover, numbered)
    }

    // ---- small helpers for reading parsed JSON (Map / List / String / Number)

    private fun path(root: Any?, vararg keys: String): Any? {
        var cur = root
        for (k in keys) cur = (cur as? Map<*, *>)?.get(k) ?: return null
        return cur
    }

    private fun deepFind(node: Any?, depth: Int = 0, test: (Map<*, *>) -> Boolean): Map<*, *>? {
        if (depth > 8) return null
        when (node) {
            is Map<*, *> -> {
                if (test(node)) return node
                for (v in node.values) deepFind(v, depth + 1, test)?.let { return it }
            }
            is List<*> -> for (v in node) deepFind(v, depth + 1, test)?.let { return it }
        }
        return null
    }

    private fun text(v: Any?): String = if (v is String) v else ""
    private fun clean(s: String) = s.replace(' ', ' ').replace(Regex("\\s+"), " ").trim()
    /** The embed page gives lengths in milliseconds. */
    private fun seconds(v: Any?): Int = (((v as? Number)?.toDouble() ?: 0.0) / 1000.0).toInt()

    private fun splitArtists(s: String): List<String> = clean(s).split(Regex("\\s*,\\s*")).filter { it.isNotBlank() }

    private fun coverOf(entity: Map<*, *>): String? {
        val lists = listOf(
            path(entity, "coverArt", "sources"),
            path(entity, "visualIdentity", "image"),
            entity["images"],
        )
        for (l in lists) {
            val items = (l as? List<*>)?.mapNotNull { it as? Map<*, *> } ?: continue
            val best = items.maxByOrNull { ((it["width"] as? Number)?.toInt() ?: 0) * ((it["height"] as? Number)?.toInt() ?: 0) }
                ?: continue
            text(best["url"]).takeIf { it.startsWith("http") }?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------ finding the song on YouTube

    class Candidate(val url: String, val title: String, val channel: String, val seconds: Int)

    private val unwanted = listOf("live", "cover", "karaoke", "remix", "instrumental", "reaction", "slowed", "sped up",
        "nightcore", "8d", "reverb", "tutorial", "mashup")

    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /** Picks the search result that is most likely the song itself. Returns null when nothing looks right. */
    fun pickMatch(song: Song, candidates: List<Candidate>): Candidate? {
        val wantTitle = norm(song.title.substringBefore(" - ").substringBefore(" ("))
        val wantArtists = song.artists.map { norm(it) }.filter { it.isNotBlank() }
        val spotifyText = norm(song.title + " " + song.artists.joinToString(" "))
        var best: Candidate? = null
        var bestScore = Int.MIN_VALUE
        for (c in candidates) {
            val diff = if (song.seconds > 0 && c.seconds > 0) abs(song.seconds - c.seconds) else -1
            if (diff > 20) continue                                   // a different recording or a long video
            var score = when {
                diff in 0..3 -> 50
                diff in 4..8 -> 30
                diff in 9..20 -> 5
                else -> 0
            }
            val t = norm(c.title)
            val ch = norm(c.channel)
            if (wantTitle.isNotBlank() && t.contains(wantTitle)) score += 25
            if (wantArtists.any { t.contains(it) || ch.contains(it) }) score += 15
            if (c.channel.endsWith("- Topic", ignoreCase = true)) score += 20
            for (w in unwanted) {
                val word = Regex("\\b${Regex.escape(w)}\\b")
                val inVideo = word.containsMatchIn(t)
                val inSpotify = word.containsMatchIn(spotifyText)
                if (inVideo && !inSpotify) score -= 25          // a live, cover or karaoke version nobody asked for
                if (inVideo && inSpotify) score += 40           // the Spotify song is that version (a remix, a live recording)
            }
            if (score > bestScore) { bestScore = score; best = c }     // ties keep the earlier (more relevant) result
        }
        return best
    }

    /** The words to search for. */
    fun query(song: Song): String = (song.artists.take(2).joinToString(" ") + " " + song.title).trim()

    // ------------------------------------------------------------ writing ID3 tags into an MP3

    private fun syncsafe(n: Int) = byteArrayOf(((n shr 21) and 0x7f).toByte(), ((n shr 14) and 0x7f).toByte(), ((n shr 7) and 0x7f).toByte(), (n and 0x7f).toByte())
    private fun be32(n: Int) = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())

    private fun frame(id: String, data: ByteArray): ByteArray =
        id.toByteArray(Charsets.ISO_8859_1) + be32(data.size) + byteArrayOf(0, 0) + data

    private fun textFrame(id: String, value: String): ByteArray? {
        if (value.isBlank()) return null
        // encoding 1 = UTF-16 with a byte order mark, so every language works
        val data = byteArrayOf(1, 0xFF.toByte(), 0xFE.toByte()) + value.toByteArray(Charsets.UTF_16LE)
        return frame(id, data)
    }

    /** An ID3v2.3 tag with title, artists, album, track number and (when given) cover art. */
    fun id3Tag(song: Song, cover: ByteArray?): ByteArray {
        val body = ByteArrayOutputStream()
        textFrame("TIT2", song.title)?.let { body.write(it) }
        textFrame("TPE1", song.artists.joinToString("/"))?.let { body.write(it) }
        textFrame("TPE2", song.artist)?.let { body.write(it) }
        textFrame("TALB", song.album)?.let { body.write(it) }
        if (song.trackNo > 0) textFrame("TRCK", if (song.trackTotal > 0) "${song.trackNo}/${song.trackTotal}" else "${song.trackNo}")?.let { body.write(it) }
        if (cover != null && cover.size > 100) {
            val mime = if (cover.size > 3 && cover[0] == 0x89.toByte() && cover[1] == 0x50.toByte()) "image/png" else "image/jpeg"
            val pic = byteArrayOf(0) + mime.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0, 3, 0) + cover   // type 3 = front cover
            body.write(frame("APIC", pic))
        }
        val frames = body.toByteArray()
        return "ID3".toByteArray() + byteArrayOf(3, 0, 0) + syncsafe(frames.size) + frames
    }

    /** Replaces any ID3 tag at the start of the file with a new one. */
    fun writeTags(file: File, song: Song, cover: ByteArray?) {
        val bytes = file.readBytes()
        var start = 0
        if (bytes.size > 10 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
            val size = (bytes[6].toInt() and 0x7f shl 21) or (bytes[7].toInt() and 0x7f shl 14) or
                (bytes[8].toInt() and 0x7f shl 7) or (bytes[9].toInt() and 0x7f)
            start = 10 + size + (if (bytes[5].toInt() and 0x10 != 0) 10 else 0)
        }
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use { out ->
            out.write(id3Tag(song, cover))
            out.write(bytes, start.coerceAtMost(bytes.size), bytes.size - start.coerceAtMost(bytes.size))
        }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    // ------------------------------------------------------------ network

    private fun open(url: String, timeout: Int): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeout
        conn.readTimeout = timeout
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", UA)
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        return conn
    }

    fun httpGet(url: String, maxBytes: Int): ByteArray {
        val conn = open(url, 15_000)
        if (conn.responseCode !in 200..299) throw SpotifyException("HTTP ${conn.responseCode}")
        return conn.inputStream.use { it.readNBytesCompat(maxBytes) }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < max) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

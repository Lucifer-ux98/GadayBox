package app.gaday.downloader

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.WebResourceResponse
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Same API as the Flask server (app.py + downloads.py), so index.html works unchanged.
 * MainActivity forwards window.Android.request(...) calls to [handle].
 *
 * Download manager: history saved on the phone, a queue, pause / resume / retry / cancel,
 * several connections per file (aria2c), a speed limit, and finished files saved to
 * Downloads/Gaday downloader where the Library can open, share and delete them.
 */
class Backend(private val ctx: Context) {

    // ------------------------------------------------------------ jobs

    class Job(
        val id: String,
        val url: String,
        val title: String,
        val format: String,
        val quality: String,
        val isPlaylist: Boolean,
        val items: List<Int>?,
        @Volatile var total: Int,
        val sponsorblock: Boolean,
        val thumbnail: String?,
        val createdAt: Long,
    ) {
        @Volatile var status = "queued"
        @Volatile var progress = 0.0
        @Volatile var downloaded = 0L
        @Volatile var size = 0L
        @Volatile var speed = 0.0
        @Volatile var eta = -1L
        @Volatile var message = "Waiting"
        @Volatile var name: String? = null
        @Volatile var category: String? = null
        @Volatile var uris: List<String> = emptyList()
        @Volatile var mime: String? = null
        @Volatile var dmId = -1L
        @Volatile var finishedAt = 0L
        @Volatile var cleared = false
        @Volatile var stop: String? = null
        @Volatile var seeds = -1
        @Volatile var connections = 0
        @Volatile var spotify = false
        @Volatile var songs = JSONArray()
        @Volatile var skipped = 0

        val kind: String get() = when (format) {
            "mp3" -> "audio"
            "file" -> "file"
            "torrent" -> "torrent"
            else -> "video"
        }
        val isActive: Boolean get() = status == "queued" || status == "downloading" || status == "processing"

        fun toJson(full: Boolean): JSONObject {
            val o = JSONObject()
            o.put("id", id)
            o.put("url", url)
            o.put("title", title)
            o.put("thumbnail", thumbnail ?: JSONObject.NULL)
            o.put("format", format)
            o.put("quality", quality)
            o.put("kind", kind)
            o.put("is_playlist", isPlaylist)
            o.put("total", total)
            o.put("status", status)
            o.put("progress", progress)
            o.put("downloaded", downloaded)
            o.put("size", if (size > 0) size else JSONObject.NULL)
            o.put("speed", speed)
            o.put("eta", if (eta >= 0) eta else JSONObject.NULL)
            o.put("message", message)
            o.put("name", name ?: JSONObject.NULL)
            o.put("category", category ?: JSONObject.NULL)
            o.put("created_at", createdAt / 1000.0)
            o.put("finished_at", if (finishedAt > 0) finishedAt / 1000.0 else JSONObject.NULL)
            o.put("cleared", cleared)
            o.put("seeds", if (seeds >= 0) seeds else JSONObject.NULL)
            o.put("connections", connections)
            o.put("spotify", spotify)
            o.put("skipped", skipped)
            if (full) {
                o.put("songs", songs)
                o.put("items", if (items != null) JSONArray(items) else JSONObject.NULL)
                o.put("sponsorblock", sponsorblock)
                o.put("uris", JSONArray(uris))
                o.put("mime", mime ?: JSONObject.NULL)
                o.put("dm_id", dmId)
                o.put("created_ms", createdAt)
                o.put("finished_ms", finishedAt)
            }
            return o
        }

        companion object {
            fun fromJson(o: JSONObject): Job? = try {
                val rawItems = o.optJSONArray("items")
                val items = if (rawItems != null) (0 until rawItems.length()).map { rawItems.getInt(it) } else null
                val thumb = o.optString("thumbnail", "").takeIf { it.isNotBlank() && it != "null" }
                val job = Job(
                    o.getString("id"), o.getString("url"), o.optString("title", "Download"), o.optString("format", "mp4"),
                    o.optString("quality", ""), o.optBoolean("is_playlist"), items, o.optInt("total", 1),
                    o.optBoolean("sponsorblock"), thumb, o.optLong("created_ms", System.currentTimeMillis()),
                )
                job.status = o.optString("status", "paused")
                job.progress = o.optDouble("progress", 0.0)
                job.downloaded = o.optLong("downloaded", 0L)
                job.size = o.optLong("size", 0L)
                job.message = o.optString("message", "")
                job.name = o.optString("name", "").takeIf { it.isNotBlank() && it != "null" }
                job.category = o.optString("category", "").takeIf { it.isNotBlank() && it != "null" }
                val u = o.optJSONArray("uris")
                job.uris = if (u != null) (0 until u.length()).map { u.getString(it) } else emptyList()
                job.mime = o.optString("mime", "").takeIf { it.isNotBlank() && it != "null" }
                job.dmId = o.optLong("dm_id", -1L)
                job.finishedAt = o.optLong("finished_ms", 0L)
                job.cleared = o.optBoolean("cleared")
                job.spotify = o.optBoolean("spotify")
                job.skipped = o.optInt("skipped", 0)
                o.optJSONArray("songs")?.let { job.songs = it }
                job
            } catch (_: Exception) {
                null
            }
        }
    }

    private class Stopped : Exception("stopped")

    private val jobs = ConcurrentHashMap<String, Job>()
    private val root = File(ctx.filesDir, "downloads")
    private val historyFile = File(ctx.filesDir, "history.json")
    private val settingsFile = File(ctx.filesDir, "download-settings.json")
    private val pool = Executors.newCachedThreadPool()
    private val running = HashSet<String>()
    private val lock = Any()
    @Volatile private var dirty = false
    @Volatile private var aria2Ready = false
    private var settings = JSONObject()
        .put("connections", 8).put("speed_limit", 0).put("max_parallel", 3).put("sponsor_cut", false)

    var onActiveChanged: ((Boolean) -> Unit)? = null
    @Volatile private var lastActive = false

    fun hasActiveJobs(): Boolean = jobs.values.any { it.isActive }

    private fun notifyActive() {
        val now = hasActiveJobs()
        if (now != lastActive) {
            lastActive = now
            onActiveChanged?.invoke(now)
        }
    }

    private fun loadState() {
        try {
            if (settingsFile.isFile) {
                val s = JSONObject(settingsFile.readText())
                for (k in listOf("connections", "speed_limit", "max_parallel", "sponsor_cut")) {
                    if (s.has(k)) settings.put(k, s.get(k))
                }
            }
        } catch (_: Exception) {
        }
        try {
            if (historyFile.isFile) {
                val arr = JSONArray(historyFile.readText())
                for (i in 0 until arr.length()) {
                    val job = Job.fromJson(arr.optJSONObject(i) ?: continue) ?: continue
                    if (job.isActive) {
                        if (job.format == "file" && job.dmId >= 0) {
                            job.status = "queued"          // Android kept downloading it: watch it again
                        } else {
                            job.status = "paused"
                            job.message = "Paused when the app closed"
                        }
                        job.speed = 0.0
                        job.eta = -1
                    }
                    jobs[job.id] = job
                }
            }
        } catch (_: Exception) {
        }
        root.mkdirs()
        val keep = jobs.values.filter { it.status != "done" }.map { it.id }.toSet()
        root.listFiles()?.forEach { if (it.isDirectory && it.name !in keep) it.deleteRecursively() }
    }

    private fun saveHistory() {
        val arr = JSONArray()
        jobs.values.sortedBy { it.createdAt }.forEach { arr.put(it.toJson(true)) }
        dirty = false
        try {
            val tmp = File(historyFile.path + ".tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(historyFile)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ engine

    private val engineReady = CountDownLatch(1)
    private val updateDone = CountDownLatch(1)
    @Volatile private var engineError: String? = null

    /** Unpacks yt-dlp, Python, ffmpeg and aria2c (a few seconds on first launch), then tries to update yt-dlp. */
    fun startEngine() {
        loadState()

        thread(name = "engine-init") {
            try {
                YoutubeDL.getInstance().init(ctx)
                FFmpeg.getInstance().init(ctx)
            } catch (e: Throwable) {
                engineError = e.message ?: e.toString()
            }
            aria2Ready = initAria2c()
            engineReady.countDown()
            schedule()
            try {
                tryUpdateYtDlp()
            } finally {
                updateDone.countDown()
            }
        }

        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay({
            if (dirty) saveHistory()
        }, 2, 2, TimeUnit.SECONDS)
    }

    /** aria2c fetches several pieces of a file at once. Loaded by name, so a missing module can't break the app. */
    private fun initAria2c(): Boolean = try {
        val cls = Class.forName("com.yausername.aria2c.Aria2c")
        val inst = cls.getMethod("getInstance").invoke(null)
        cls.getMethod("init", Context::class.java).invoke(inst, ctx)
        true
    } catch (_: Throwable) {
        false
    }

    /** YouTube changes often and blocks old yt-dlp versions, so at every launch switch to yt-dlp's
     *  newest (nightly) build. Written with reflection so a small API change in the library can't
     *  break the build; failures are ignored. */
    private fun tryUpdateYtDlp() {
        try {
            val yd = YoutubeDL.getInstance()
            val two = yd.javaClass.methods.firstOrNull { it.name == "updateYoutubeDL" && it.parameterTypes.size == 2 }
            if (two != null) {
                val type = two.parameterTypes[1]
                val nightly: Any? = type.enumConstants?.firstOrNull { it.toString().contains("NIGHTLY", true) }
                    ?: runCatching { type.getField("NIGHTLY").get(null) }.getOrNull()
                    ?: runCatching { Class.forName(type.name + "\$NIGHTLY").getField("INSTANCE").get(null) }.getOrNull()
                if (nightly != null) {
                    two.invoke(yd, ctx, nightly)
                    return
                }
            }
            yd.javaClass.methods.firstOrNull { it.name == "updateYoutubeDL" && it.parameterTypes.size == 1 }
                ?.invoke(yd, ctx)
        } catch (_: Throwable) {
        }
    }

    /** Returns an error message if the engine failed to start, otherwise null. */
    private fun awaitEngine(): String? {
        engineReady.await(90, TimeUnit.SECONDS)
        engineError?.let { return it }
        if (engineReady.count > 0) return "The download engine is still starting. Try again in a moment."
        updateDone.await(45, TimeUnit.SECONDS)   // a fresh yt-dlp matters for YouTube
        return null
    }

    /** Lets yt-dlp solve YouTube's JavaScript challenges (QuickJS ships with the library). */
    private fun addEngineOptions(r: YoutubeDLRequest) {
        r.addOption("--js-runtimes", "quickjs")
        r.addOption("--remote-components", "ejs:github")
    }

    /** If the bundled yt-dlp is too old to know the engine options, retry without them. */
    private fun <T> withEngineFallback(block: (Boolean) -> T): T =
        try {
            block(true)
        } catch (e: Exception) {
            val m = (e.message ?: "").lowercase()
            if ("no such option" in m || "unrecognized arguments" in m) block(false) else throw e
        }

    // ------------------------------------------------------------ routing

    private fun ok(): Pair<Int, String> = 200 to JSONObject().put("ok", true).toString()

    fun handle(method: String, fullPath: String, bodyText: String): Pair<Int, String> {
        return try {
            val body = if (bodyText.isBlank()) JSONObject() else JSONObject(bodyText)
            val path = fullPath.substringBefore('?')
            val query = fullPath.substringAfter('?', "")
            val actionMatch = Regex("^/api/jobs/([\\w-]+)/(\\w+)$").find(path)
            when {
                method == "GET" && path == "/api/health" -> 200 to health()
                method == "GET" && path == "/api/jobs" -> 200 to listJobs()
                method == "GET" && path == "/api/settings" -> 200 to settingsJson()
                method == "POST" && path == "/api/settings" -> updateSettings(body)
                method == "POST" && path == "/api/info" -> info(body)
                method == "POST" && path == "/api/torrent/files" -> torrentFiles(body)
                method == "POST" && path == "/api/search" -> search(body)
                method == "POST" && path == "/api/preview" -> preview(body)
                method == "POST" && path == "/api/preview-file" -> previewFile(body)
                method == "POST" && path == "/api/preview-file/clear" -> { clearPreviewFiles(); ok() }
                method == "POST" && path == "/api/open" -> openExternal(body)
                method == "POST" && path == "/api/download" -> download(body)
                method == "POST" && path.startsWith("/api/jobs-all/") -> allAction(path.removePrefix("/api/jobs-all/"))
                method == "POST" && actionMatch != null -> jobAction(actionMatch.groupValues[1], actionMatch.groupValues[2])
                method == "DELETE" && path.startsWith("/api/jobs/") -> removeJob(path.removePrefix("/api/jobs/"), query.contains("file=1"))
                else -> 404 to error("Not found.")
            }
        } catch (e: Throwable) {
            500 to error(cleanError(e))
        }
    }

    private fun error(msg: String) = JSONObject().put("error", msg).toString()

    private fun health(): String = JSONObject()
        .put("ytdlp", "")
        .put("engine", "yt-dlp on this phone")
        .put("ffmpeg", true)
        .put("js_runtime", true)
        .put("platform", "android")
        .put("torrents", aria2Ready)
        .put("spotify", true)
        .toString()

    private fun listJobs(): String {
        val arr = JSONArray()
        jobs.values.sortedByDescending { it.createdAt }.forEach { arr.put(it.toJson(false)) }
        return arr.toString()
    }

    private fun settingsJson(): String = JSONObject(settings.toString())
        .put("desktop", false)
        .put("library_dir", "Download/Gaday downloader")
        .put("multi_connection", aria2Ready)
        .toString()

    private fun updateSettings(b: JSONObject): Pair<Int, String> {
        synchronized(lock) {
            if (b.has("connections")) settings.put("connections", b.optInt("connections", 8).coerceIn(1, 16))
            if (b.has("speed_limit")) settings.put("speed_limit", b.optLong("speed_limit", 0L).coerceAtLeast(0L))
            if (b.has("max_parallel")) settings.put("max_parallel", b.optInt("max_parallel", 3).coerceIn(1, 6))
            if (b.has("sponsor_cut")) settings.put("sponsor_cut", b.optBoolean("sponsor_cut"))
            try {
                settingsFile.writeText(settings.toString())
            } catch (_: Exception) {
            }
        }
        schedule()
        return 200 to settingsJson()
    }

    // ------------------------------------------------------------ info

    private val urlRe = Regex("^https?://", RegexOption.IGNORE_CASE)

    private fun info(body: JSONObject): Pair<Int, String> {
        val url = body.optString("url").trim()
        val onlyVideo = body.optBoolean("only_video")
        if (Spotify.parse(url) != null || Spotify.isShort(url)) return spotifyInfo(url)
        if (magnetRe.containsMatchIn(url)) return 200 to torrentInfo(url).toString()
        if (url.lowercase().startsWith("magnet:")) return 400 to error("That magnet link is incomplete. Copy the whole link and try again.")
        if (!urlRe.containsMatchIn(url)) {
            return 400 to error("Paste a full link that starts with http://, https:// or magnet:")
        }
        if (Regex("\\.torrent(\\?|#|$)", RegexOption.IGNORE_CASE).containsMatchIn(url)) return 200 to torrentInfo(url).toString()
        awaitEngine()?.let { return 503 to error(it) }

        val out = try {
            withEngineFallback { engine ->
                val r = YoutubeDLRequest(url)
                r.addOption("--dump-single-json")
                r.addOption("--flat-playlist")
                r.addOption("--skip-download")
                r.addOption("--no-warnings")
                r.addOption("--socket-timeout", "20")
                if (onlyVideo) r.addOption("--no-playlist")
                if (engine) addEngineOptions(r)
                YoutubeDL.getInstance().execute(r).out
            }
        } catch (e: Exception) {
            directFileInfo(url)?.let { return 200 to it.toString() }
            return 422 to error(cleanError(e))
        }

        val line = out.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") }
            ?: return 422 to error("Couldn't read anything from that link.")
        val meta = JSONObject(line)
        // yt-dlp reports any link that isn't a web page as a "direct" video; plain files go the file way
        if (meta.optBoolean("direct") && categoryOf("x." + meta.optString("ext", "")) == "other") {
            directFileInfo(url)?.let { return 200 to it.toString() }
        }
        val videoAndList = Regex("[?&]v=|youtu\\.be/").containsMatchIn(url) && url.contains("list=")

        if (meta.optString("_type") == "playlist") {
            val raw = meta.optJSONArray("entries") ?: JSONArray()
            val entries = JSONArray()
            for (i in 0 until raw.length()) {
                val e = raw.optJSONObject(i) ?: continue
                entries.put(
                    JSONObject()
                        .put("index", i + 1)
                        .put("title", e.optString("title").ifBlank { "Video ${i + 1}" })
                        .put("duration", humanDuration(e.optDouble("duration", 0.0)))
                )
            }
            val thumb = pickThumb(meta) ?: pickThumb(raw.optJSONObject(0))
            return 200 to JSONObject()
                .put("kind", "playlist")
                .put("title", meta.optString("title").ifBlank { "Playlist" })
                .put("uploader", uploader(meta))
                .put("thumbnail", thumb ?: JSONObject.NULL)
                .put("count", entries.length())
                .put("entries", entries)
                .put("video_and_list", videoAndList)
                .put("heights", JSONArray())
                .toString()
        }

        val heights = sortedSetOf<Int>(compareByDescending<Int> { it })
        meta.optJSONArray("formats")?.let { formats ->
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val h = f.optInt("height", 0)
                val vcodec = f.optString("vcodec", "none")
                if (h > 0 && vcodec != "none" && vcodec != "null") heights.add(h)
            }
        }
        return 200 to JSONObject()
            .put("kind", "video")
            .put("title", meta.optString("title").ifBlank { "Untitled" })
            .put("uploader", uploader(meta))
            .put("thumbnail", pickThumb(meta) ?: JSONObject.NULL)
            .put("duration", humanDuration(meta.optDouble("duration", 0.0)))
            .put("heights", JSONArray(heights.toList()))
            .put("video_and_list", false)
            .toString()
    }

    private fun uploader(o: JSONObject): String =
        o.optString("uploader").ifBlank { o.optString("channel") }.let { if (it == "null") "" else it }

    private fun pickThumb(o: JSONObject?): String? {
        if (o == null) return null
        val single = o.optString("thumbnail")
        if (single.isNotBlank() && single != "null") return single
        val list = o.optJSONArray("thumbnails") ?: return null
        for (i in list.length() - 1 downTo 0) {
            val u = list.optJSONObject(i)?.optString("url")
            if (!u.isNullOrBlank()) return u
        }
        return null
    }

    private fun humanDuration(seconds: Double): String {
        if (seconds.isNaN() || seconds <= 0) return ""
        val s = seconds.toInt()
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    // ------------------------------------------------------------ search

    private fun humanViews(n: Long): String {
        if (n <= 0) return ""
        return when {
            n >= 1_000_000_000 -> "%.1fB views".format(n / 1e9).replace(".0B", "B")
            n >= 1_000_000 -> "%.1fM views".format(n / 1e6).replace(".0M", "M")
            n >= 1_000 -> "%.1fK views".format(n / 1e3).replace(".0K", "K")
            else -> "$n views"
        }
    }

    private fun search(body: JSONObject): Pair<Int, String> {
        val query = body.optString("query").trim()
        val count = body.optInt("count", 12).coerceIn(1, 120)
        if (query.isEmpty()) return 400 to error("Type something to search for.")
        awaitEngine()?.let { return 503 to error(it) }

        val out = try {
            withEngineFallback { engine ->
                val r = YoutubeDLRequest("ytsearch$count:$query")
                r.addOption("--dump-single-json")
                r.addOption("--flat-playlist")
                r.addOption("--skip-download")
                r.addOption("--no-warnings")
                r.addOption("--socket-timeout", "20")
                if (engine) addEngineOptions(r)
                YoutubeDL.getInstance().execute(r).out
            }
        } catch (e: Exception) {
            return 422 to error(cleanError(e))
        }

        val line = out.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") }
            ?: return 422 to error("Couldn't read the search results.")
        val raw = JSONObject(line).optJSONArray("entries") ?: JSONArray()
        val results = JSONArray()
        for (i in 0 until raw.length()) {
            val e = raw.optJSONObject(i) ?: continue
            val vid = e.optString("id")
            var url = e.optString("url")
            if (!url.startsWith("http")) {
                if (vid.isBlank()) continue
                url = "https://www.youtube.com/watch?v=$vid"
            }
            val thumb = pickThumb(e) ?: if (vid.isNotBlank()) "https://i.ytimg.com/vi/$vid/mqdefault.jpg" else null
            results.put(
                JSONObject()
                    .put("url", url)
                    .put("title", e.optString("title").ifBlank { "Untitled" })
                    .put("channel", uploader(e))
                    .put("duration", humanDuration(e.optDouble("duration", 0.0)))
                    .put("views", humanViews(e.optLong("view_count", 0L)))
                    .put("thumbnail", thumb ?: JSONObject.NULL)
            )
        }
        if (results.length() == 0) return 404 to error("No videos found. Try different words.")
        return 200 to JSONObject().put("query", query).put("results", results).toString()
    }

    // ------------------------------------------------------------ the app's own player
    // Used when you pick it, and when YouTube's own player refuses a video. It finds YouTube's picture and sound
    // streams (they have no ads in them); the page plays and syncs them and offers a quality menu.

    class StreamItem(val url: String, val headers: Map<String, String>, val mime: String) {
        @Volatile var size: Long = 0
        val expires: Long = System.currentTimeMillis() + 3_600_000L
    }

    private class Fmt(
        val url: String, val height: Int, val vcodec: String, val acodec: String,
        val ext: String, val abr: Double, val headers: Map<String, String>,
    )

    private val streams = ConcurrentHashMap<String, StreamItem>()
    private val upstreamChunk = 8L * 1024 * 1024       // YouTube throttles open-ended downloads, so ask for pieces

    private val previewClients: List<String?> = listOf(
        null,
        "youtube:player_client=default,-android_sdkless",
        "youtube:player_client=android",
        "youtube:player_client=web_embedded",
        "youtube:player_client=visionos,web_embedded,mweb",
    )

    private fun isNone(c: String) = c.isEmpty() || c == "none" || c == "null"

    private fun JSONObject.str(key: String): String {
        val v = optString(key, "")
        return if (v == "null") "" else v
    }

    private fun headersOf(o: JSONObject?): Map<String, String> {
        if (o == null) return emptyMap()
        val m = mutableMapOf<String, String>()
        o.keys().forEach { k -> m[k] = o.optString(k) }
        return m
    }

    private fun parseFormats(meta: JSONObject): List<Fmt> {
        val topHeaders = headersOf(meta.optJSONObject("http_headers"))
        val arr = meta.optJSONArray("formats") ?: return emptyList()
        val out = mutableListOf<Fmt>()
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val url = f.str("url")
            val protocol = f.str("protocol")
            if (!url.startsWith("http") || (protocol != "https" && protocol != "http")) continue
            val own = headersOf(f.optJSONObject("http_headers"))
            out += Fmt(url, f.optInt("height", 0), f.str("vcodec"), f.str("acodec"), f.str("ext"),
                f.optDouble("abr", 0.0), if (own.isEmpty()) topHeaders else own)
        }
        return out
    }

    private fun register(f: Fmt): String {
        val now = System.currentTimeMillis()
        if (streams.size > 400) streams.entries.removeIf { it.value.expires < now }
        val token = UUID.randomUUID().toString().replace("-", "")
        val kind = if (isNone(f.vcodec)) "audio" else "video"
        val ext = if (f.ext == "m4a") "mp4" else f.ext.ifEmpty { "mp4" }
        streams[token] = StreamItem(f.url, f.headers, "$kind/$ext")
        return token
    }

    private fun codecRank(f: Fmt): Int {
        val v = f.vcodec.lowercase()
        return when {
            v.startsWith("avc1") -> 3
            v.startsWith("vp09") || v.startsWith("vp9") -> 2
            else -> 1
        }
    }

    private fun buildQualities(meta: JSONObject): JSONArray {
        val fmts = parseFormats(meta)
        val progressive = fmts.filter { it.height in 1..1080 && !isNone(it.vcodec) && !isNone(it.acodec) }
            .associateBy { it.height }
        val audio = fmts.filter { isNone(it.vcodec) && !isNone(it.acodec) }
            .maxByOrNull { (if (it.ext == "m4a") 1000.0 else 0.0) + minOf(it.abr, 160.0) }
        val audioToken = audio?.let { register(it) }

        val videoOnly = mutableMapOf<Int, Fmt>()
        for (f in fmts) {
            if (f.height in 1..1080 && !isNone(f.vcodec) && isNone(f.acodec)) {
                val cur = videoOnly[f.height]
                if (cur == null || codecRank(f) > codecRank(cur)) videoOnly[f.height] = f
            }
        }

        val result = JSONArray()
        for (h in (progressive.keys + videoOnly.keys).toSortedSet()) {
            val entry = JSONObject().put("height", h).put("label", "${h}p")
            val prog = progressive[h]
            if (prog != null) {                                   // one file with sound: nothing to sync
                entry.put("video", "/stream/" + register(prog)).put("audio", JSONObject.NULL)
            } else if (audioToken != null) {
                entry.put("video", "/stream/" + register(videoOnly.getValue(h))).put("audio", "/stream/$audioToken")
            } else {
                continue
            }
            result.put(entry)
        }
        return result
    }

    private fun openConn(item: StreamItem, range: String?): HttpURLConnection {
        val c = URL(item.url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        item.headers.forEach { (k, v) -> if (!k.equals("accept-encoding", true)) c.setRequestProperty(k, v) }
        if (range != null) c.setRequestProperty("Range", range)
        return c
    }

    /** Total size of a stream, found by asking for its first two bytes. Also proves the stream opens. */
    private fun streamSize(item: StreamItem): Long {
        if (item.size > 0) return item.size
        return try {
            val c = openConn(item, "bytes=0-1")
            val code = c.responseCode
            var total = 0L
            val cr = c.getHeaderField("Content-Range")
            if (code == 206 && cr != null && cr.contains("/")) {
                total = cr.substringAfterLast("/").toLongOrNull() ?: 0L
            } else if (code == 200) {
                total = c.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
            }
            c.disconnect()
            item.size = total
            total
        } catch (_: Exception) {
            0L
        }
    }

    private fun preview(body: JSONObject): Pair<Int, String> {
        val url = body.optString("url").trim()
        if (!urlRe.containsMatchIn(url)) return 400 to error("Invalid link.")
        awaitEngine()?.let { return 503 to error(it) }

        var lastError: Exception? = null
        for (clients in previewClients) {
            try {
                val out = withEngineFallback { engine ->
                    val r = YoutubeDLRequest(url)
                    r.addOption("--dump-single-json")
                    r.addOption("--no-playlist")
                    r.addOption("--skip-download")
                    r.addOption("--no-warnings")
                    r.addOption("--socket-timeout", "20")
                    if (engine) addEngineOptions(r)
                    if (clients != null) r.addOption("--extractor-args", clients)
                    YoutubeDL.getInstance().execute(r).out
                }
                val line = out.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") } ?: continue
                val meta = JSONObject(line)
                val qualities = buildQualities(meta)
                if (qualities.length() == 0) {
                    lastError = RuntimeException("No playable stream found.")
                    continue
                }
                // make sure YouTube really hands out the streams of the middle quality before offering them
                val probe = qualities.getJSONObject(minOf(1, qualities.length() - 1))
                val tokens = listOf(probe.optString("video"), probe.optString("audio"))
                    .filter { it.startsWith("/stream/") }.map { it.removePrefix("/stream/") }
                if (!tokens.all { t -> (streams[t]?.let { streamSize(it) } ?: 0L) > 0L }) {
                    lastError = RuntimeException("The stream was refused (HTTP 403).")
                    continue
                }
                return 200 to JSONObject()
                    .put("id", meta.str("id"))
                    .put("title", meta.str("title"))
                    .put("duration", meta.optDouble("duration", 0.0))
                    .put("qualities", qualities)
                    .toString()
            } catch (e: Exception) {
                lastError = e
            }
        }
        return 422 to error(cleanError(lastError ?: RuntimeException("No playable stream found.")))
    }

    // ------------------------------------------------------------ last-resort player: a temporary low-quality copy

    // Lives in the app's private cache folder: gallery, file managers and other apps cannot see it.
    // It is deleted when the player closes, when another video starts, when the app closes and at the next launch.
    private val previewDir = File(ctx.cacheDir, "preview")
    private val previewProcess = "gaday-preview"

    @Volatile private var previewGen = 0
    init { wipePreview() }                // leftovers of a run that was killed

    private fun wipePreview() {
        try { YoutubeDL.getInstance().destroyProcessById(previewProcess) } catch (_: Throwable) {}
        previewDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    /** Stops a running copy and deletes the file. */
    fun clearPreviewFiles() {
        previewGen++
        wipePreview()
    }

    /** For videos that neither YouTube's player nor streaming can play: download the lowest quality quietly and play that. */
    private fun previewFile(body: JSONObject): Pair<Int, String> {
        val url = body.optString("url").trim()
        if (!urlRe.containsMatchIn(url)) return 400 to error("Invalid link.")
        awaitEngine()?.let { return 503 to error(it) }
        val gen = ++previewGen
        wipePreview()
        previewDir.mkdirs()

        var lastError: Exception? = null
        for (clients in previewClients) {
            if (gen != previewGen) return 499 to error("Cancelled.")      // the player was closed meanwhile
            try {
                withEngineFallback { engine ->
                    val r = YoutubeDLRequest(url)
                    r.addOption("-o", File(previewDir, "clip.%(ext)s").absolutePath)
                    r.addOption("--no-playlist")
                    r.addOption("--no-warnings")
                    r.addOption("--no-mtime")
                    r.addOption("--socket-timeout", "20")
                    r.addOption("--retries", "3")
                    r.addOption("-f", "bv*+ba/b")
                    r.addOption("-S", "+res,vcodec:h264,ext:mp4:m4a")     // smallest picture, widely playable
                    r.addOption("--merge-output-format", "mp4")
                    if (engine) addEngineOptions(r)
                    if (clients != null) r.addOption("--extractor-args", clients)
                    YoutubeDL.getInstance().execute(request = r, processId = previewProcess)
                }
                if (gen != previewGen) return 499 to error("Cancelled.")
                val file = mediaFiles(previewDir).firstOrNull { it.length() > 0 }
                if (file == null) {
                    lastError = RuntimeException("No playable stream found.")
                    continue
                }
                val entry = JSONObject().put("height", 1).put("label", "Low").put("video", "/tempfile/" + file.name)
                    .put("audio", JSONObject.NULL)
                return 200 to JSONObject().put("id", "").put("title", "").put("duration", 0)
                    .put("qualities", JSONArray().put(entry)).toString()
            } catch (e: Exception) {
                lastError = e
                if (gen != previewGen) return 499 to error("Cancelled.")
                previewDir.listFiles()?.forEach { it.deleteRecursively() }
            }
        }
        return 422 to error(cleanError(lastError ?: RuntimeException("No playable stream found.")))
    }

    /** Called by MainActivity for https://appassets.androidplatform.net/tempfile/<name>. Handles Range requests. */
    fun openTempFile(name: String, requestHeaders: Map<String, String>): WebResourceResponse? {
        val file = File(previewDir, name)
        if (name.contains('/') || name.contains('\\') || !file.isFile) return null
        val size = file.length()
        val mime = when (file.extension.lowercase()) { "webm" -> "video/webm"; "mkv" -> "video/x-matroska"; else -> "video/mp4" }
        var start = 0L
        var end = size - 1
        var partial = false
        val range = requestHeaders.entries.firstOrNull { it.key.equals("range", true) }?.value
        val m = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it.trim()) }
        if (m != null) {
            partial = true
            val a = m.groupValues[1]
            val b = m.groupValues[2]
            if (a.isEmpty() && b.isNotEmpty()) {
                start = maxOf(0L, size - b.toLong())
            } else {
                start = a.toLongOrNull() ?: 0L
                end = if (b.isNotEmpty()) minOf(b.toLong(), size - 1) else size - 1
            }
            if (start > end || start >= size) {
                return WebResourceResponse(mime, null, 416, "Range Not Satisfiable",
                    mapOf("Content-Range" to "bytes */$size"), ByteArrayInputStream(ByteArray(0)))
            }
        }
        val headers = mutableMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Accept-Ranges" to "bytes",
            "Content-Length" to (end - start + 1).toString(),
        )
        if (partial) headers["Content-Range"] = "bytes $start-$end/$size"
        val input = object : InputStream() {
            private val raf = java.io.RandomAccessFile(file, "r").also { it.seek(start) }
            private var left = end - start + 1
            override fun read(): Int {
                if (left <= 0) return -1
                val v = raf.read()
                if (v >= 0) left--
                return v
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = raf.read(b, off, minOf(len.toLong(), left).toInt())
                if (n > 0) left -= n
                return n
            }
            override fun close() { try { raf.close() } catch (_: Exception) {} }
        }
        return WebResourceResponse(mime, null, if (partial) 206 else 200,
            if (partial) "Partial Content" else "OK", headers, input)
    }

    /** Called by MainActivity for https://appassets.androidplatform.net/stream/<token>. Handles Range requests. */
    fun openStream(token: String, requestHeaders: Map<String, String>): WebResourceResponse? {
        val item = streams[token] ?: return null
        val size = streamSize(item)
        if (size <= 0L) {
            return WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        var start = 0L
        var end = size - 1
        var partial = false
        val range = requestHeaders.entries.firstOrNull { it.key.equals("range", true) }?.value
        val m = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it.trim()) }
        if (m != null) {
            partial = true
            val a = m.groupValues[1]
            val b = m.groupValues[2]
            if (a.isEmpty() && b.isNotEmpty()) {
                start = maxOf(0L, size - b.toLong())
            } else {
                start = a.toLongOrNull() ?: 0L
                end = if (b.isNotEmpty()) minOf(b.toLong(), size - 1) else size - 1
            }
            if (start > end || start >= size) {
                return WebResourceResponse(item.mime, null, 416, "Range Not Satisfiable",
                    mapOf("Content-Range" to "bytes */$size"), ByteArrayInputStream(ByteArray(0)))
            }
        }
        val headers = mutableMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Accept-Ranges" to "bytes",
            "Content-Length" to (end - start + 1).toString(),
        )
        if (partial) headers["Content-Range"] = "bytes $start-$end/$size"
        return WebResourceResponse(item.mime, null, if (partial) 206 else 200,
            if (partial) "Partial Content" else "OK", headers, ChunkedStream(item, start, end))
    }

    /** Reads a byte range from YouTube's servers one piece at a time. */
    private inner class ChunkedStream(private val item: StreamItem, start: Long, private val end: Long) : InputStream() {
        private var pos = start
        private var conn: HttpURLConnection? = null
        private var cur: InputStream? = null
        private var curEnd = -1L

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos > end) return -1
            if (cur == null || pos > curEnd) {
                if (!openNext()) return -1
            }
            val want = minOf(len.toLong(), curEnd - pos + 1).toInt()
            val n = cur!!.read(buf, off, want)
            if (n < 0) {
                closeCurrent()
                return -1
            }
            pos += n
            return n
        }

        private fun openNext(): Boolean {
            closeCurrent()
            val stop = minOf(pos + upstreamChunk - 1, end)
            return try {
                val c = openConn(item, "bytes=$pos-$stop")
                val code = c.responseCode
                if (code != 206 && !(code == 200 && pos == 0L)) {
                    c.disconnect()
                    false
                } else {
                    conn = c
                    cur = c.inputStream
                    curEnd = stop
                    true
                }
            } catch (_: Exception) {
                false
            }
        }

        private fun closeCurrent() {
            try { cur?.close() } catch (_: Exception) { }
            try { conn?.disconnect() } catch (_: Exception) { }
            cur = null
            conn = null
        }

        override fun close() = closeCurrent()
    }

    /** A link to a plain file (zip, pdf, installer, image...) that no site extractor understands. */
    private fun directFileInfo(url: String): JSONObject? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Range", "bytes=0-0")
        val code = c.responseCode
        val mime = (c.contentType ?: "").substringBefore(";").trim().lowercase()
        val cr = c.getHeaderField("Content-Range")
        val size = if (code == 206 && cr != null && cr.contains("/")) cr.substringAfterLast("/").toLongOrNull()
            else c.getHeaderField("Content-Length")?.toLongOrNull()
        val cd = c.getHeaderField("Content-Disposition") ?: ""
        val finalUrl = c.url.toString()
        c.disconnect()
        if (code >= 400 || mime.isEmpty() || mime.startsWith("text/html") || mime.startsWith("application/xhtml")) {
            null
        } else if (mime == "application/x-bittorrent") {
            torrentInfo(finalUrl)
        } else {
            val fromHeader = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)
            var name = safeName(fromHeader?.let { URLDecoder.decode(it, "UTF-8") } ?: nameFromUrl(finalUrl))
            if (!name.contains('.')) {
                android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { name = "$name.$it" }
            }
            JSONObject()
                .put("kind", "file").put("title", name).put("name", name)
                .put("size", size ?: JSONObject.NULL).put("mime", mime).put("url", finalUrl)
                .put("resumable", false).put("thumbnail", JSONObject.NULL).put("uploader", "")
                .put("heights", JSONArray()).put("video_and_list", false).put("category", categoryOf(name))
        }
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------ external links

    /** Opens a link in the phone's browser (used for "Open in browser"). */
    private fun openExternal(body: JSONObject): Pair<Int, String> {
        val url = body.optString("url")
        if (!url.startsWith("https://")) return 400 to error("Invalid link.")
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return ok()
    }

    // ------------------------------------------------------------ adding downloads

    private val mp4Heights = setOf("best", "2160", "1440", "1080", "720", "480", "360")
    private val mp3Rates = setOf("320", "256", "192", "128")

    private fun download(b: JSONObject): Pair<Int, String> {
        val rawUrl = b.optString("url").trim()
        val isSpotify = Spotify.parse(rawUrl) != null
        val url = if (isSpotify) Spotify.canonical(rawUrl) else rawUrl
        val fmt = if (isSpotify) "mp3" else b.optString("format", "mp4")      // Spotify songs always come as MP3
        val quality = b.optString("quality", "best")
        val isPlaylist = b.optBoolean("playlist")
        val count = b.optInt("count", 1)
        val title = b.optString("title", "Download").take(200)
        val sponsorblock = if (b.has("sponsorblock") && !b.isNull("sponsorblock")) b.optBoolean("sponsorblock")
            else settings.optBoolean("sponsor_cut")
        val thumb = b.optString("thumbnail", "").takeIf { urlRe.containsMatchIn(it) }

        if (fmt == "torrent") {
            if (!magnetRe.containsMatchIn(url) && !urlRe.containsMatchIn(url)) return 400 to error("Invalid magnet or torrent link.")
            if (!aria2Ready) return 503 to error("Torrent downloads need aria2c, which didn't start on this phone.")
        } else if (!urlRe.containsMatchIn(url)) {
            return 400 to error("Invalid link.")
        }
        if (fmt != "mp4" && fmt != "mp3" && fmt != "file" && fmt != "torrent") return 400 to error("Unknown format.")
        if (fmt == "mp4" && quality !in mp4Heights) return 400 to error("Unknown video quality.")
        if (fmt == "mp3" && quality !in mp3Rates) return 400 to error("Unknown audio quality.")

        var items: List<Int>? = null
        var total = if (isPlaylist) count else 1
        val rawItems = b.optJSONArray("items")
        if (rawItems != null && rawItems.length() > 0) {
            val picked = (0 until rawItems.length()).map { rawItems.getInt(it) }.filter { it > 0 }.toSortedSet().toList()
            if (picked.isEmpty()) return 400 to error("Select at least one video.")
            if (picked.size >= count) {
                total = count          // everything selected: no subset needed
            } else {
                items = picked
                total = picked.size
            }
        }

        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val media = fmt == "mp4" || fmt == "mp3"
        val job = Job(id, url, title, fmt, if (media) quality else "", isPlaylist, items, total,
            sponsorblock && media && !isSpotify, thumb, System.currentTimeMillis())
        job.spotify = isSpotify
        if (fmt == "file") {
            job.name = b.optString("name", "").takeIf { it.isNotBlank() }?.let { safeName(it) }
            job.mime = b.optString("mime", "").takeIf { it.isNotBlank() && it != "null" }
            job.size = b.optLong("size", 0L)
        }
        jobs[id] = job
        saveHistory()
        schedule()
        notifyActive()
        return 200 to JSONObject().put("id", id).toString()
    }

    // ------------------------------------------------------------ queue

    /** Starts waiting downloads while fewer than "downloads at the same time" are running. */
    private fun schedule() {
        if (engineReady.count > 0) return
        synchronized(lock) {
            val limit = settings.optInt("max_parallel", 3)
            val waiting = jobs.values.filter { it.status == "queued" && it.id !in running }.sortedBy { it.createdAt }
            for (job in waiting) {
                if (running.size >= limit) break
                running.add(job.id)
                job.status = "downloading"
                job.message = "Starting"
                pool.execute { runJob(job) }
            }
            dirty = true
        }
        notifyActive()
    }

    private fun runJob(job: Job) {
        val dir = File(root, job.id).apply { mkdirs() }
        try {
            when (job.format) {
                "torrent" -> runAria(job, dir, torrent = true)
                "file" -> if (aria2Binary() != null) runAria(job, dir, torrent = false) else runFile(job)
                else -> if (job.spotify) runSpotify(job, dir) else runMedia(job, dir)
            }
            if (job.stop != null) throw Stopped()
            job.status = "done"
            job.progress = 1.0
            job.speed = 0.0
            job.eta = -1
            job.message = if (job.skipped > 0) "Done, ${job.skipped} not found" else "Done"
            job.finishedAt = System.currentTimeMillis()
            job.songs = JSONArray()
            dir.deleteRecursively()
        } catch (e: Throwable) {
            when (job.stop) {
                "cancel" -> {
                    jobs.remove(job.id)
                    dir.deleteRecursively()
                }
                "pause" -> {
                    job.status = "paused"
                    job.message = if (job.format == "file" && aria2Binary() == null) "Paused (starts over when resumed)" else "Paused"
                    job.connections = 0
                    job.speed = 0.0
                    job.eta = -1
                }
                else -> {
                    job.status = "error"
                    job.message = cleanError(e)
                    job.speed = 0.0
                    job.eta = -1
                    job.finishedAt = System.currentTimeMillis()
                }
            }
        } finally {
            job.stop = null
            synchronized(lock) { running.remove(job.id) }
            saveHistory()
            schedule()
            notifyActive()
        }
    }

    private fun allAction(action: String): Pair<Int, String> {
        when (action) {
            "pause" -> jobs.values.filter { it.isActive }.forEach { pause(it) }
            "resume" -> jobs.values.filter { it.status == "paused" }.forEach { resume(it) }
            "clear" -> {
                jobs.values.filter { it.status == "done" }.forEach { it.cleared = true }
                jobs.values.filter { it.status == "error" }.forEach {
                    jobs.remove(it.id)
                    File(root, it.id).deleteRecursively()
                }
            }
            else -> return 404 to error("Not found.")
        }
        saveHistory()
        schedule()
        return ok()
    }

    private fun jobAction(id: String, action: String): Pair<Int, String> {
        val job = jobs[id] ?: return 404 to error("That download is no longer in the list.")
        return when (action) {
            "pause" -> { pause(job); ok() }
            "resume", "retry" -> { resume(job); ok() }
            "cancel" -> { cancel(job); ok() }
            "open" -> openFile(job)
            "share" -> shareFile(job)
            else -> 404 to error("Not found.")
        }
    }

    private fun pause(job: Job) {
        if (job.status == "queued" && job.id !in running) {
            job.status = "paused"
            job.message = "Paused"
        } else if (job.isActive) {
            job.stop = "pause"
            job.message = "Pausing…"
            stopProcess(job)
        }
        dirty = true
    }

    private fun resume(job: Job) {
        if (job.status != "paused" && job.status != "error") return
        job.status = "queued"
        job.message = "Waiting"
        job.speed = 0.0
        job.eta = -1
        dirty = true
        schedule()
    }

    private fun cancel(job: Job) {
        val isRunning = synchronized(lock) { job.id in running }
        if (isRunning) {
            job.stop = "cancel"
            stopProcess(job)
        } else {
            if (job.dmId >= 0) dm().remove(job.dmId)
            jobs.remove(job.id)
            File(root, job.id).deleteRecursively()
        }
        saveHistory()
        notifyActive()
    }

    private fun stopProcess(job: Job) {
        try {
            YoutubeDL.getInstance().destroyProcessById(job.id)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------ video and music (yt-dlp)

    private fun parseBytes(num: String, unit: String): Long {
        val n = num.toDoubleOrNull() ?: return 0L
        val mult = when (unit.uppercase().replace("I", "")) {
            "KB" -> 1024.0
            "MB" -> 1024.0 * 1024
            "GB" -> 1024.0 * 1024 * 1024
            "TB" -> 1024.0 * 1024 * 1024 * 1024
            else -> 1.0
        }
        return (n * mult).toLong()
    }

    private fun parseEta(s: String): Long {
        var total = 0L
        Regex("(\\d+)([hms])").findAll(s).forEach {
            val v = it.groupValues[1].toLong()
            total += when (it.groupValues[2]) {
                "h" -> v * 3600
                "m" -> v * 60
                else -> v
            }
        }
        return total
    }

    /** Turns yt-dlp's (and aria2c's) console lines into one smooth 0..1 progress value. */
    private inner class Tracker(val job: Job) {
        private val expectedStreams = if (job.format == "mp4") 2 else 1
        private var position = 1
        private var streamIndex = 0
        private val itemRe = Regex("Downloading item (\\d+) of (\\d+)")
        private val ytSize = Regex("of\\s+~?\\s*([\\d.]+)\\s*([KMGT]?i?B)")
        private val ytSpeed = Regex("at\\s+([\\d.]+)\\s*([KMGT]?i?B)/s")
        private val aria = Regex("\\[#\\w+\\s+([\\d.]+)([KMGT]?i?B)/([\\d.]+)([KMGT]?i?B)\\((\\d+)%\\).*?DL:([\\d.]+)([KMGT]?i?B)(?:.*?ETA:(\\w+))?")

        fun setPosition(n: Int) {
            position = n
            streamIndex = 0
        }

        fun onLine(progress: Float, eta: Long, line: String) {
            itemRe.find(line)?.let {
                position = it.groupValues[1].toInt()
                job.total = it.groupValues[2].toInt()
                streamIndex = 0
            }
            if (line.contains("[download] Destination:")) streamIndex++

            val processing = when {
                line.contains("[Merger]") -> "Merging video and audio"
                line.contains("[ExtractAudio]") -> "Converting to MP3"
                line.contains("[SponsorBlock]") || line.contains("[ModifyChapters]") -> "Cutting sponsor segments"
                else -> null
            }
            if (processing != null) {
                job.status = "processing"
                job.speed = 0.0
                job.eta = -1
                job.message = processing + if (job.total > 1) " ($position of ${job.total})" else ""
                dirty = true
                return
            }

            var pct = -1.0
            var done = -1L
            var size = -1L
            var speed = -1.0
            var etaSec = -1L
            val a = aria.find(line)
            if (a != null) {
                done = parseBytes(a.groupValues[1], a.groupValues[2])
                size = parseBytes(a.groupValues[3], a.groupValues[4])
                pct = a.groupValues[5].toDouble()
                speed = parseBytes(a.groupValues[6], a.groupValues[7]).toDouble()
                etaSec = if (a.groupValues[8].isNotEmpty()) parseEta(a.groupValues[8]) else -1L
            } else if (progress >= 0f && line.contains("[download]")) {
                pct = progress.toDouble()
                etaSec = eta
                ytSize.find(line)?.let { size = parseBytes(it.groupValues[1], it.groupValues[2]) }
                ytSpeed.find(line)?.let { speed = parseBytes(it.groupValues[1], it.groupValues[2]).toDouble() }
                if (size > 0) done = (size * pct / 100.0).toLong()
            }
            if (pct < 0) return

            val item = (((streamIndex - 1).coerceAtLeast(0) + pct / 100.0) / expectedStreams).coerceAtMost(0.99)
            val overall = ((position - 1) + item) / job.total.coerceAtLeast(1)
            job.status = "downloading"
            job.progress = overall.coerceIn(0.0, 0.99)
            if (speed >= 0) job.speed = speed
            if (etaSec >= 0) job.eta = etaSec
            if (size > 0) job.size = size
            if (done >= 0) job.downloaded = done
            job.message = if (job.total > 1) "Downloading $position of ${job.total}" else "Downloading"
            dirty = true
        }
    }

    /** YouTube blocks some download methods from time to time (HTTP 403). These are tried in order. */
    private val clientAttempts: List<String?> = listOf(
        null,
        "youtube:player_client=default,-android_sdkless",
        "youtube:player_client=android",
        "youtube:player_client=web_embedded",
        "youtube:player_client=visionos,web_embedded,mweb",
    )

    private val mediaExt = setOf("mp4", "mp3", "mkv", "webm", "m4a", "opus", "mov", "ogg", "wav", "flac", "aac")

    private fun mediaFiles(dir: File): List<File> =
        dir.listFiles()?.filter { it.isFile && it.extension.lowercase() in mediaExt }?.sortedBy { it.name } ?: emptyList()

    /** [url] and [template] are given for one song of a Spotify job; normal jobs use the job's own link. */
    private fun buildDownloadRequest(
        job: Job, dir: File, engine: Boolean, clients: String?, url: String = job.url, outTemplate: String? = null,
    ): YoutubeDLRequest {
        val r = YoutubeDLRequest(url)
        val single = outTemplate != null
        val template = outTemplate ?: if (job.isPlaylist) "%(playlist_index)03d - %(title).150B.%(ext)s" else "%(title).150B.%(ext)s"
        r.addOption("-o", File(dir, template).absolutePath)
        r.addOption("--windows-filenames")
        r.addOption("--no-mtime")
        r.addOption("--newline")
        r.addOption("--continue")
        r.addOption("--retries", "5")
        r.addOption("--socket-timeout", "20")
        if (job.isPlaylist && !single) {
            r.addOption("--ignore-errors")   // one broken video shouldn't sink a playlist
        } else {
            r.addOption("--no-playlist")
        }
        if (!single) job.items?.let { r.addOption("--playlist-items", it.joinToString(",")) }

        if (job.format == "mp3") {
            r.addOption("-f", "bestaudio/best")
            r.addOption("-x")
            r.addOption("--audio-format", "mp3")
            r.addOption("--audio-quality", "${job.quality}K")
            r.addOption("--embed-metadata")
        } else {
            val res = if (job.quality == "best") "res" else "res:${job.quality}"
            r.addOption("-f", "bv*+ba/b")
            r.addOption("-S", "$res,vcodec:h264,ext:mp4:m4a")   // widely playable files at the chosen height
            r.addOption("--merge-output-format", "mp4")
        }
        if (job.sponsorblock) r.addOption("--sponsorblock-remove", "sponsor,selfpromo,interaction")

        // faster downloads: several pieces at once, and an optional speed limit
        val connections = settings.optInt("connections", 8)
        if (connections > 1) {
            r.addOption("-N", connections.toString())
            if (aria2Ready) {
                r.addOption("--downloader", "libaria2c.so")
                r.addOption("--downloader-args", "aria2c:-x $connections -s $connections -k 1M --summary-interval=1")
            }
        }
        val limit = settings.optLong("speed_limit", 0L)
        if (limit > 0) r.addOption("-r", limit.toString())

        if (engine) addEngineOptions(r)
        if (clients != null) r.addOption("--extractor-args", clients)
        return r
    }

    private fun runMedia(job: Job, dir: File) {
        awaitEngine()?.let { throw RuntimeException(it) }
        val tracker = Tracker(job)
        for ((i, clients) in clientAttempts.withIndex()) {
            val last = i == clientAttempts.lastIndex
            try {
                withEngineFallback { engine ->
                    YoutubeDL.getInstance().execute(
                        request = buildDownloadRequest(job, dir, engine, clients),
                        processId = job.id,
                        callback = { progress: Float, eta: Long, line: String -> tracker.onLine(progress, eta, line) },
                    )
                }
                if (job.stop != null) throw Stopped()
                if (mediaFiles(dir).isEmpty()) throw RuntimeException("HTTP Error 403: Forbidden (nothing was downloaded)")
                break
            } catch (e: Exception) {
                if (job.stop != null) throw Stopped()
                val m = (e.message ?: "").lowercase()
                val retry = "403" in m || "forbidden" in m || "unable to download video data" in m ||
                    "no video formats" in m || "requested format is not available" in m
                if (!retry || last) throw e
                dir.listFiles()?.forEach { it.deleteRecursively() }   // drop half-finished files
                job.progress = 0.0
                job.status = "downloading"
                job.message = "Trying another method (${i + 1} of ${clientAttempts.size - 1})"
            }
        }

        val all = mediaFiles(dir)
        val wanted = ".${job.format}"
        var files = all.filter { it.name.lowercase().endsWith(wanted) }
        if (files.isEmpty()) files = all
        if (files.isEmpty()) throw RuntimeException("Nothing was downloaded. The video may be restricted or unavailable.")
        if (job.stop != null) throw Stopped()

        job.status = "processing"
        job.message = "Saving to Downloads"
        job.speed = 0.0
        job.eta = -1
        saveToDownloads(job, files)
    }

    private fun categoryOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "mkv", "webm", "mov", "m4v", "avi", "3gp", "ts", "flv" -> "video"
            "mp3", "m4a", "opus", "ogg", "wav", "flac", "aac" -> "audio"
            else -> "other"
        }
    }

    private fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            else -> "application/octet-stream"
        }
    }

    /** Copies finished files into Downloads/Gaday downloader (a folder of its own for playlists). */
    private fun saveToDownloads(job: Job, files: List<File>) {
        val resolver = ctx.contentResolver
        val folder = if (files.size > 1) "Download/Gaday downloader/${safeName(job.title).take(80)}" else "Download/Gaday downloader"
        val saved = ArrayList<String>()
        var total = 0L
        for (f in files) {
            val mime = mimeOf(f.name)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw RuntimeException("Couldn't create the file in Downloads.")
            try {
                (resolver.openOutputStream(uri) ?: throw RuntimeException("Couldn't open the file in Downloads."))
                    .use { out -> f.inputStream().use { it.copyTo(out) } }
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            saved.add(uri.toString())
            total += f.length()
        }
        job.uris = saved
        job.size = total
        job.downloaded = total
        job.name = if (files.size == 1) files[0].name else safeName(job.title)
        job.category = categoryOf(files[0].name)
        job.mime = mimeOf(files[0].name)
    }

    // ------------------------------------------------------------ Spotify links
    // Reads the song details from Spotify, finds each song on YouTube Music, downloads it as MP3 and writes the
    // Spotify title, artists, album and cover into the file. (See Spotify.kt for why this isn't spotDL itself.)

    private val spotifyCache = ConcurrentHashMap<String, Spotify.Listing>()

    private fun toAny(v: Any?): Any? = when {
        v == null || v === JSONObject.NULL -> null
        v is JSONObject -> {
            val m = LinkedHashMap<String, Any?>()
            val keys = v.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                m[k] = toAny(v.opt(k))
            }
            m
        }
        v is JSONArray -> (0 until v.length()).map { toAny(v.opt(it)) }
        else -> v
    }

    private val spotifyJson: (String) -> Any? = { toAny(JSONTokener(it).nextValue()) }

    private fun spotifyListing(url: String): Spotify.Listing =
        spotifyCache[url] ?: Spotify.read(url, spotifyJson).also { spotifyCache[url] = it }

    private fun spotifyInfo(rawUrl: String): Pair<Int, String> {
        return try {
            val url = if (Spotify.isShort(rawUrl)) Spotify.expandShort(rawUrl) else Spotify.canonical(rawUrl)
            val listing = spotifyListing(Spotify.canonical(url))
            val base = JSONObject().put("spotify", true).put("audio_only", true).put("url", Spotify.canonical(url))
                .put("title", listing.title).put("uploader", listing.owner)
                .put("thumbnail", listing.cover ?: JSONObject.NULL)
                .put("heights", JSONArray()).put("video_and_list", false)
            if (listing.kind == "track") {
                base.put("kind", "video").put("duration", humanDuration(listing.songs[0].seconds.toDouble()))
            } else {
                val entries = JSONArray()
                listing.songs.forEachIndexed { i, s ->
                    entries.put(JSONObject().put("index", i + 1).put("title", s.label).put("duration", humanDuration(s.seconds.toDouble())))
                }
                base.put("kind", "playlist").put("count", entries.length()).put("entries", entries)
            }
            200 to base.toString()
        } catch (e: Spotify.SpotifyException) {
            422 to error(e.message ?: "Couldn't read that Spotify link.")
        }
    }

    private fun songJson(s: Spotify.Song): JSONObject = JSONObject()
        .put("title", s.title).put("artists", JSONArray(s.artists)).put("album", s.album).put("seconds", s.seconds)
        .put("cover", s.cover ?: JSONObject.NULL).put("track_no", s.trackNo).put("track_total", s.trackTotal)
        .put("source", s.source ?: JSONObject.NULL)

    private fun songFrom(o: JSONObject): Spotify.Song {
        val a = o.optJSONArray("artists")
        return Spotify.Song(
            o.optString("title"), if (a != null) (0 until a.length()).map { a.getString(it) } else emptyList(),
            o.optString("album"), o.optInt("seconds"), o.optString("cover", "").takeIf { it.startsWith("http") },
            o.optInt("track_no"), o.optInt("track_total"), o.optString("source", "").takeIf { it.startsWith("http") },
        )
    }

    /** Searches YouTube Music (then plain YouTube) and returns the best match, or null. */
    private fun findOnYoutube(job: Job, song: Spotify.Song): String? {
        val query = Spotify.query(song)
        val sources = listOf(
            "https://music.youtube.com/search?q=" + URLEncoder.encode(query, "UTF-8"),
            "ytsearch6:$query",
        )
        for (src in sources) {
            if (job.stop != null) throw Stopped()
            try {
                val out = withEngineFallback { engine ->
                    val r = YoutubeDLRequest(src)
                    r.addOption("--dump-single-json")
                    r.addOption("--flat-playlist")
                    r.addOption("--skip-download")
                    r.addOption("--no-warnings")
                    r.addOption("--socket-timeout", "20")
                    r.addOption("--playlist-items", "1-8")
                    if (engine) addEngineOptions(r)
                    YoutubeDL.getInstance().execute(r).out
                }
                val line = out.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") } ?: continue
                val entries = JSONObject(line).optJSONArray("entries") ?: continue
                val found = ArrayList<Spotify.Candidate>()
                for (i in 0 until entries.length()) {
                    val e = entries.optJSONObject(i) ?: continue
                    val id = e.optString("id")
                    var link = e.optString("url")
                    if (!link.startsWith("http")) {
                        if (id.isBlank()) continue
                        link = "https://www.youtube.com/watch?v=$id"
                    }
                    found.add(Spotify.Candidate(link, e.optString("title"), uploader(e), e.optDouble("duration", 0.0).toInt()))
                }
                Spotify.pickMatch(song, found)?.let { return it.url }
            } catch (e: Exception) {
                if (job.stop != null) throw Stopped()
                // this search source didn't work; try the next one
            }
        }
        return null
    }

    private fun fetchCover(url: String?): ByteArray? {
        if (url == null) return null
        return try { Spotify.httpGet(url, 3_000_000) } catch (_: Exception) { null }
    }

    /** Downloads one song's audio into dir/NNN.mp3, trying the other YouTube methods if one is blocked. */
    private fun downloadSong(job: Job, tracker: Tracker, dir: File, source: String, n: Int): File? {
        val base = "%03d".format(n)
        val out = File(dir, "$base.mp3")
        for ((i, clients) in clientAttempts.withIndex()) {
            val last = i == clientAttempts.lastIndex
            try {
                withEngineFallback { engine ->
                    YoutubeDL.getInstance().execute(
                        request = buildDownloadRequest(job, dir, engine, clients, source, "$base.%(ext)s"),
                        processId = job.id,
                        callback = { progress: Float, eta: Long, line: String -> tracker.onLine(progress, eta, line) },
                    )
                }
                if (job.stop != null) throw Stopped()
                if (out.exists()) return out
                throw RuntimeException("HTTP Error 403: Forbidden (nothing was downloaded)")
            } catch (e: Exception) {
                if (job.stop != null) throw Stopped()
                val m = (e.message ?: "").lowercase()
                val retry = "403" in m || "forbidden" in m || "unable to download video data" in m ||
                    "no video formats" in m || "requested format is not available" in m
                if (!retry || last) throw e
                dir.listFiles()?.filter { it.name.startsWith("$base.") }?.forEach { it.delete() }
                job.message = "Trying another method (${i + 1} of ${clientAttempts.size - 1})"
            }
        }
        return null
    }

    private fun runSpotify(job: Job, dir: File) {
        awaitEngine()?.let { throw RuntimeException(it) }
        if (job.songs.length() == 0) {
            job.status = "processing"
            job.message = "Reading the Spotify link"
            val listing = try {
                spotifyListing(job.url)
            } catch (e: Spotify.SpotifyException) {
                throw RuntimeException(e.message)
            }
            val picked = job.items?.mapNotNull { listing.songs.getOrNull(it - 1) } ?: listing.songs
            if (picked.isEmpty()) throw RuntimeException("Nothing to download from that Spotify link.")
            job.songs = JSONArray().also { arr -> picked.forEach { arr.put(songJson(it)) } }
            job.total = picked.size
            saveHistory()
        }
        val total = job.songs.length()
        val tracker = Tracker(job)
        var skipped = 0
        var firstError = ""
        for (n in 1..total) {
            if (job.stop != null) throw Stopped()
            val song = songFrom(job.songs.getJSONObject(n - 1))
            if (File(dir, "%03d.mp3".format(n)).exists()) continue          // finished before a pause or restart
            tracker.setPosition(n)
            job.status = "downloading"
            job.speed = 0.0
            job.eta = -1
            job.progress = (n - 1.0) / total
            job.message = if (total > 1) "Finding $n of $total" else "Finding the song"
            val source = song.source ?: try { findOnYoutube(job, song) } catch (e: Stopped) { throw e } catch (_: Exception) { null }
            if (source == null) {
                skipped++
                if (firstError.isEmpty()) firstError = "No match found on YouTube Music."
                continue
            }
            song.source = source
            job.songs.put(n - 1, songJson(song))
            val mp3 = try {
                downloadSong(job, tracker, dir, source, n)
            } catch (e: Stopped) {
                throw e
            } catch (e: Exception) {
                skipped++
                if (firstError.isEmpty()) firstError = cleanError(e)
                null
            } ?: continue
            job.status = "processing"
            job.message = if (total > 1) "Adding song details ($n of $total)" else "Adding song details"
            try {
                Spotify.writeTags(mp3, song, fetchCover(song.cover))
            } catch (_: Exception) {
                // a file without tags is still a good file
            }
        }
        job.skipped = skipped

        val files = ArrayList<File>()
        for (n in 1..total) {
            val mp3 = File(dir, "%03d.mp3".format(n))
            if (!mp3.exists()) continue
            val song = songFrom(job.songs.getJSONObject(n - 1))
            var target = File(dir, safeName(song.label).take(150) + ".mp3")
            var k = 2
            while (target.exists()) target = File(dir, safeName(song.label).take(140) + " ($k).mp3").also { k++ }
            mp3.renameTo(target)
            files.add(target)
        }
        if (files.isEmpty()) throw RuntimeException(("None of the songs could be downloaded. $firstError").trim())
        if (job.stop != null) throw Stopped()
        job.status = "processing"
        job.message = "Saving to Downloads"
        job.speed = 0.0
        job.eta = -1
        saveToDownloads(job, files)
    }

    // ------------------------------------------------------------ aria2c: torrents and plain files

    private val magnetRe = Regex("^magnet:\\?.*xt=urn:btih:[0-9a-z]{32,40}", RegexOption.IGNORE_CASE)

    /** The aria2c program that ships with the yt-dlp library (see Backend.initAria2c). */
    private fun aria2Binary(): File? {
        if (!aria2Ready) return null
        val f = File(ctx.applicationInfo.nativeLibraryDir, "libaria2c.so")
        return if (f.exists()) f else null
    }

    private fun torrentInfo(url: String): JSONObject {
        val title = if (url.lowercase().startsWith("magnet:")) {
            Regex("[?&]dn=([^&]+)").find(url)?.groupValues?.get(1)?.let {
                try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it }
            } ?: "Magnet link"
        } else {
            nameFromUrl(url).removeSuffix(".torrent").ifBlank { "Torrent" }
        }
        return JSONObject().put("kind", "torrent").put("title", title).put("name", title).put("url", url)
            .put("size", JSONObject.NULL).put("thumbnail", JSONObject.NULL).put("uploader", "")
            .put("heights", JSONArray()).put("video_and_list", false).put("available", aria2Ready)
    }

    private val torrentCache = ConcurrentHashMap<String, Torrent.Contents>()

    /** Lists the files inside a magnet link (aria2c fetches only the torrent's details) or a .torrent link. */
    private fun torrentFiles(b: JSONObject): Pair<Int, String> {
        val url = b.optString("url").trim()
        if (!magnetRe.containsMatchIn(url) && !urlRe.containsMatchIn(url)) return 400 to error("Invalid magnet or torrent link.")
        val contents = torrentCache[url] ?: try {
            val raw: ByteArray = if (url.lowercase().startsWith("magnet:")) {
                val bin = aria2Binary() ?: return 503 to error("Torrents need aria2c, which didn't start on this phone.")
                fetchMagnetDetails(bin, url) ?: return 502 to error("Couldn't get the file list: few people are sharing this torrent right now.")
            } else {
                Spotify.httpGet(url, 8 * 1024 * 1024)
            }
            Torrent.parse(raw).also { torrentCache[url] = it }
        } catch (e: IllegalArgumentException) {
            return 502 to error("That isn't a valid torrent.")
        } catch (e: Exception) {
            return 502 to error("Couldn't read the file list (${e.message ?: "network error"}).")
        }
        val files = JSONArray()
        contents.files.forEach { files.put(JSONObject().put("index", it.index).put("path", it.path).put("size", it.size)) }
        return 200 to JSONObject().put("name", contents.name).put("files", files).put("total", contents.total).toString()
    }

    private fun fetchMagnetDetails(bin: File, magnet: String): ByteArray? {
        val packages = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        val tmp = File(ctx.cacheDir, "torrent-lookup/" + UUID.randomUUID().toString().take(8)).also { it.mkdirs() }
        try {
            val cmd = listOf(
                bin.absolutePath, "--dir=${tmp.absolutePath}", "--bt-metadata-only=true", "--bt-save-metadata=true", "--seed-time=0",
                "--enable-dht=true", "--dht-file-path=${File(ctx.filesDir, "dht.dat").absolutePath}", "--dht-entry-point=$DHT_ENTRY",
                "--bt-tracker=$PUBLIC_TRACKERS", "--enable-peer-exchange=true", "--bt-enable-lpd=true",
                "--bt-tracker-connect-timeout=10", "--bt-tracker-timeout=20", "--console-log-level=error", "--enable-color=false",
                "--check-certificate=false", "--", magnet,
            )
            val pb = ProcessBuilder(cmd).redirectErrorStream(true).directory(tmp)
            pb.environment()["LD_LIBRARY_PATH"] = listOf("python", "ffmpeg", "aria2c")
                .joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
            val proc = pb.start()
            val reader = thread(name = "aria2c-lookup") { try { val sink = ByteArray(4096); while (proc.inputStream.read(sink) >= 0) { /* discard */ } } catch (_: Exception) {} }
            val deadline = System.currentTimeMillis() + 75_000
            var found: File? = null
            while (System.currentTimeMillis() < deadline) {
                found = tmp.listFiles()?.firstOrNull { it.name.endsWith(".torrent") }
                if (found != null) { proc.waitFor(1, TimeUnit.SECONDS); break }
                if (!proc.isAlive) break
                Thread.sleep(500)
            }
            if (proc.isAlive) { proc.destroy(); if (!proc.waitFor(5, TimeUnit.SECONDS)) proc.destroyForcibly() }
            reader.join(1000)
            return found?.readBytes()
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun ariaItems(dir: File): List<File> =
        dir.listFiles()?.filter { !it.name.endsWith(".aria2") && !it.name.endsWith(".torrent") }?.sortedBy { it.name } ?: emptyList()

    /** Runs aria2c for a torrent or a plain file. Stopping it keeps its progress file (.aria2), so resuming
     *  continues where it stopped; a torrent's details are saved too, so resuming skips the magnet lookup. */
    private fun runAria(job: Job, dir: File, torrent: Boolean) {
        val bin = aria2Binary() ?: throw RuntimeException("aria2c didn't start on this phone.")
        val packages = File(ctx.noBackupFilesDir, "youtubedl-android/packages")
        val cert = File(packages, "python/usr/etc/tls/cert.pem")
        val connections = settings.optInt("connections", 8).coerceIn(1, 16)
        val limit = settings.optLong("speed_limit", 0L)
        val cmd = mutableListOf(
            bin.absolutePath, "--dir=${dir.absolutePath}", "--continue=true", "--summary-interval=1",
            "--console-log-level=warn", "--enable-color=false", "--show-console-readout=true",
            "--auto-save-interval=5", "--file-allocation=none", "--max-overall-download-limit=$limit",
        )
        if (cert.exists()) cmd.add("--ca-certificate=${cert.absolutePath}") else cmd.add("--check-certificate=false")
        val source: String
        if (torrent) {
            cmd.addAll(listOf("--seed-time=0", "--bt-save-metadata=true", "--follow-torrent=true", "--bt-max-peers=80",
                "--enable-dht=true", "--dht-file-path=${File(ctx.filesDir, "dht.dat").absolutePath}", "--bt-enable-lpd=true",
                "--dht-entry-point=$DHT_ENTRY", "--bt-tracker=$PUBLIC_TRACKERS", "--enable-peer-exchange=true",
                "--bt-tracker-connect-timeout=10", "--bt-tracker-timeout=20",
                "--split=$connections", "--max-connection-per-server=$connections"))
            val saved = dir.listFiles()?.firstOrNull { it.name.endsWith(".torrent") }
            source = saved?.absolutePath ?: job.url
            job.items?.let { cmd.add("--select-file=" + it.joinToString(",")) }          // only the files the user ticked
            job.message = if (job.url.startsWith("magnet:")) "Finding peers" else "Starting"
        } else {
            val name = safeName(job.name ?: nameFromUrl(job.url))
            job.name = name
            cmd.addAll(listOf("--split=$connections", "--max-connection-per-server=$connections", "--min-split-size=1M",
                "--user-agent=$UA", "--out=$name"))
            source = job.url
        }
        cmd.add("--")
        cmd.add(source)

        val pb = ProcessBuilder(cmd).redirectErrorStream(true).directory(dir)
        pb.environment()["LD_LIBRARY_PATH"] = listOf("python", "ffmpeg", "aria2c")
            .joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
        if (cert.exists()) pb.environment()["SSL_CERT_FILE"] = cert.absolutePath
        val proc = pb.start()

        val readout = Regex("\\[#(\\w+)\\s+([\\d.]+)([KMGT]?i?B)/([\\d.]+)([KMGT]?i?B)(?:\\((\\d+)%\\))?" +
            "(?:.*?CN:(\\d+))?(?:.*?SD:(\\d+))?(?:.*?DL:([\\d.]+)([KMGT]?i?B))?(?:.*?ETA:(\\w+))?")
        val realGids = HashSet<String>()
        var lastGid = ""
        val searchingSince = System.currentTimeMillis()
        val lastLines = ArrayList<String>()
        val reader = thread(name = "aria2c-${job.id}") {
            try {
                proc.inputStream.bufferedReader().forEachLine { raw ->
                    val line = raw.trim()
                    if (line.isEmpty()) return@forEachLine
                    synchronized(lastLines) {
                        lastLines.add(line)
                        if (lastLines.size > 40) lastLines.removeAt(0)
                    }
                    if (line.startsWith("FILE:")) {
                        // a magnet first fetches the torrent's details "[MEMORY][METADATA]", then the files under a new id
                        if (!line.contains("[MEMORY]") && lastGid.isNotEmpty()) realGids.add(lastGid)
                        return@forEachLine
                    }
                    val m = readout.find(line) ?: return@forEachLine
                    val g = m.groupValues
                    lastGid = g[1]
                    job.connections = g[7].toIntOrNull() ?: 0
                    job.seeds = if (torrent) g[8].toIntOrNull() ?: -1 else -1
                    if (torrent && g[1] !in realGids) {
                        job.status = "downloading"
                        job.message = if (System.currentTimeMillis() - searchingSince > 90_000)
                            "Still finding peers: few people may be sharing this torrent" else "Finding peers"
                        dirty = true
                        return@forEachLine
                    }
                    val got = parseBytes(g[2], g[3])
                    val total = parseBytes(g[4], g[5])
                    job.status = "downloading"
                    job.downloaded = got
                    if (total > 0) {
                        job.size = total
                        job.progress = (got.toDouble() / total).coerceIn(0.0, 0.99)
                    }
                    job.speed = if (g[9].isNotEmpty()) parseBytes(g[9], g[10]).toDouble() else 0.0
                    job.eta = if (g[11].isNotEmpty()) parseEta(g[11]) else -1
                    job.message = "Downloading"
                    dirty = true
                }
            } catch (_: Exception) {
            }
        }

        while (true) {
            if (job.stop != null) {
                proc.destroy()                     // aria2c saves its progress file when it is asked to stop
                if (!proc.waitFor(10, TimeUnit.SECONDS)) proc.destroyForcibly()
                throw Stopped()
            }
            if (proc.waitFor(500, TimeUnit.MILLISECONDS)) break
            if (torrent && (job.title == "Magnet link" || job.title == "Torrent")) {
                ariaItems(dir).firstOrNull()?.let { job.name = it.name }
            }
        }
        reader.join(3000)
        if (proc.exitValue() != 0) {
            val detail = synchronized(lastLines) { lastLines.lastOrNull { "error" in it.lowercase() } ?: "" }
            throw RuntimeException("The download stopped (aria2c code ${proc.exitValue()}). $detail".trim())
        }
        val items = ariaItems(dir)
        if (items.isEmpty()) throw RuntimeException("The download finished but no files were found.")
        job.status = "processing"
        job.message = "Saving to Downloads"
        job.speed = 0.0
        job.eta = -1
        job.connections = 0
        job.seeds = -1
        if (torrent) saveTreeToDownloads(job, items) else saveToDownloads(job, items)
    }

    /** A torrent can hold folders: everything is copied into Downloads/Gaday downloader, keeping its layout. */
    private fun saveTreeToDownloads(job: Job, items: List<File>) {
        val files = ArrayList<Pair<File, String>>()
        val base = "Download/Gaday downloader"
        for (item in items) {
            if (item.isFile) {
                files.add(item to base)
            } else {
                item.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.parentFile!!.relativeTo(item.parentFile!!).path
                    files.add(f to "$base/$rel")
                }
            }
        }
        if (files.isEmpty()) throw RuntimeException("The download finished but no files were found.")
        val resolver = ctx.contentResolver
        val saved = ArrayList<String>()
        var total = 0L
        for ((f, folder) in files) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(f.name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw RuntimeException("Couldn't create the file in Downloads.")
            try {
                (resolver.openOutputStream(uri) ?: throw RuntimeException("Couldn't open the file in Downloads."))
                    .use { out -> f.inputStream().use { it.copyTo(out) } }
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            saved.add(uri.toString())
            total += f.length()
        }
        val biggest = files.maxByOrNull { it.first.length() }!!.first
        job.uris = saved
        job.size = total
        job.downloaded = total
        job.name = if (items.size == 1) items[0].name else safeName(job.title)
        job.category = categoryOf(biggest.name)
        job.mime = mimeOf(biggest.name)
    }

    // ------------------------------------------------------------ plain files (Android's own download service, when aria2c is missing)

    private fun dm(): DownloadManager = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    private fun nameFromUrl(url: String): String = try {
        URLDecoder.decode(Uri.parse(url).lastPathSegment ?: "download", "UTF-8")
    } catch (_: Exception) {
        "download"
    }

    private fun runFile(job: Job) {
        val manager = dm()
        var id = job.dmId
        if (id < 0) {
            val name = safeName(job.name ?: nameFromUrl(job.url))
            job.name = name
            val req = DownloadManager.Request(Uri.parse(job.url))
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Gaday downloader/$name")
                .addRequestHeader("User-Agent", UA)
            id = manager.enqueue(req)
            job.dmId = id
            saveHistory()
        }
        var lastBytes = -1L
        var lastTime = System.currentTimeMillis()
        while (true) {
            if (job.stop != null) {
                manager.remove(id)
                job.dmId = -1
                throw Stopped()
            }
            val c = manager.query(DownloadManager.Query().setFilterById(id))
                ?: throw RuntimeException("The download was removed.")
            c.use { cur ->
                if (!cur.moveToFirst()) throw RuntimeException("The download was removed.")
                val status = cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val done = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val uri = manager.getUriForDownloadedFile(id)
                        job.uris = if (uri != null) listOf(uri.toString()) else emptyList()
                        job.size = if (total > 0) total else done
                        job.downloaded = job.size
                        job.mime = manager.getMimeTypeForDownloadedFile(id) ?: mimeOf(job.name ?: "")
                        job.category = categoryOf(job.name ?: "")
                        return
                    }
                    DownloadManager.STATUS_FAILED -> {
                        val reason = cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        job.dmId = -1
                        throw RuntimeException(if (reason == 404) "That file no longer exists (HTTP 404)." else "The download failed (code $reason).")
                    }
                    else -> {
                        val now = System.currentTimeMillis()
                        if (lastBytes >= 0 && now > lastTime) {
                            val inst = (done - lastBytes) * 1000.0 / (now - lastTime)
                            job.speed = if (job.speed > 0) job.speed * 0.6 + inst * 0.4 else inst
                        }
                        lastBytes = done
                        lastTime = now
                        job.status = "downloading"
                        job.downloaded = done
                        if (total > 0) {
                            job.size = total
                            job.progress = (done.toDouble() / total).coerceIn(0.0, 0.99)
                            job.eta = if (job.speed > 0) ((total - done) / job.speed).toLong() else -1
                        }
                        job.message = if (status == DownloadManager.STATUS_PAUSED) "Waiting for the network" else "Downloading"
                        dirty = true
                    }
                }
            }
            Thread.sleep(700)
        }
    }

    // ------------------------------------------------------------ library: open, share, delete

    private fun openFile(job: Job): Pair<Int, String> {
        val uri = job.uris.firstOrNull()?.let { Uri.parse(it) } ?: return 404 to error("That file is no longer available.")
        val mime = job.mime ?: ctx.contentResolver.getType(uri) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            ok()
        } catch (_: ActivityNotFoundException) {
            422 to error("No app on this phone can open this file.")
        } catch (_: SecurityException) {
            422 to error("This file was moved or deleted. Look in Downloads / Gaday downloader.")
        }
    }

    private fun shareFile(job: Job): Pair<Int, String> {
        val uris = job.uris.map { Uri.parse(it) }
        if (uris.isEmpty()) return 404 to error("That file is no longer available.")
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        send.type = job.mime ?: "*/*"
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return ok()
    }

    private fun removeJob(id: String, deleteFile: Boolean): Pair<Int, String> {
        val job = jobs[id] ?: return 404 to error("That download is no longer in the list.")
        if (job.isActive) {
            cancel(job)
            return ok()
        }
        if (deleteFile && job.status == "done") {
            try {
                if (job.format == "file" && job.dmId >= 0) {
                    dm().remove(job.dmId)
                } else {
                    job.uris.forEach { ctx.contentResolver.delete(Uri.parse(it), null, null) }
                }
            } catch (_: SecurityException) {
                return 422 to error("Android didn't allow deleting this file. Delete it in the Files app instead.")
            } catch (_: Exception) {
            }
        }
        jobs.remove(id)
        File(root, id).deleteRecursively()
        saveHistory()
        notifyActive()
        return ok()
    }

    private fun safeName(name: String): String =
        name.replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001f]"), "").trim(' ', '.').take(120).ifBlank { "download" }

    // ------------------------------------------------------------ errors

    private val ansi = Regex("\u001B\\[[0-9;]*[A-Za-z]")

    private fun cleanError(e: Throwable): String {
        val msg = ansi.replace(e.message ?: e.toString(), "").trim()
        val line = msg.lines().lastOrNull { "ERROR:" in it } ?: msg.lines().firstOrNull { it.isNotBlank() } ?: msg
        var m = line.replace(Regex("^.*?ERROR:\\s*"), "")
        m = m.replace(Regex("^\\[[^\\]]+\\]\\s*[\\w-]*:\\s*"), "")
        val low = m.lowercase()
        return when {
            "sign in to confirm" in low || "not a bot" in low ->
                "YouTube is asking for a sign-in. Try again in a few minutes, or switch between Wi-Fi and mobile data."
            "private video" in low -> "This video is private."
            "video unavailable" in low || "this video is not available" in low -> "This video is unavailable."
            "unsupported url" in low -> "That link isn't supported. Paste a video or playlist link."
            "unable to resolve host" in low || "network is unreachable" in low || "name or service not known" in low ||
                "temporary failure in name resolution" in low || "unable to download webpage" in low ->
                "Couldn't reach that site. Check the link and your internet connection."
            "http error 404" in low -> "That file no longer exists (HTTP 404)."
            else -> m.take(300).ifBlank { "Something went wrong." }
        }
    }

    private companion object {
        // public trackers and a DHT starting point, so magnet links with few or no trackers still find peers
        const val PUBLIC_TRACKERS = "udp://tracker.opentrackr.org:1337/announce,udp://open.demonii.com:1337/announce," +
            "udp://open.stealth.si:80/announce,udp://tracker.torrent.eu.org:451/announce,udp://exodus.desync.com:6969/announce," +
            "udp://explodie.org:6969/announce,udp://tracker.dler.org:6969/announce,udp://tracker.openbittorrent.com:6969/announce," +
            "https://tracker.tamersunion.org:443/announce"
        const val DHT_ENTRY = "dht.transmissionbt.com:6881"
        const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    }
}

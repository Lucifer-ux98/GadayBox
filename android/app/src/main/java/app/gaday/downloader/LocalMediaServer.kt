package app.gaday.downloader

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * A tiny web server that only answers to this phone (127.0.0.1). The background-audio player (Android's MediaPlayer)
 * reads the same streams the page plays, through the app's own stream proxy, so it gets the right headers and ranges.
 */
class LocalMediaServer(private val backend: Backend) {

    private var server: ServerSocket? = null

    @Synchronized
    fun ensureStarted(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        server = s
        thread(isDaemon = true, name = "gaday-media-server") {
            while (!s.isClosed) {
                try {
                    val c = s.accept()
                    thread(isDaemon = true) { handle(c) }
                } catch (_: Exception) {
                    break
                }
            }
        }
        return s.localPort
    }

    private fun handle(socket: Socket) {
        try {
            socket.use { sock ->
                sock.soTimeout = 30_000
                val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val first = reader.readLine() ?: return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i > 0) headers[line.substring(0, i).trim()] = line.substring(i + 1).trim()
                }
                val parts = first.split(' ')
                if (parts.size < 2) return
                val path = parts[1].substringBefore('?')
                val resp = try {
                    when {
                        path.startsWith("/stream/") -> backend.openStream(path.removePrefix("/stream/"), headers)
                        path.startsWith("/tempfile/") -> backend.openTempFile(path.removePrefix("/tempfile/"), headers)
                        else -> null
                    }
                } catch (_: Exception) {
                    null
                }
                val out = sock.getOutputStream().buffered()
                if (resp == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val sb = StringBuilder()
                sb.append("HTTP/1.1 ").append(resp.statusCode).append(' ')
                    .append(resp.reasonPhrase.takeUnless { it.isNullOrBlank() } ?: "OK").append("\r\n")
                sb.append("Content-Type: ").append(resp.mimeType ?: "application/octet-stream").append("\r\n")
                resp.responseHeaders?.forEach { (k, v) ->
                    if (!k.equals("content-type", true)) sb.append(k).append(": ").append(v).append("\r\n")
                }
                sb.append("Connection: close\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                if (parts[0].equals("HEAD", true)) {
                    resp.data?.close()
                } else {
                    resp.data?.use { it.copyTo(out, 64 * 1024) }
                }
                out.flush()
            }
        } catch (_: IOException) {
            // the player closed the connection (seeking or stopping): normal
        } catch (_: Exception) {
        }
    }
}

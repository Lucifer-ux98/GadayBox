package app.gaday.downloader

/**
 * Reads the list of files inside a .torrent (the details a magnet link fetches from other people), so the
 * user can pick which files to download. Pure Kotlin, no Android classes.
 */
object Torrent {
    class Entry(val index: Int, val path: String, val size: Long)
    class Contents(val name: String, val files: List<Entry>) {
        val total: Long get() = files.sumOf { it.size }
    }

    private class Reader(val d: ByteArray) {
        var i = 0
        fun value(): Any {
            when (d[i].toInt().toChar()) {
                'i' -> {
                    val end = d.indexOf('e'.code.toByte(), i)
                    val n = String(d, i + 1, end - i - 1, Charsets.ISO_8859_1).toLong()
                    i = end + 1
                    return n
                }
                'l' -> {
                    i++
                    val out = ArrayList<Any>()
                    while (d[i].toInt().toChar() != 'e') out.add(value())
                    i++
                    return out
                }
                'd' -> {
                    i++
                    val out = LinkedHashMap<String, Any>()
                    while (d[i].toInt().toChar() != 'e') {
                        val k = String(bytes(), Charsets.ISO_8859_1)
                        out[k] = value()
                    }
                    i++
                    return out
                }
                else -> return bytes()
            }
        }

        private fun ByteArray.indexOf(b: Byte, from: Int): Int {
            for (k in from until size) if (this[k] == b) return k
            throw IllegalArgumentException("Not a torrent")
        }

        fun bytes(): ByteArray {
            val colon = d.indexOf(':'.code.toByte(), i)
            val n = String(d, i, colon - i, Charsets.ISO_8859_1).toInt()
            val out = d.copyOfRange(colon + 1, colon + 1 + n)
            i = colon + 1 + n
            return out
        }
    }

    private fun text(v: Any?): String = when (v) {
        is ByteArray -> String(v, Charsets.UTF_8)
        null -> ""
        else -> v.toString()
    }

    /** Throws IllegalArgumentException if the data isn't a torrent. */
    @Suppress("UNCHECKED_CAST")
    fun parse(raw: ByteArray): Contents {
        try {
            val meta = Reader(raw).value() as Map<String, Any>
            val info = meta["info"] as Map<String, Any>
            val name = text(info["name.utf-8"] ?: info["name"])
            val files = ArrayList<Entry>()
            val list = info["files"] as List<Map<String, Any>>?
            if (list != null) {
                list.forEachIndexed { k, f ->
                    val attr = text(f["attr"])
                    if (attr.contains('p')) return@forEachIndexed            // padding files aren't real files
                    val parts = (f["path.utf-8"] ?: f["path"]) as List<Any>
                    files.add(Entry(k + 1, parts.joinToString("/") { text(it) }, (f["length"] as Long)))
                }
            } else {
                files.add(Entry(1, name, info["length"] as Long))
            }
            return Contents(name, files)
        } catch (e: Exception) {
            throw IllegalArgumentException("That isn't a valid torrent.", e)
        }
    }
}

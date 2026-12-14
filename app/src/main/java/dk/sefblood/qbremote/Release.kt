package dk.sefblood.qbremote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Parses release names: "Movie.Name.2023.1080p.BluRay.x265" -> title, year, resolution, tags. */
object Release {
    data class Info(val title: String, val year: Int?, val res: String?, val tags: List<String>) {
        val rank get() = when (res) { "2160p" -> 4; "1080p" -> 3; "720p" -> 2; null -> 0; else -> 1 }
    }

    private val YEAR = Regex("(?<![0-9])(19[2-9][0-9]|20[0-4][0-9])(?![0-9p])")
    private val RES = Regex("(?i)(?<![0-9a-z])(2160p|4k|uhd|1080p|1080i|720p|576p|480p)(?![0-9a-z])")
    private val TAGS = listOf("REMUX", "BluRay", "WEB-DL", "WEBRip", "HDR", "DV", "x265", "HEVC", "x264", "HDTV", "DVDRip", "CAM", "TS")

    fun parse(name: String): Info {
        val n = name.replace('.', ' ').replace('_', ' ').replace(Regex("\\s+"), " ").trim()
        val y = YEAR.find(n)
        val r = RES.find(n)
        val res = r?.value?.lowercase()?.let { if (it == "4k" || it == "uhd") "2160p" else if (it == "1080i") "1080p" else it }
        val cut = listOfNotNull(y?.range?.first, r?.range?.first).minOrNull()
        var title = (if (cut != null && cut > 1) n.substring(0, cut) else n)
            .replace(Regex("[\\[(].*?[\\])]"), " ").replace(Regex("[\\[(\\-–:|]+\\s*$"), "").trim()
        if (title.isEmpty()) title = n.take(80)
        val upper = n.uppercase()
        val tags = TAGS.filter { Regex("(?<![A-Z0-9])" + Regex.escape(it.uppercase()) + "(?![A-Z0-9])").containsMatchIn(upper) }
        return Info(title, y?.value?.toIntOrNull(), res, tags.take(3))
    }
}

/** BitTorrent info-hash from a magnet link (hex or base32), lower-case hex. */
object Magnet {
    fun btih(url: String): String? {
        val v = Regex("(?i)urn:btih:([a-z0-9]+)").find(url)?.groupValues?.get(1) ?: return null
        return when (v.length) {
            40 -> v.lowercase()
            32 -> base32ToHex(v.uppercase())
            else -> null
        }
    }

    private fun base32ToHex(s: String): String? {
        val alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val out = StringBuilder()
        var buf = 0; var bits = 0
        for (ch in s) {
            val i = alpha.indexOf(ch); if (i < 0) return null
            buf = (buf shl 5) or i; bits += 5
            if (bits >= 8) { bits -= 8; out.append("%02x".format((buf shr bits) and 0xFF)) }
        }
        return out.toString()
    }
}

/** Optional movie posters from TMDB (needs the user's own free API key). Small in-memory caches only. */
class Posters(private val scope: CoroutineScope, private val onReady: () -> Unit) {
    private val urls = HashMap<String, String?>()
    private val pending = HashSet<String>()
    private val bitmaps = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun bind(iv: ImageView, apiKey: String, title: String, year: Int?) {
        val k = title.lowercase() + "|" + (year ?: "")
        iv.tag = k
        iv.setImageDrawable(null)
        if (apiKey.isBlank()) return
        if (urls.containsKey(k)) {
            val u = urls[k] ?: return
            val b = bitmaps.get(u)
            if (b != null) iv.setImageBitmap(b) else fetchBitmap(u)
            return
        }
        if (!pending.add(k)) return
        scope.launch {
            val u = withContext(Dispatchers.IO) { runCatching { lookup(apiKey, title, year) }.getOrNull() }
            urls[k] = u
            pending.remove(k)
            if (u != null) fetchBitmap(u)
        }
    }

    private val loading = HashSet<String>()
    private fun fetchBitmap(u: String) {
        if (!loading.add(u)) return
        scope.launch {
            val b = withContext(Dispatchers.IO) {
                runCatching {
                    val c = URL(u).openConnection() as HttpURLConnection
                    c.connectTimeout = 5000; c.readTimeout = 8000
                    try { c.inputStream.use { BitmapFactory.decodeStream(it) } } finally { c.disconnect() }
                }.getOrNull()
            }
            loading.remove(u)
            if (b != null) { bitmaps.put(u, b); onReady() }
        }
    }

    private fun lookup(key: String, title: String, year: Int?): String? {
        var url = "https://api.themoviedb.org/3/search/movie?include_adult=false&query=" + URLEncoder.encode(title, "UTF-8")
        if (year != null) url += "&year=$year"
        val bearer = key.length > 40
        if (!bearer) url += "&api_key=" + URLEncoder.encode(key, "UTF-8")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 8000
        if (bearer) c.setRequestProperty("Authorization", "Bearer $key")
        try {
            if (c.responseCode != 200) return null
            val arr = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONArray("results") ?: return null
            for (i in 0 until minOf(arr.length(), 3)) {
                val p = arr.getJSONObject(i).optString("poster_path")
                if (p.isNotEmpty() && p != "null") return "https://image.tmdb.org/t/p/w185$p"
            }
            return null
        } finally { c.disconnect() }
    }
}

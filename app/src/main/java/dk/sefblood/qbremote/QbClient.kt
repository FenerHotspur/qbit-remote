package dk.sefblood.qbremote

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class AuthException(msg: String) : IOException(msg)
class HttpException(val code: Int, msg: String) : IOException(msg)

data class Torrent(
    val hash: String,
    val name: String,
    val state: String,
    val progress: Double,
    val dlspeed: Long,
    val upspeed: Long,
    val eta: Long,
    val size: Long,
    val downloaded: Long,
    val uploaded: Long,
    val ratio: Double,
    val seeds: Int,
    val peers: Int,
    val addedOn: Long,
    val magnet: String,
    val savePath: String,
) {
    val isPaused get() = state.startsWith("paused") || state.startsWith("stopped")
    val isComplete get() = progress >= 0.9999
    val isError get() = state == "error" || state == "missingFiles"

    companion object {
        fun from(o: JSONObject) = Torrent(
            hash = o.optString("hash"),
            name = o.optString("name"),
            state = o.optString("state"),
            progress = o.optDouble("progress", 0.0),
            dlspeed = o.optLong("dlspeed"),
            upspeed = o.optLong("upspeed"),
            eta = o.optLong("eta"),
            size = o.optLong("size"),
            downloaded = o.optLong("downloaded"),
            uploaded = o.optLong("uploaded"),
            ratio = o.optDouble("ratio", 0.0),
            seeds = o.optInt("num_seeds"),
            peers = o.optInt("num_leechs"),
            addedOn = o.optLong("added_on"),
            magnet = o.optString("magnet_uri"),
            savePath = o.optString("save_path"),
        )
    }
}

data class Transfer(val dl: Long, val up: Long)

data class SearchHit(val name: String, val url: String, val size: Long, val seeds: Int, val leechers: Int, val engine: String)
data class SearchPlugin(val name: String, val fullName: String, val enabled: Boolean, val version: String)

/** Minimal qBittorrent Web API v2 client (HttpURLConnection, no extra libraries). Blocking: call from IO. */
class QbClient(val base: String) {
    @Volatile private var cookie: String? = null
    var appVersion = ""; private set
    private var useStartStop = false // qBittorrent 5.x renamed pause/resume -> stop/start

    val host: String get() = base.substringAfter("://")

    private fun open(path: String, method: String, timeout: Int): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = timeout
        c.readTimeout = timeout + 4000
        c.useCaches = false
        c.instanceFollowRedirects = false
        cookie?.let { c.setRequestProperty("Cookie", it) }
        return c
    }

    private fun read(c: HttpURLConnection): Pair<Int, String> {
        val code = c.responseCode
        val stream = if (code < 400) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        return code to text
    }

    private fun check(code: Int, text: String): String {
        if (code == 401 || code == 403) throw AuthException("Not logged in")
        if (code >= 400) throw HttpException(code, "HTTP $code ${text.take(80)}")
        return text
    }

    fun get(path: String, timeout: Int = 4000): String {
        val c = open(path, "GET", timeout)
        try { val (code, t) = read(c); return check(code, t) } finally { c.disconnect() }
    }

    fun post(path: String, form: Map<String, String>, timeout: Int = 5000): String {
        val c = open(path, "POST", timeout)
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = form.entries.joinToString("&") { enc(it.key) + "=" + enc(it.value) }
            c.outputStream.use { it.write(body.toByteArray()) }
            val (code, t) = read(c)
            return check(code, t)
        } finally { c.disconnect() }
    }

    /** Returns true on success, false on wrong credentials. Throws AuthException if qBittorrent banned this IP. */
    fun login(user: String, pass: String): Boolean {
        val c = open("/api/v2/auth/login", "POST", 5000)
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use { it.write("username=${enc(user)}&password=${enc(pass)}".toByteArray()) }
            val (code, text) = read(c)
            if (code == 403) throw AuthException("Too many failed logins — qBittorrent has temporarily blocked this phone")
            if (code >= 400) throw HttpException(code, "Login failed (HTTP $code)")
            // qBittorrent 4.x/5.0 answer "Ok." on success; 5.3+ may answer with an empty body (204). "Fails." = wrong login.
            if (text.trim().equals("Fails.", ignoreCase = true)) return false
            val sid = c.headerFields.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value }
                .map { it.substringBefore(';').trim() }
                .firstOrNull { it.substringBefore('=').contains("SID", ignoreCase = true) }
            if (sid != null) cookie = sid
            return true
        } finally { c.disconnect() }
    }

    fun loadVersions() {
        appVersion = get("/api/v2/app/version").trim()
        val api = runCatching { get("/api/v2/app/webapiVersion").trim() }.getOrDefault("")
        useStartStop = versionAtLeast(api, 2, 11)
    }

    fun torrents(): List<Torrent> {
        val arr = JSONArray(get("/api/v2/torrents/info?sort=added_on&reverse=true"))
        return List(arr.length()) { Torrent.from(arr.getJSONObject(it)) }
    }

    fun transfer(): Transfer {
        val o = JSONObject(get("/api/v2/transfer/info"))
        return Transfer(o.optLong("dl_info_speed"), o.optLong("up_info_speed"))
    }

    fun pause(hashes: String) = stateAction(hashes, newName = "stop", oldName = "pause")
    fun resume(hashes: String) = stateAction(hashes, newName = "start", oldName = "resume")

    private fun stateAction(hashes: String, newName: String, oldName: String) {
        val first = if (useStartStop) newName else oldName
        try {
            post("/api/v2/torrents/$first", mapOf("hashes" to hashes))
        } catch (e: HttpException) {
            if (e.code != 404) throw e
            useStartStop = !useStartStop
            post("/api/v2/torrents/${if (useStartStop) newName else oldName}", mapOf("hashes" to hashes))
        }
    }

    fun forceStart(hash: String) { post("/api/v2/torrents/setForceStart", mapOf("hashes" to hash, "value" to "true")) }
    fun recheck(hash: String) { post("/api/v2/torrents/recheck", mapOf("hashes" to hash)) }
    fun delete(hash: String, withFiles: Boolean) {
        post("/api/v2/torrents/delete", mapOf("hashes" to hash, "deleteFiles" to withFiles.toString()))
    }

    /** Adds magnet link(s) (newline separated) or a .torrent file. Returns true if qBittorrent accepted it. */
    // ---- Search (runs qBittorrent's own search plugins on the PC) ----

    fun searchStart(pattern: String, category: String): Int =
        JSONObject(post("/api/v2/search/start", mapOf("pattern" to pattern, "plugins" to "enabled", "category" to category))).getInt("id")

    /** Returns new hits from [offset] and whether the search is still running. */
    fun searchResults(id: Int, offset: Int): Pair<List<SearchHit>, Boolean> {
        val o = JSONObject(get("/api/v2/search/results?id=$id&limit=500&offset=$offset"))
        val arr = o.optJSONArray("results") ?: JSONArray()
        val list = List(arr.length()) {
            val r = arr.getJSONObject(it)
            SearchHit(
                name = r.optString("fileName"),
                url = r.optString("fileUrl"),
                size = r.optLong("fileSize", -1),
                seeds = r.optInt("nbSeeders"),
                leechers = r.optInt("nbLeechers"),
                engine = r.optString("engineName").ifEmpty { r.optString("siteUrl").substringAfter("://").removePrefix("www.").substringBefore('/') },
            )
        }
        return list to (o.optString("status") == "Running")
    }

    fun searchStop(id: Int) { runCatching { post("/api/v2/search/stop", mapOf("id" to id.toString())) } }
    fun searchDelete(id: Int) { runCatching { post("/api/v2/search/delete", mapOf("id" to id.toString())) } }

    fun plugins(): List<SearchPlugin> {
        val arr = JSONArray(get("/api/v2/search/plugins"))
        return List(arr.length()) {
            val p = arr.getJSONObject(it)
            SearchPlugin(p.optString("name"), p.optString("fullName"), p.optBoolean("enabled"), p.optString("version"))
        }
    }
    fun enablePlugin(name: String, enable: Boolean) { post("/api/v2/search/enablePlugin", mapOf("names" to name, "enable" to enable.toString())) }
    fun installPlugin(url: String) { post("/api/v2/search/installPlugin", mapOf("sources" to url)) }
    fun updatePlugins() { post("/api/v2/search/updatePlugins", emptyMap()) }
    fun defaultSavePath(): String = get("/api/v2/app/defaultSavePath").trim()

    fun add(urls: String? = null, file: ByteArray? = null, fileName: String = "file.torrent", paused: Boolean = false, savePath: String? = null): Boolean {
        val boundary = "----qbremote" + System.nanoTime()
        val out = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        if (urls != null) field("urls", urls)
        if (file != null) {
            val safe = fileName.replace("\"", "")
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"$safe\"\r\nContent-Type: application/x-bittorrent\r\n\r\n".toByteArray())
            out.write(file)
            out.write("\r\n".toByteArray())
        }
        if (paused) { field("paused", "true"); field("stopped", "true") }
        if (!savePath.isNullOrBlank()) { field("savepath", savePath); field("autoTMM", "false") }
        out.write("--$boundary--\r\n".toByteArray())

        val c = open("/api/v2/torrents/add", "POST", 8000)
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            c.outputStream.use { it.write(out.toByteArray()) }
            val (code, text) = read(c)
            if (code == 415) return false
            check(code, text)
            return !text.trim().equals("Fails.", ignoreCase = true)
        } finally { c.disconnect() }
    }

    companion object {
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        fun versionAtLeast(v: String, major: Int, minor: Int): Boolean {
            val p = v.trim().removePrefix("v").split('.').mapNotNull { it.toIntOrNull() }
            if (p.isEmpty()) return false
            return p[0] > major || (p[0] == major && (p.getOrElse(1) { 0 }) >= minor)
        }
    }
}

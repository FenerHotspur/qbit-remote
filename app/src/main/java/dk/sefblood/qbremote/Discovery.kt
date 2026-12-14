package dk.sefblood.qbremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

/**
 * Finds qBittorrent's Web UI on the local network.
 * qBittorrent does not announce itself over mDNS, so we scan the phone's Wi-Fi subnet
 * (max /24) on common Web UI ports and fingerprint the response. Read-only: never logs in.
 */
object Discovery {
    data class Found(val base: String, val needsAuth: Boolean, val version: String) {
        val host get() = base.substringAfter("://")
    }

    private val PORTS = intArrayOf(8080, 8081, 8090, 8888, 9090, 8000, 8082)

    fun localSubnet(ctx: Context): Pair<Inet4Address, Int>? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val nets = (listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()).distinct()
        for (n in nets) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            for (la in lp.linkAddresses) {
                val a = la.address
                if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) return a to la.prefixLength
            }
        }
        return null
    }

    fun onWifi(ctx: Context) = localSubnet(ctx) != null

    private fun hosts(ip: Inet4Address, prefix: Int): List<String> {
        val b = ip.address
        val me = ((b[0].toInt() and 255) shl 24) or ((b[1].toInt() and 255) shl 16) or
                ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255)
        val p = prefix.coerceIn(24, 30)
        val mask = -1 shl (32 - p)
        val net = me and mask
        val count = 1 shl (32 - p)
        val out = ArrayList<String>(count)
        for (i in 1 until count - 1) {
            val a = net + i
            if (a == me) continue
            out += "${(a ushr 24) and 255}.${(a ushr 16) and 255}.${(a ushr 8) and 255}.${a and 255}"
        }
        return out
    }

    private fun httpGet(url: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 1500
        c.readTimeout = 2500
        c.instanceFollowRedirects = false
        try {
            val code = c.responseCode
            val s = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return code to s.take(8000)
        } finally { c.disconnect() }
    }

    /** Blocking. Returns a match if host:port is a qBittorrent Web UI. */
    fun probe(host: String, port: Int, connectTimeout: Int = 600): Found? {
        try { Socket().use { it.connect(InetSocketAddress(host, port), connectTimeout) } } catch (e: IOException) { return null }
        val base = "http://$host:$port"
        return try {
            val (code, body) = httpGet("$base/api/v2/app/version")
            val v = body.trim()
            when {
                code == 200 && v.matches(Regex("v?\\d+\\.\\d+.*")) && v.length < 40 -> Found(base, false, v)
                code == 401 || code == 403 -> {
                    val (_, page) = httpGet("$base/")
                    if (page.contains("qBittorrent", ignoreCase = true)) Found(base, true, "") else null
                }
                else -> null
            }
        } catch (e: IOException) { null }
    }

    /** Scans the Wi-Fi subnet. [preferHost] (last known IP) is checked first. */
    suspend fun scan(ctx: Context, preferHost: String?): List<Found> = coroutineScope {
        val sub = localSubnet(ctx) ?: return@coroutineScope emptyList()
        val all = hosts(sub.first, sub.second)
        val list = if (preferHost != null && preferHost in all) listOf(preferHost) + (all - preferHost) else all
        val sem = Semaphore(64)
        for (port in PORTS) {
            val res = list.map { h -> async(Dispatchers.IO) { sem.withPermit { probe(h, port) } } }
                .awaitAll().filterNotNull()
            if (res.isNotEmpty()) return@coroutineScope res
        }
        emptyList()
    }
}

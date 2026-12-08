package com.adamsbuilds.valflix.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.HttpResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/**
 * Talking to TVs and Rokus over the Wi-Fi itself. Phones can quietly send traffic over mobile data
 * instead (when the Wi-Fi looks slow, say), which never reaches a TV in the house; everything
 * here goes through the Wi-Fi connection.
 */
object CastNet {
    @Volatile private var appContext: Context? = null

    fun init(context: Context) { appContext = context.applicationContext }

    /** The Wi-Fi (or Ethernet) connection, if the phone has one. */
    fun lan(): Network? {
        val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }
    }

    /** The phone's own address on the Wi-Fi and its network size ("/24"), for the Roku scan. */
    fun ownAddress(): Pair<Inet4Address, Int>? {
        val cm = appContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val n = lan() ?: return null
        val la = cm.getLinkProperties(n)?.linkAddresses ?: return null
        return la.firstNotNullOfOrNull { a -> (a.address as? Inet4Address)?.let { it to a.prefixLength } }
    }

    private fun client(timeoutSec: Long): OkHttpClient {
        val b = OkHttpClient.Builder()
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
        lan()?.let { b.socketFactory(it.socketFactory) }
        return b.build()
    }

    private suspend fun run(request: Request, timeoutSec: Long): HttpResult = withContext(Dispatchers.IO) {
        try {
            client(timeoutSec).newCall(request).execute().use { r ->
                HttpResult(r.code, r.body?.string().orEmpty(), r.headers.toMultimap().mapKeys { it.key.lowercase() }.mapValues { it.value.firstOrNull().orEmpty() })
            }
        } catch (e: Exception) {
            HttpResult(-1, e.message.orEmpty())
        }
    }

    suspend fun get(url: String, timeoutSec: Long = 4): HttpResult = run(Request.Builder().url(url).build(), timeoutSec)

    suspend fun post(url: String, body: String, contentType: String, headers: Map<String, String> = emptyMap(), timeoutSec: Long = 8): HttpResult {
        val b = Request.Builder().url(url).post(body.toRequestBody(contentType.toMediaType()))
        headers.forEach { (k, v) -> b.header(k, v) }
        return run(b.build(), timeoutSec)
    }

    /** Whether something answers on [port] at [host] (a quick connect, nothing sent). */
    suspend fun open(host: String, port: Int, timeoutMs: Int): Boolean = withContext(Dispatchers.IO) {
        try {
            val s = lan()?.socketFactory?.createSocket() ?: java.net.Socket()
            s.use { it.connect(InetSocketAddress(host, port), timeoutMs); true }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Every address on the phone's own Wi-Fi (up to 254 of them), checked for a Roku's control port
     * (8060). Finds Rokus the broadcast search misses; quick, since most addresses don't answer.
     */
    suspend fun scanForRokus(): List<String> {
        val (me, prefix) = ownAddress() ?: return emptyList()
        // Larger home networks are still scanned only around the phone's own address (its /24).
        if (prefix < 16) return emptyList()
        val b = me.address
        val mine = b[3].toInt() and 0xff
        val hosts = (1..254).filter { it != mine }.map { "${b[0].toInt() and 0xff}.${b[1].toInt() and 0xff}.${b[2].toInt() and 0xff}.$it" }
        val gate = Semaphore(48)
        return coroutineScope {
            hosts.map { h -> async { gate.withPermit { h.takeIf { open(h, 8060, 350) } } } }.awaitAll().filterNotNull()
        }.also { AppLog.i("cast", "Roku scan of ${hosts.size} addresses: port 8060 open on ${it.ifEmpty { listOf("none") }.joinToString()}") }
    }
}

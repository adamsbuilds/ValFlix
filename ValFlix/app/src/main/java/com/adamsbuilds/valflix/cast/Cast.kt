package com.adamsbuilds.valflix.cast

import android.content.Context
import android.net.wifi.WifiManager
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import com.adamsbuilds.valflix.core.urlEncode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

/** What a cast device is: a DLNA TV or box, a Roku, or a Chromecast / Google TV. */
enum class CastKind(val label: String) { DLNA("TV (DLNA)"), ROKU("Roku"), CHROMECAST("Chromecast") }

/** A device on the network ValFlix can send a video to. */
data class CastDevice(
    val id: String,
    val name: String,
    val kind: CastKind,
    /** DLNA: the AVTransport control address. Roku: its ECP address (http://ip:8060/). Chromecast: the route id. */
    val address: String,
    /** DLNA: the AVTransport service type it answers to (version 1 or 2). */
    val serviceType: String = "",
    val manufacturer: String = "",
)

/** What's being sent. [mime] matters for DLNA TVs, which often refuse a type they don't expect. */
data class CastMedia(val url: String, val title: String, val subtitle: String, val posterUrl: String?, val mime: String)

data class CastStatus(val positionMs: Long, val durationMs: Long, val playing: Boolean, val finished: Boolean)

/** Controls for whatever's playing on the device. */
interface CastTarget {
    val device: CastDevice
    /** Roku can't jump to a point in the video, so it starts from the beginning. */
    val canSeek: Boolean
    suspend fun start(media: CastMedia, startMs: Long): Boolean
    suspend fun pause()
    suspend fun resume()
    suspend fun seekTo(ms: Long)
    suspend fun status(): CastStatus?
    suspend fun stop()
    /** The video ended on the device by itself: let go of it (nothing to do for most devices). */
    suspend fun release() {}
    /** Why the last command didn't work, in words for the person casting (null when nothing's wrong). */
    val problem: String? get() = null
    /** Something the person should do on the device after [stop] (null when nothing). */
    val stopNote: String? get() = null
}

object CastMime {
    /** A type for the file, from its name or address (DLNA TVs check it). */
    fun of(nameOrUrl: String): String {
        val n = nameOrUrl.substringBefore('?').lowercase()
        return when {
            n.endsWith(".mkv") -> "video/x-matroska"
            n.endsWith(".m3u8") || ".m3u8" in nameOrUrl -> "application/x-mpegURL"
            n.endsWith(".webm") -> "video/webm"
            n.endsWith(".avi") -> "video/x-msvideo"
            n.endsWith(".ts") || n.endsWith(".m2ts") -> "video/mp2t"
            n.endsWith(".mov") -> "video/quicktime"
            else -> "video/mp4"
        }
    }

    /** Roku's name for the format. */
    fun rokuFormat(mime: String): String = when (mime) {
        "video/x-matroska" -> "mkv"
        "application/x-mpegURL" -> "hls"
        "video/webm" -> "webm"
        "video/quicktime" -> "mov"
        else -> "mp4"
    }
}

/**
 * Finds DLNA renderers and Rokus on the Wi-Fi with SSDP (the network's "who's there?" broadcast),
 * kept on the Wi-Fi connection and asked repeatedly, since single broadcasts often go missing.
 * Rokus are also found by checking each address for their control port, and by addresses added by
 * hand. Chromecasts are found separately, through Google's Cast library ([Chromecast]).
 */
object Ssdp {
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val ROKU = "roku:ecp"
    const val DIAL = "urn:dial-multiscreen-org:service:dial:1"

    /** Each answer is logged once, however many rounds the search runs while the list is open. */
    private val loggedAnswers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** One SSDP answer's headers (names upper-cased). */
    fun parseResponse(text: String): Map<String, String> =
        text.split("\r\n", "\n").drop(1).mapNotNull { line ->
            val i = line.indexOf(':')
            if (i <= 0) null else line.substring(0, i).trim().uppercase() to line.substring(i + 1).trim()
        }.toMap()

    /**
     * Asks the network every second over [timeoutMs] (answers come back to the asking socket), and
     * listens for the announcements devices send by themselves. One entry per LOCATION; each answer
     * is logged once, so a log shows exactly who replied.
     */
    suspend fun search(context: Context, targets: List<String>, timeoutMs: Long = 6000): List<Map<String, String>> = withContext(Dispatchers.IO) {
        CastNet.init(context)
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching { wifi?.createMulticastLock("valflix-cast")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        val found = LinkedHashMap<String, Map<String, String>>()
        val lan = CastNet.lan()
        if (lan == null) AppLog.w("cast", "no Wi-Fi connection: TVs and Rokus can't be found")
        fun take(text: String, from: String) {
            val headers = parseResponse(text)
            val loc = headers["LOCATION"] ?: return
            if (found.putIfAbsent(loc, headers) == null && loggedAnswers.add(loc)) {
                AppLog.i("cast", "answer from $from: ${headers["ST"] ?: headers["NT"] ?: "?"} · ${headers["SERVER"].orEmpty().take(60)} · $loc")
            }
        }
        // Announcements ("NOTIFY") arrive on the shared SSDP port; joining it may fail if something else holds it.
        val listener = runCatching {
            java.net.MulticastSocket(null).apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(1900))
                soTimeout = 150
                lan?.let { runCatching { it.bindSocket(this) } }
                joinGroup(InetAddress.getByName("239.255.255.250"))
            }
        }.getOrNull()
        try {
            DatagramSocket().use { sock ->
                lan?.let { runCatching { it.bindSocket(sock) }.onFailure { e -> AppLog.w("cast", "couldn't keep the search on Wi-Fi: ${e.message}") } }
                sock.soTimeout = 150
                val group = InetAddress.getByName("239.255.255.250")
                val end = System.currentTimeMillis() + timeoutMs
                var nextSend = 0L
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < end) {
                    if (System.currentTimeMillis() >= nextSend) {
                        targets.forEach { st ->
                            val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: $st\r\n\r\n".toByteArray()
                            runCatching { sock.send(DatagramPacket(msg, msg.size, group, 1900)) }
                        }
                        nextSend = System.currentTimeMillis() + 1000
                    }
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        take(String(packet.data, 0, packet.length), packet.address.hostAddress.orEmpty())
                    } catch (_: SocketTimeoutException) {
                    }
                    if (listener != null) try {
                        val packet = DatagramPacket(buf, buf.size)
                        listener.receive(packet)
                        val text = String(packet.data, 0, packet.length)
                        if (text.startsWith("NOTIFY")) take(text, packet.address.hostAddress.orEmpty())
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.w("cast", "network search failed: ${e.message}")
        } finally {
            runCatching { listener?.close() }
            runCatching { lock?.release() }
        }
        found.values.toList()
    }

    /** A Roku's name, from its device info (null when the address isn't a Roku). */
    suspend fun rokuAt(host: String): CastDevice? {
        val r = CastNet.get("http://$host:8060/query/device-info", timeoutSec = 3)
        if (!r.ok || !r.body.contains("<device-info")) return null
        val name = Upnp.tag(r.body, "user-device-name")?.takeIf { it.isNotBlank() }
            ?: Upnp.tag(r.body, "friendly-device-name")?.takeIf { it.isNotBlank() }
            ?: Upnp.tag(r.body, "model-name") ?: "Roku"
        val model = Upnp.tag(r.body, "model-name").orEmpty()
        return CastDevice("roku:$host", name, CastKind.ROKU, "http://$host:8060/", manufacturer = listOf("Roku", model).filter { it.isNotBlank() }.joinToString(" "))
    }

    /**
     * Everything found: the broadcast search (DLNA TVs, Rokus, DIAL answers), the Roku scan and
     * Rokus added by hand ([savedRokus]), all at once. Rokus first, since a Roku TV also answers as
     * a DLNA TV.
     */
    suspend fun devices(context: Context, savedRokus: List<String> = emptyList(), scan: Boolean = true): List<CastDevice> = coroutineScope {
        CastNet.init(context)
        val answersJob = async { search(context, listOf(ROKU, AV_TRANSPORT, RENDERER, DIAL)) }
        val scanJob = async { if (scan) runCatching { CastNet.scanForRokus() }.getOrDefault(emptyList()) else emptyList() }
        val answers = answersJob.await()
        val hosts = answers.mapNotNull { a -> a["LOCATION"]?.let { runCatching { URL(it).host }.getOrNull() } }
        // Any address that answered, was scanned open, or was added by hand: is it a Roku?
        val rokuHosts = (savedRokus + scanJob.await() + hosts).distinct()
        val rokus = rokuHosts.map { h -> async { rokuAt(h) } }.mapNotNull { it.await() }
        val out = LinkedHashMap<String, CastDevice>()
        rokus.forEach { out[it.address.substringAfter("//").substringBefore(":")] = it }
        for (a in answers) {
            if (a["ST"] == ROKU || a["ST"] == DIAL || a["NT"] == DIAL) continue
            val loc = a["LOCATION"] ?: continue
            val host = runCatching { URL(loc).host }.getOrNull() ?: continue
            if (out.containsKey(host)) continue
            val xml = CastNet.get(loc).takeIf { it.ok }?.body ?: continue
            Upnp.renderer(xml, loc)?.let { out[host] = it }
        }
        out.values.toList()
    }
}

/** Reading a UPnP device description (the XML a DLNA TV publishes about itself). */
object Upnp {
    fun tag(xml: String, name: String): String? =
        Regex("<(?:\\w+:)?$name>(.*?)</(?:\\w+:)?$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()?.let(::unescape)

    /** A DLNA renderer that can be told what to play (AVTransport), or null. */
    fun renderer(xml: String, location: String): CastDevice? {
        val services = Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { it.groupValues[1] }
        val av = services.firstOrNull { tag(it, "serviceType").orEmpty().startsWith("urn:schemas-upnp-org:service:AVTransport:") } ?: return null
        val control = tag(av, "controlURL") ?: return null
        val base = tag(xml, "URLBase")?.takeIf { it.isNotBlank() } ?: location
        val controlUrl = runCatching { URL(URL(base), control).toString() }.getOrNull() ?: return null
        val name = tag(xml, "friendlyName") ?: "TV"
        val maker = tag(xml, "manufacturer").orEmpty()
        val udn = tag(xml, "UDN") ?: controlUrl
        return CastDevice("dlna:$udn", name, CastKind.DLNA, controlUrl, tag(av, "serviceType")!!, maker)
    }

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    /** "1:02:03" for a position in milliseconds (DLNA's time format). */
    fun time(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    }

    /** Milliseconds from "1:02:03" or "01:02:03.500"; null for "NOT_IMPLEMENTED" and the like. */
    fun parseTime(t: String?): Long? {
        val p = t?.trim()?.split(":") ?: return null
        if (p.size != 3) return null
        val h = p[0].toLongOrNull() ?: return null
        val m = p[1].toLongOrNull() ?: return null
        val sec = p[2].toDoubleOrNull() ?: return null
        return ((h * 3600 + m * 60) * 1000 + sec * 1000).toLong()
    }

    /** What the TV is told about the video (some won't play without it). */
    fun didl(media: CastMedia): String =
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${escape(media.title)}</dc:title><upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:${media.mime}:*\">${escape(media.url)}</res></item></DIDL-Lite>"

    fun envelope(serviceType: String, action: String, args: List<Pair<String, String>>): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"$serviceType\">" +
            args.joinToString("") { (k, v) -> "<$k>${escape(v)}</$k>" } +
            "</u:$action></s:Body></s:Envelope>"
}

/** A DLNA TV or box: told what to play through its AVTransport service (SOAP). */
class DlnaTarget(override val device: CastDevice) : CastTarget {
    override val canSeek = true

    private suspend fun call(action: String, vararg args: Pair<String, String>): com.adamsbuilds.valflix.core.HttpResult {
        val all = listOf("InstanceID" to "0") + args
        val r = CastNet.post(
            device.address, Upnp.envelope(device.serviceType, action, all), "text/xml; charset=\"utf-8\"",
            mapOf("SOAPACTION" to "\"${device.serviceType}#$action\""),
        )
        if (!r.ok) AppLog.w("cast", "${device.name}: $action -> HTTP ${r.code} ${Upnp.tag(r.body, "errorDescription") ?: r.body.take(120)}")
        return r
    }

    override suspend fun start(media: CastMedia, startMs: Long): Boolean {
        call("Stop")
        if (!call("SetAVTransportURI", "CurrentURI" to media.url, "CurrentURIMetaData" to Upnp.didl(media)).ok) return false
        if (!call("Play", "Speed" to "1").ok) return false
        if (startMs > 10_000) {
            // Most TVs only take a seek once the video has actually started.
            repeat(20) {
                delay(750)
                val state = Upnp.tag(call("GetTransportInfo").body, "CurrentTransportState")
                if (state == "PLAYING") {
                    call("Seek", "Unit" to "REL_TIME", "Target" to Upnp.time(startMs))
                    return true
                }
            }
        }
        return true
    }

    override suspend fun pause() { call("Pause") }
    override suspend fun resume() { call("Play", "Speed" to "1") }
    override suspend fun seekTo(ms: Long) { call("Seek", "Unit" to "REL_TIME", "Target" to Upnp.time(ms)) }
    override suspend fun stop() { call("Stop") }

    override suspend fun status(): CastStatus? {
        val pos = call("GetPositionInfo").takeIf { it.ok }?.body ?: return null
        val state = Upnp.tag(call("GetTransportInfo").body, "CurrentTransportState").orEmpty()
        return CastStatus(
            Upnp.parseTime(Upnp.tag(pos, "RelTime")) ?: 0L,
            Upnp.parseTime(Upnp.tag(pos, "TrackDuration")) ?: 0L,
            playing = state == "PLAYING" || state == "TRANSITIONING",
            finished = state == "STOPPED" || state == "NO_MEDIA_PRESENT",
        )
    }
}

/**
 * A Roku, through its remote-control API (ECP). Videos go to Roku's built-in "Play on Roku" player, or,
 * on Rokus that no longer have it, to the free Media Assistant app from the Channel Store, which takes
 * the same request. Neither can be told where to start, so videos start from the beginning; the
 * Roku's own remote can fast-forward.
 * Needs Settings › System › Advanced system settings › Control by mobile apps left on.
 */
class RokuTarget(override val device: CastDevice) : CastTarget {
    override val canSeek = false
    private val base get() = device.address

    override var problem: String? = null
        private set

    private companion object {
        const val PLAY_ON_ROKU = "15985"
        const val MEDIA_ASSISTANT = "782875"
        /** Rokus found to be without Play on Roku this session, so it isn't tried each time. */
        val noPlayOnRoku = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        /** Rokus whose Channel Store page for Media Assistant has already been opened this session. */
        val storeOpened = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    }

    private suspend fun post(path: String) =
        CastNet.post(base + path, "", "text/plain").also { r ->
            if (!r.ok) {
                AppLog.w("cast", "${device.name}: ${path.substringBefore('?')} -> HTTP ${r.code} ${r.body.take(120)}")
                problem = when {
                    // Roku OS 14.1+ defaults "Control by mobile apps" to Limited, which refuses these.
                    r.code == 403 || r.body.contains("Limited", true) || r.body.contains("not allowed", true) ->
                        "${device.name} refused it. On the Roku, set Settings › System › Advanced system settings › Control by mobile apps to Enabled."
                    r.code < 0 -> "Couldn't reach ${device.name}. Check it's on and on the same Wi-Fi."
                    else -> null
                }
            } else problem = null
        }

    override suspend fun start(media: CastMedia, startMs: Long): Boolean {
        val q = buildString {
            append("t=v&u=").append(media.url.urlEncode())
            append("&videoName=").append(media.title.urlEncode())
            append("&videoFormat=").append(CastMime.rokuFormat(media.mime))
        }
        if (base !in noPlayOnRoku) {
            val k = media.posterUrl?.let { "&k=" + it.urlEncode() }.orEmpty()
            val sent = post("input/$PLAY_ON_ROKU?$q$k")
            if (sent.ok) return true
            if (sent.code != 404) return false
            val info = CastNet.get(base + "query/device-info").takeIf { it.ok }?.body.orEmpty()
            AppLog.w("cast", "${device.name}: no Play on Roku (has-play-on-roku=${Upnp.tag(info, "has-play-on-roku") ?: "?"}, Roku OS ${Upnp.tag(info, "software-version") ?: "?"}); trying Media Assistant")
            noPlayOnRoku.add(base)
        }
        val apps = CastNet.get(base + "query/apps").takeIf { it.ok }?.body.orEmpty()
        if (Regex("""<app[^>]*\bid="$MEDIA_ASSISTANT"""").containsMatchIn(apps)) {
            // launch (not input) so it starts Media Assistant if it isn't already open.
            val sent = post("launch/$MEDIA_ASSISTANT?$q")
            AppLog.i("cast", "${device.name}: sent to Media Assistant -> HTTP ${sent.code}")
            return sent.ok
        }
        AppLog.w("cast", "${device.name}: Media Assistant isn't installed (${Regex("<app ").findAll(apps).count()} apps listed)")
        val firstTime = storeOpened.add(base)
        if (firstTime) {
            val r = CastNet.post(base + "launch/11?contentID=$MEDIA_ASSISTANT", "", "text/plain")
            AppLog.i("cast", "${device.name}: asked the Channel Store to open Media Assistant -> HTTP ${r.code} ${r.body.take(120)}")
        }
        problem = "${device.name} needs the free Media Assistant app to play casts (this Roku has no Play on Roku). " +
            (if (firstTime) "Its Channel Store page was opened on the TV: add it there, then cast again."
             else "Add it from the Roku Channel Store (search \"Media Assistant\"), then cast again.")
        return false
    }

    private var playingNow = true
    override suspend fun pause() { if (playingNow) post("keypress/Play") }
    override suspend fun resume() { if (!playingNow) post("keypress/Play") }
    override suspend fun seekTo(ms: Long) {}
    override suspend fun stop() { post("keypress/Back") }

    private var lastState: String? = null

    override suspend fun status(): CastStatus? {
        val xml = CastNet.get(base + "query/media-player").takeIf { it.ok }?.body ?: return null
        val state = Regex("<player[^>]*state=\"(\\w+)\"").find(xml)?.groupValues?.get(1).orEmpty()
        if (state != lastState) {
            // The Roku's player as it changes (error="true" and its plugin/format lines say why a video failed).
            lastState = state
            AppLog.i("cast", "${device.name} player: $state · ${xml.substringAfter("<player").replace(Regex("\\s+"), " ").take(400)}")
        }
        fun ms(tag: String) = Upnp.tag(xml, tag)?.substringBefore(' ')?.toLongOrNull() ?: 0L
        playingNow = state == "play" || state == "buffer" || state == "startup"
        return CastStatus(ms("position"), ms("duration"), playingNow, finished = state == "stop" || state == "close")
    }
}

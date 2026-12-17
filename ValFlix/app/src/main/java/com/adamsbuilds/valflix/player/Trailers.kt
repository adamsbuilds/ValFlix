package com.adamsbuilds.valflix.player

import android.content.Context
import com.adamsbuilds.valflix.graph
import android.content.Intent
import com.adamsbuilds.valflix.core.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo

/** NewPipe's extractor talks to YouTube through our OkHttp client. */
private object OkDownloader : Downloader() {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; rv:128.0) Gecko/20100101 Firefox/128.0"

    override fun execute(request: Request): Response {
        val method = request.httpMethod()
        val data = request.dataToSend()
        val body = when {
            data != null -> data.toRequestBody()
            method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody()
            else -> null
        }
        val builder = okhttp3.Request.Builder().url(request.url()).method(method, body).header("User-Agent", UA)
        request.headers().forEach { (name, values) ->
            builder.removeHeader(name)
            values.forEach { builder.addHeader(name, it) }
        }
        Http.client.newCall(builder.build()).execute().use { r ->
            if (r.code == 429) throw ReCaptchaException("YouTube rate limit", request.url())
            return Response(r.code, r.message, r.headers.toMultimap(), r.body?.string(), r.request.url.toString())
        }
    }
}

data class TrailerStream(val videoUrl: String, val audioUrl: String?, val hls: Boolean = false)

object Trailers {
    @Volatile private var ready = false

    private fun init() {
        if (!ready) synchronized(this) {
            if (!ready) { NewPipe.init(OkDownloader); ready = true }
        }
    }

    /** Why the last trailer couldn't load, in plain words. */
    @Volatile var lastError: String? = null
        private set

    /**
     * The tallest trailer picture to fetch, from Settings › Trailer quality. Auto goes by how fast this
     * connection looks: 1080p when fast (or when Android can't tell), 720p when medium, 480p when slow.
     */
    fun heightCap(context: Context): Int = when (context.graph.prefs.trailerQuality) {
        "1080" -> 1080
        "720" -> 720
        "480" -> 480
        "360" -> 360
        else -> {
            val kbps = runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                cm.getNetworkCapabilities(cm.activeNetwork)?.linkDownstreamBandwidthKbps ?: 0
            }.getOrDefault(0)
            when {
                kbps <= 0 || kbps >= 8_000 -> 1080
                kbps >= 3_000 -> 720
                else -> 480
            }
        }
    }

    private val recent = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, StreamInfo>>()

    /**
     * A fresh link for the same stream ([oldUrl]'s itag) of YouTube video [youtubeKey], for when YouTube
     * refuses the one playing. Video and audio both ask at once, so one lookup is shared for a little while.
     */
    fun freshUrl(youtubeKey: String, oldUrl: String): String? = runCatching {
        init()
        val itag = android.net.Uri.parse(oldUrl).getQueryParameter("itag") ?: return null
        val info = synchronized(recent) {
            recent[youtubeKey]?.takeIf { System.currentTimeMillis() - it.first < 60_000 }?.second
                ?: StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$youtubeKey")
                    .also { recent[youtubeKey] = System.currentTimeMillis() to it }
        }
        (info.videoOnlyStreams + info.audioStreams + info.videoStreams)
            .firstOrNull { it.isUrl && android.net.Uri.parse(it.content).getQueryParameter("itag") == itag }?.content
    }.getOrNull()

    /** The last [resolve] failed because YouTube age-restricts that video. */
    @Volatile private var ageRestricted = false

    /**
     * YouTube videos that look like this title's trailer ("<title> <year> official trailer"): names that
     * mention the title and a trailer or teaser, 30 seconds to 6 minutes long, at most 6.
     */
    private suspend fun searchTrailers(title: String, year: String): List<String> = withContext(Dispatchers.IO) {
        init()
        val query = listOf(title, year, "official trailer").filter { it.isNotBlank() }.joinToString(" ")
        val ex = ServiceList.YouTube.getSearchExtractor(query)
        ex.fetchPage()
        fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        val want = norm(title)
        ex.initialPage.items.filterIsInstance<org.schabi.newpipe.extractor.stream.StreamInfoItem>()
            .filter { v ->
                val n = norm(v.name)
                n.contains(want) && (n.contains("trailer") || n.contains("teaser")) && v.duration in 30..360
            }
            .mapNotNull { android.net.Uri.parse(it.url).getQueryParameter("v") }
            .distinct().take(6)
    }

    /** Best stream up to [maxHeight]: separate video + audio when available, else a combined one or HLS. */
    suspend fun resolve(youtubeKey: String, maxHeight: Int = 1080): TrailerStream? = withContext(Dispatchers.IO) {
        try {
            init()
            val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$youtubeKey")
            val video = info.videoOnlyStreams
                .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.format == MediaFormat.MPEG_4 && it.height in 1..maxHeight }
                .maxByOrNull { it.height }
            val audios = info.audioStreams
                .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.format == MediaFormat.M4A }
            // Low picture quality is for slow connections, so the audio goes lighter too.
            val audio = if (maxHeight <= 480) {
                audios.filter { it.averageBitrate >= 48 }.minByOrNull { it.averageBitrate } ?: audios.minByOrNull { it.averageBitrate }
            } else audios.maxByOrNull { it.averageBitrate }
            val combined = info.videoStreams.filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
            val stream = when {
                video != null && audio != null -> TrailerStream(video.content, audio.content)
                else -> (combined.filter { it.height <= maxHeight }.maxByOrNull { it.height } ?: combined.minByOrNull { it.height })
                    ?.let { TrailerStream(it.content, null) }
                    ?: info.hlsUrl.takeIf { !it.isNullOrBlank() }?.let { TrailerStream(it, null, hls = true) }
            }
            if (stream == null) lastError = "YouTube didn't offer a playable stream"
            stream
        } catch (e: java.net.UnknownHostException) {
            lastError = "Couldn't reach YouTube (${e.message}). Something on your network, like a Pi-hole blocklist, may be blocking it."
            null
        } catch (e: ReCaptchaException) {
            lastError = "YouTube is asking this device to prove it isn't a bot. Try again later."
            null
        } catch (e: org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException) {
            // YouTube only plays these to signed-in adults: another upload of the trailer usually isn't.
            ageRestricted = true
            lastError = "Every trailer YouTube has for this one is age-restricted"
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Throwable, not just Exception: a missing Java API on an older Android shows up as an Error,
            // and a trailer must never take the whole app down.
            lastError = (e.message ?: e.javaClass.simpleName).take(160)
            null
        }
    }

    /**
     * Plays a trailer inside ValFlix, trying each of the title's trailers in turn.
     * Returns false (see [lastError]) if none of them would load.
     */
    suspend fun play(context: Context, youtubeKeys: List<String>, title: String, year: String = ""): Boolean {
        lastError = null
        ageRestricted = false
        val cap = heightCap(context)
        // TMDb's trailers first. If those that failed were age-restricted (red-band trailers, mostly), other
        // uploads of the trailer found by searching YouTube, which usually aren't (the way TubeLite does it).
        var stream: TrailerStream? = null
        var key = ""
        for (k in youtubeKeys) {
            stream = resolve(k, cap)
            if (stream != null) { key = k; break }
        }
        if (stream == null && ageRestricted) {
            val found = runCatching { searchTrailers(title, year) }.getOrDefault(emptyList()).filter { it !in youtubeKeys }
            com.adamsbuilds.valflix.core.AppLog.i("trailer", "$title: TMDb's trailers are age-restricted, trying ${found.size} other uploads from YouTube")
            for (k in found) {
                stream = resolve(k, cap)
                if (stream != null) { key = k; break }
            }
        }
        if (stream != null) {
            context.startActivity(Intent(context, PlayerActivity::class.java).apply {
                putExtra("url", stream.videoUrl)
                stream.audioUrl?.let { putExtra("audioUrl", it) }
                putExtra("hls", stream.hls)
                putExtra("trailer", true)
                putExtra("youtubeKey", key)
                putExtra("title", "$title - Trailer")
                putExtra("userAgent", OkDownloader.UA)
            })
            return true
        }
        return false
    }
}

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
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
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
        val old = android.net.Uri.parse(oldUrl)
        val itag = old.getQueryParameter("itag") ?: return null
        // Same itag can be on several audio tracks (other languages): xtags tells them apart.
        val xtags = old.getQueryParameter("xtags")
        fun lookup(reuse: Boolean): String? {
            val info = synchronized(recent) {
                recent[youtubeKey]?.takeIf { reuse && System.currentTimeMillis() - it.first < 5_000 }?.second
                    ?: StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$youtubeKey")
                        .also { recent[youtubeKey] = System.currentTimeMillis() to it }
            }
            val same = (info.videoOnlyStreams + info.audioStreams + info.videoStreams)
                .filter { it.isUrl && android.net.Uri.parse(it.content).getQueryParameter("itag") == itag }
            return (same.firstOrNull { android.net.Uri.parse(it.content).getQueryParameter("xtags") == xtags } ?: same.firstOrNull())?.content
        }
        // A link fetched a moment ago for the other stream is shared, but never the very link that was refused.
        lookup(reuse = true)?.takeIf { it != oldUrl } ?: lookup(reuse = false)?.takeIf { it != oldUrl }
    }.getOrNull()

    /** The language trailers should be heard in: the audio language from Settings, else English. */
    private fun wantedLanguage(context: Context): String =
        context.graph.prefs.audioLanguage.ifBlank { "en" }.take(2).lowercase()

    /**
     * Many YouTube trailers carry several audio tracks (other languages dubbed, often automatically, and
     * audio description). Picks [wanted]'s track (the original if there's more than one), else the
     * original, never audio description; then the bitrate to suit [maxHeight].
     */
    private fun pickAudio(audios: List<AudioStream>, maxHeight: Int, wanted: String): AudioStream? {
        fun lang(a: AudioStream) = a.audioLocale?.language?.lowercase().orEmpty()
        val usable = audios.filter { it.audioTrackType != AudioTrackType.DESCRIPTIVE }.ifEmpty { audios }
        val group = usable.filter { lang(it) == wanted && it.audioTrackType == AudioTrackType.ORIGINAL }.ifEmpty { null }
            ?: usable.filter { lang(it) == wanted }.ifEmpty { null }
            ?: usable.filter { it.audioTrackType == AudioTrackType.ORIGINAL }.ifEmpty { null }
            ?: usable.filter { it.audioTrackId.isNullOrBlank() }.ifEmpty { null }
            ?: usable
        // Low picture quality is for slow connections, so the audio goes lighter too.
        return if (maxHeight <= 480) {
            group.filter { it.averageBitrate >= 48 }.minByOrNull { it.averageBitrate } ?: group.minByOrNull { it.averageBitrate }
        } else group.maxByOrNull { it.averageBitrate }
    }

    /** False when YouTube refuses [url] straight away (it sometimes hands out links that never work). */
    private fun works(url: String): Boolean = runCatching {
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", OkDownloader.UA).header("Range", "bytes=0-0").build()
        Http.client.newCall(req).execute().use { it.code != 403 && it.code != 410 }
    }.getOrDefault(true)

    /** The last [resolve] failed because YouTube age-restricts that video. */
    @Volatile private var ageRestricted = false
    /** YouTube wants this connection to sign in to prove it isn't a bot (often a VPN): every trailer will fail the same way. */
    @Volatile private var blocked = false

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
    suspend fun resolve(youtubeKey: String, maxHeight: Int = 1080, wanted: String = "en"): TrailerStream? = withContext(Dispatchers.IO) {
        // A link YouTube refuses from the first byte is asked for again (twice at most) before playing.
        var stream: TrailerStream? = null
        for (attempt in 1..3) {
            stream = resolveOnce(youtubeKey, maxHeight, wanted) ?: return@withContext null
            if (stream.hls || (works(stream.videoUrl) && stream.audioUrl?.let { works(it) } != false)) return@withContext stream
            com.adamsbuilds.valflix.core.AppLog.w("trailer", "YouTube refused the trailer's links straight away (try $attempt), asking for new ones")
        }
        stream
    }

    private fun resolveOnce(youtubeKey: String, maxHeight: Int, wanted: String): TrailerStream? {
        return try {
            init()
            val info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$youtubeKey")
            val video = info.videoOnlyStreams
                .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.format == MediaFormat.MPEG_4 && it.height in 1..maxHeight }
                .maxByOrNull { it.height }
            val audios = info.audioStreams
                .filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.format == MediaFormat.M4A }
            val audio = pickAudio(audios, maxHeight, wanted)
            val tracks = audios.mapNotNull { it.audioTrackId }.distinct().size
            if (audio != null && tracks > 1) {
                val kind = audio.audioTrackType?.name?.lowercase() ?: "unknown kind"
                com.adamsbuilds.valflix.core.AppLog.i("trailer", "audio: ${audio.audioLocale?.language ?: "und"} ($kind) of $tracks tracks · wanted $wanted")
            }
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
            blocked = true
            lastError = "YouTube is asking this connection to prove it isn't a bot (this often happens on a VPN)."
            null
        } catch (e: org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException) {
            blocked = true
            lastError = "YouTube is blocking trailers on this connection until it signs in (this often happens on a VPN)."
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
     * When YouTube won't let ValFlix play trailers on this connection: the trailer opens in a YouTube app
     * instead, where the viewer is usually signed in (so not asked to prove anything). The official app first
     * (its TV version, then the phone one), then SmartTube, then anything else that opens YouTube links.
     */
    private suspend fun openInYouTubeApp(context: Context, key: String): Boolean = withContext(Dispatchers.Main) {
        val link = android.net.Uri.parse("https://www.youtube.com/watch?v=$key")
        val apps = listOf(
            "com.google.android.youtube.tv" to "YouTube",
            "com.google.android.youtube" to "YouTube",
            "com.liskovsoft.smarttubetv.beta" to "SmartTube",
            "com.liskovsoft.smarttubetv" to "SmartTube",
            "com.teamsmart.videomanager.tv" to "SmartTube",
            null to "another app",
        )
        for ((pkg, name) in apps) {
            val intent = Intent(Intent.ACTION_VIEW, link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) intent.setPackage(pkg)
            val ok = runCatching { context.startActivity(intent) }.isSuccess
            if (ok) {
                com.adamsbuilds.valflix.core.AppLog.i("trailer", "opened in $name" + (pkg?.let { " ($it)" } ?: ""))
                android.widget.Toast.makeText(context, "YouTube is blocking trailers in ValFlix on this connection (often a VPN), so it's opening in $name.", android.widget.Toast.LENGTH_LONG).show()
                return@withContext true
            }
        }
        false
    }

    /**
     * Plays a trailer inside ValFlix, trying each of the title's trailers in turn.
     * Returns false (see [lastError]) if none of them would load.
     */
    suspend fun play(context: Context, youtubeKeys: List<String>, title: String, year: String = ""): Boolean {
        lastError = null
        ageRestricted = false
        blocked = false
        val cap = heightCap(context)
        val wanted = wantedLanguage(context)
        // TMDb's trailers first. If those that failed were age-restricted (red-band trailers, mostly), other
        // uploads of the trailer found by searching YouTube, which usually aren't (the way TubeLite does it).
        var stream: TrailerStream? = null
        var key = ""
        for (k in youtubeKeys) {
            stream = resolve(k, cap, wanted)
            if (stream != null) { key = k; break }
            // Blocked for this connection: the other trailers would be refused the same way.
            if (blocked) break
        }
        if (stream == null && ageRestricted) {
            val found = runCatching { searchTrailers(title, year) }.getOrDefault(emptyList()).filter { it !in youtubeKeys }
            com.adamsbuilds.valflix.core.AppLog.i("trailer", "$title: TMDb's trailers are age-restricted, trying ${found.size} other uploads from YouTube")
            for (k in found) {
                stream = resolve(k, cap, wanted)
                if (stream != null) { key = k; break }
            }
        }
        if (stream == null && blocked && youtubeKeys.isNotEmpty()) {
            com.adamsbuilds.valflix.core.AppLog.w("trailer", "$title: ${lastError.orEmpty()} Handing it to a YouTube app.")
            if (openInYouTubeApp(context, youtubeKeys.first())) return true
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

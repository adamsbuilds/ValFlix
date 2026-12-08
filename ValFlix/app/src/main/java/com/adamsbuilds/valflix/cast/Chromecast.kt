package com.adamsbuilds.valflix.cast

import android.content.Context
import android.net.Uri
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.adamsbuilds.valflix.core.AppLog
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Tells Google's Cast library to use Google's own video player on the Chromecast (no app of ours there). */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder().setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID).build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Chromecasts and Google TVs (and TVs with Chromecast built in), found and controlled through
 * Google's Cast library. Phones without Google Play services simply don't list any.
 */
object Chromecast {
    private val selector: MediaRouteSelector by lazy {
        MediaRouteSelector.Builder()
            .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
            .build()
    }

    @Suppress("DEPRECATION")
    fun castContext(context: Context): CastContext? =
        runCatching { CastContext.getSharedInstance(context.applicationContext) }
            .onFailure { AppLog.w("cast", "Chromecast unavailable: ${it.message}") }
            .getOrNull()

    private val discovery = object : MediaRouter.Callback() {}

    /**
     * Starts looking (main thread); [devices] lists what's been found so far. [active] searches hard
     * (while the Cast list is open): without it, Google's background search can take minutes.
     */
    fun startDiscovery(context: Context, active: Boolean) {
        if (castContext(context) == null) return
        val flags = MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or (if (active) MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN else 0)
        runCatching { MediaRouter.getInstance(context).addCallback(selector, discovery, flags) }
    }

    fun stopDiscovery(context: Context) {
        runCatching { MediaRouter.getInstance(context).removeCallback(discovery) }
    }

    /** Outlives the player screen, so leaving it straight after Stop still finishes closing the TV's player. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var closing: Job? = null

    /** Waits for a close that's still under way (casting again straight after Stop). */
    suspend fun awaitClosing() { closing?.join() }

    /**
     * NVIDIA SHIELDs: whenever Google's player there closes itself while it's on screen (told to quit,
     * or the last phone disconnecting), its process dies in front and the SHIELD's own key handling
     * then fails on every press (Home and all do nothing) until something else is cast. So on a SHIELD
     * the video is stopped but the phone stays connected, keeping the player open on its idle screen
     * for the remote to leave normally with Back or Home.
     */
    fun leaveOpen(model: String?): Boolean = model?.contains("shield", ignoreCase = true) == true

    /**
     * Ends casting one step at a time: the video is stopped first and confirmed, then the device gets
     * a moment to switch its picture back, and only then is the player closed and the phone
     * disconnected (on a SHIELD neither happens: see [leaveOpen]).
     */
    fun close(context: Context, name: String, client: RemoteMediaClient?, stopVideo: Boolean, closePlayer: Boolean): Job = scope.launch {
        if (stopVideo && client != null) {
            val code = withTimeoutOrNull(4_000) {
                suspendCancellableCoroutine<Int?> { cont ->
                    runCatching { client.stop().setResultCallback { r -> if (cont.isActive) cont.resume(r.status.statusCode) } }
                        .onFailure { if (cont.isActive) cont.resume(null) }
                }
            }
            AppLog.i("cast", "$name: video stopped (${code?.let { "answer $it" } ?: "no answer within 4 s"})")
            delay(1_500)
        }
        if (!closePlayer) {
            AppLog.i("cast", "$name: still connected, player left open there for Back/Home on the SHIELD")
            return@launch
        }
        runCatching { castContext(context)?.sessionManager?.endCurrentSession(true) }
            .onFailure { AppLog.w("cast", "$name: couldn't end casting: ${it.message}") }
        AppLog.i("cast", "$name: closed the player there and disconnected")
    }.also { closing = it }

    fun devices(context: Context): List<CastDevice> = runCatching {
        MediaRouter.getInstance(context).routes
            .filter { !it.isDefault && it.matchesSelector(selector) && it.isEnabled }
            .map { CastDevice("cast:${it.id}", it.name, CastKind.CHROMECAST, it.id, manufacturer = "Google Cast") }
    }.getOrDefault(emptyList())
}

class ChromecastTarget(private val context: Context, override val device: CastDevice) : CastTarget {
    override val canSeek = true
    private var session: CastSession? = null
    private val client get() = session?.remoteMediaClient

    /** Connects to the device (the Cast library starts a session when its route is picked). */
    private suspend fun connect(): CastSession? = withContext(Dispatchers.Main) {
        Chromecast.awaitClosing()
        val cast = Chromecast.castContext(context) ?: return@withContext null
        val router = MediaRouter.getInstance(context)
        val route = router.routes.firstOrNull { it.id == device.address } ?: return@withContext null
        cast.sessionManager.currentCastSession?.takeIf { it.isConnected && it.castDevice?.friendlyName == device.name }?.let { return@withContext it }
        withTimeoutOrNull(20_000) {
            suspendCancellableCoroutine { cont ->
                val listener = object : SessionManagerListener<CastSession> {
                    fun done(s: CastSession?) {
                        cast.sessionManager.removeSessionManagerListener(this, CastSession::class.java)
                        if (cont.isActive) cont.resume(s)
                    }
                    override fun onSessionStarted(s: CastSession, id: String) = done(s)
                    override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = done(s)
                    override fun onSessionStartFailed(s: CastSession, error: Int) { AppLog.w("cast", "${device.name}: couldn't connect ($error)"); done(null) }
                    override fun onSessionStarting(s: CastSession) {}
                    override fun onSessionEnding(s: CastSession) {}
                    override fun onSessionEnded(s: CastSession, error: Int) {}
                    override fun onSessionResuming(s: CastSession, id: String) {}
                    override fun onSessionResumeFailed(s: CastSession, error: Int) { done(null) }
                    override fun onSessionSuspended(s: CastSession, reason: Int) {}
                }
                cast.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
                cont.invokeOnCancellation { cast.sessionManager.removeSessionManagerListener(listener, CastSession::class.java) }
                router.selectRoute(route)
            }
        }
    }

    override suspend fun start(media: CastMedia, startMs: Long): Boolean {
        val s = connect() ?: return false
        session = s
        withContext(Dispatchers.Main) { AppLog.i("cast", "${device.name}: model ${s.castDevice?.modelName ?: "unknown"}") }
        return withContext(Dispatchers.Main) {
            val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                putString(MediaMetadata.KEY_TITLE, media.title)
                if (media.subtitle.isNotBlank()) putString(MediaMetadata.KEY_SUBTITLE, media.subtitle)
                media.posterUrl?.let { addImage(WebImage(Uri.parse(it))) }
            }
            val info = MediaInfo.Builder(media.url)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(media.mime)
                .setMetadata(meta)
                .build()
            val request = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).setCurrentTime(startMs).build()
            val c = s.remoteMediaClient ?: return@withContext false
            c.load(request)
            true
        }
    }

    override suspend fun pause() { withContext(Dispatchers.Main) { client?.pause() } }
    override suspend fun resume() { withContext(Dispatchers.Main) { client?.play() } }
    override suspend fun seekTo(ms: Long) {
        withContext(Dispatchers.Main) { client?.seek(MediaSeekOptions.Builder().setPosition(ms).build()) }
    }

    override suspend fun stop() { close(stopVideo = true) }

    /** The video ended there by itself: close Google's player too, rather than leave it open and connected. */
    override suspend fun release() { close(stopVideo = false) }

    private var note: String? = null
    override val stopNote: String? get() = note

    private suspend fun close(stopVideo: Boolean) {
        val (c, model) = withContext(Dispatchers.Main) { client to session?.castDevice?.modelName }
        session = null
        val leave = Chromecast.leaveOpen(model)
        note = if (leave) "Press Back on the ${device.name} remote to close the cast screen." else null
        Chromecast.close(context, device.name, c, stopVideo, closePlayer = !leave).join()
    }

    override suspend fun status(): CastStatus? = withContext(Dispatchers.Main) {
        val c = client ?: return@withContext null
        val state = c.playerState
        CastStatus(
            c.approximateStreamPosition, c.streamDuration,
            playing = state == MediaStatus.PLAYER_STATE_PLAYING || state == MediaStatus.PLAYER_STATE_BUFFERING || state == MediaStatus.PLAYER_STATE_LOADING,
            finished = state == MediaStatus.PLAYER_STATE_IDLE && c.idleReason == MediaStatus.IDLE_REASON_FINISHED,
        )
    }
}

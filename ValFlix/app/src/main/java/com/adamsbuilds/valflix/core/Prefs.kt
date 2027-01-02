package com.adamsbuilds.valflix.core

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableIntStateOf
import com.adamsbuilds.valflix.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * All app settings in one SharedPreferences file. [version] ticks on every change so
 * Compose screens can re-read settings (account status, scraper toggles) when they change.
 */
class Prefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("valflix", Context.MODE_PRIVATE)
    /** ValFlix's private files folder (for data too big for settings, like a saved Simkl library). */
    val filesDir: java.io.File = context.filesDir
    /** The app's context, for things settings-driven code needs to schedule (background checks). */
    val appContext: Context = context.applicationContext
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    // Snapshot state read by every getter, so any composable showing a setting redraws when it changes.
    private val tick = mutableIntStateOf(0)
    private fun touched() {
        _version.value = _version.value + 1
        tick.intValue = tick.intValue + 1
    }

    init {
        baseline()
        useOwnAppsOnly()
        encryptSecrets()
        migrateCardSize()
    }

    /**
     * Starting settings. New installs get the current defaults (in the getters below). An install
     * that already existed before a default changed gets its old value written down here, once,
     * so nothing it had changes; and anything a user picks is saved, so no later update can put
     * a default back over it. When a default changes in future, add a new step here the same way.
     */
    private fun baseline() {
        val version = sp.getInt("defaults.version", 0)
        if (version >= 3) return
        val existing = sp.all.keys.any { it != "defaults.version" }
        val e = sp.edit()
        if (existing && version < 1) {
            // Before 0.1.64: Usenet searched, the file's own audio, no subtitles.
            if (!sp.contains("nzb.on")) e.putBoolean("nzb.on", true)
            if (!sp.contains("play.audio_lang")) e.putString("play.audio_lang", "")
            if (!sp.contains("play.sub_mode")) e.putString("play.sub_mode", "off")
        }
        if (existing && version < 2) {
            // Before 0.1.105 (new default rows): a screen whose rows were never changed keeps the rows it had.
            // New rows are added to it switched off. Library also showed MDBList/PunchPlay lists at the end.
            fun g(kind: String, vararg ids: Int) = ids.map { "tmdb:discover/$kind?with_genres=$it&sort_by=popularity.desc" }
            val old = mapOf(
                "home" to listOf("continue", "tmdb:trending/all/week", "shows_next", "watchlist_movies", "watchlist_shows", "recs_movies",
                    "recs_shows", "mdblist", "tmdb:movie/popular", "tmdb:tv/popular", "tmdb:movie/now_playing", "tmdb:tv/on_the_air",
                    "tmdb:movie/top_rated", "tmdb:tv/top_rated"),
                "movies" to listOf("movies_progress", "movies_recent", "watchlist_movies", "tmdb:trending/movie/week", "tmdb:movie/popular",
                    "tmdb:movie/now_playing", "tmdb:movie/upcoming", "tmdb:movie/top_rated") + g("movie", 28, 35, 878, 27, 16, 99) + "recs_movies",
                "tv" to listOf("shows_next", "shows_recent", "watchlist_shows", "tmdb:trending/tv/week", "tmdb:tv/popular", "tmdb:tv/airing_today",
                    "tmdb:tv/on_the_air", "tmdb:tv/top_rated") + g("tv", 18, 35, 10765, 80, 16, 10764) + "recs_shows",
                "library" to listOf("continue", "shows_next", "movies_progress", "watchlist_movies", "watchlist_shows", "movies_recent",
                    "shows_recent", "recs_movies", "recs_shows", "lists:mdblist", "lists:punchplay"),
            )
            for ((section, rows) in old) if (sp.getString("rows.$section", "").isNullOrBlank()) e.putString("rows.$section", rows.joinToString(","))
        }
        if (!existing) {
            // From 0.1.114, new installs start with Roger Ebert and MyAnimeList ratings off, so the rest
            // fit on one line (existing installs keep theirs).
            e.putBoolean("ratings.src.rogerebert", false)
            e.putBoolean("ratings.src.myanimelist", false)
        }
        e.putInt("defaults.version", 3).apply()
    }

    /**
     * Settings › Visual Style: "auto" (ValFlix decides from the device, the default), "tv" (the remote
     * layout) or "touch" (the phone and tablet layout). For boxes that run plain Android, not Android TV.
     */
    var visualStyle: String
        get() = str("ui.style").ifBlank { "auto" }
        set(v) = set("ui.style", v)

    /** Anime has its own tab after TV Shows (and stays out of Movies and TV Shows); off puts it back with them. */
    var animeTab: Boolean
        get() = bool("ui.anime_tab", true)
        set(v) = set("ui.anime_tab", v)

    /** Card size went from three sizes to two (Small/Large) per card style. */
    private fun migrateCardSize() {
        if (sp.contains("ui.card_big") || !sp.contains("ui.card_size")) return
        val old = sp.getInt("ui.card_size", 0)
        val posters = sp.getBoolean("ui.posters", false)
        // Posters: old Small stays Small, Medium/Large become Large. Landscape: Small/Medium → Small, Large → Large.
        sp.edit().putBoolean("ui.card_big", if (posters) old >= 1 else old >= 2).apply()
    }

    /**
     * Continue Watching, Next Episode and Movies in Progress keep landscape cards (with the episode's
     * picture) even when other rows use posters; off, they follow the card style like other rows.
     */
    val progressRowsLandscape: Boolean get() = bool("ui.progress_landscape", true)

    /** With poster cards: hide the title under each poster (off: shown, as before). */
    val posterTitlesHidden: Boolean get() = bool("ui.poster_titles_hidden", false)

    /** Leave movies that aren't out yet out of rows and search (off: shown, as before). */

    /** Leave episodes that haven't aired yet out of a show's episode list (off: shown, as before). */
    val hideUnairedEpisodes: Boolean get() = bool("ui.hide_unaired_episodes", false)

    /** Small or Large cards (the actual size depends on posters vs landscape). */
    val cardBig: Boolean get() = bool("ui.card_big", false)

    /** Decrypted secrets, so screens that read them often don't decrypt every time. */
    private val plain = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Logins saved by older builds were plain text: encrypt them in place (once). */
    private fun encryptSecrets() {
        val e = sp.edit()
        var changed = false
        for ((k, v) in sp.all) {
            if (v !is String || v.isBlank() || !SecureStore.isSecret(k) || SecureStore.isEncrypted(v)) continue
            SecureStore.encrypt(v)?.let { e.putString(k, it); changed = true }
        }
        if (changed) e.apply()
    }

    /**
     * Older builds let a Trakt Client ID/Secret be typed in Settings, and that one won over ValFlix's
     * own app. ValFlix now always signs in as itself: clear those leftovers, and drop a Trakt link only
     * when it was made with one of them, so it can be relinked as ValFlix. Same for Premiumize.
     */
    private fun useOwnAppsOnly() {
        val e = sp.edit()
        val hadOverride = sp.getString("api.trakt_id", "").orEmpty().isNotBlank()
        e.remove("api.trakt_id").remove("api.trakt_secret")
        if (hadOverride && sp.getString("trakt.client", "").orEmpty() != traktClientId) {
            e.remove("trakt.token").remove("trakt.refresh").remove("trakt.expires").remove("trakt.user").remove("trakt.client")
        }
        // A Premiumize code link made through the shared Kodi app (not ValFlix's own) is dropped once.
        if (sp.getString("pm.token", "").orEmpty().isNotBlank() && sp.getString("pm.client", "").orEmpty() != premiumizeClientId) {
            e.remove("pm.token").remove("pm.client")
        }
        e.apply()
    }

    fun str(key: String, def: String = ""): String {
        tick.intValue
        val v = sp.getString(key, def) ?: def
        if (!SecureStore.isEncrypted(v)) return v
        return plain[key] ?: (SecureStore.decrypt(v) ?: def).also { plain[key] = it }
    }
    fun bool(key: String, def: Boolean = false): Boolean { tick.intValue; return sp.getBoolean(key, def) }
    fun int(key: String, def: Int = 0): Int { tick.intValue; return sp.getInt(key, def) }
    fun long(key: String, def: Long = 0L): Long { tick.intValue; return sp.getLong(key, def) }

    fun set(key: String, value: Any?) {
        val e = sp.edit()
        put(e, key, value)
        e.apply()
        touched()
    }

    /**
     * Several values saved together, and on storage before this returns: for a renewed sign-in,
     * which must not be lost if ValFlix is closed a moment later (by an update, say).
     */
    fun setNow(values: Map<String, Any?>) {
        val e = sp.edit()
        values.forEach { (k, v) -> put(e, k, v) }
        e.commit()
        touched()
    }

    private fun put(e: android.content.SharedPreferences.Editor, key: String, value: Any?) {
        plain.remove(key)
        when (value) {
            null -> e.remove(key)
            is String -> e.putString(key, if (value.isNotBlank() && SecureStore.isSecret(key)) SecureStore.encrypt(value) ?: value else value)
            is Boolean -> e.putBoolean(key, value)
            is Int -> e.putInt(key, value)
            is Long -> e.putLong(key, value)
            else -> e.putString(key, value.toString())
        }
    }

    fun keysWithPrefix(prefix: String): List<String> = sp.all.keys.filter { it.startsWith(prefix) }

    fun remove(vararg keys: String) {
        val e = sp.edit()
        keys.forEach { e.remove(it); plain.remove(it) }
        e.apply()
        touched()
    }

    // ---- API keys: in-app value wins, otherwise the one baked in at build time ----
    val tmdbKey: String get() = str("api.tmdb").ifBlank { BuildConfig.TMDB_API_KEY }
    /** True when the user entered their own TMDb key instead of using the built-in one. */
    val tmdbKeyIsOwn: Boolean get() = str("api.tmdb").isNotBlank()
    /** Always ValFlix's own Trakt app, so Trakt's sign-in page names ValFlix. */
    val traktClientId: String get() = BuildConfig.TRAKT_CLIENT_ID
    val traktClientSecret: String get() = BuildConfig.TRAKT_CLIENT_SECRET
    /** ValFlix's own Premiumize app for code linking; empty until one is registered (then it's key only). */
    val premiumizeClientId: String get() = BuildConfig.PM_CLIENT_ID
    val simklClientId: String get() = str("api.simkl_id").ifBlank { BuildConfig.SIMKL_CLIENT_ID }
    /** ValFlix's own PunchPlay app, so PunchPlay's sign-in page names ValFlix. */
    val punchplayClientId: String get() = BuildConfig.PUNCHPLAY_CLIENT_ID
    /** ValFlix's own WeTrakr app (a production key), so WeTrakr's sign-in page names ValFlix. */
    val wetrakrClientId: String get() = BuildConfig.WETRAKR_CLIENT_ID
    /** ValFlix's own MDBList app, so MDBList's sign-in page names ValFlix. */
    val mdblistClientId: String get() = BuildConfig.MDBLIST_CLIENT_ID

    // ---- Playback ----
    /** 0 = built-in player, 1 = another app ([playerApp]), 2 = ask every time */
    var playerMode: Int
        get() = int("play.player", 0)
        set(v) = set("play.player", v)
    /** The package of the app that plays with [playerMode] 1. */
    var playerApp: String
        get() = str("play.player_app")
        set(v) = set("play.player_app", v)
    var autoplay: Boolean
        get() = bool("play.autoplay", false)
        set(v) = set("play.autoplay", v)

    /** Switch the TV's refresh rate to suit the video. */
    var matchFrameRate: Boolean
        get() = bool("play.match_fps", false)
        set(v) = set("play.match_fps", v)

    /** Dolby Vision: "auto" (default; files the TV can't do play their HDR10 picture) or "hdr10" (always). */
    var dolbyVision: String
        get() = str("play.dolby_vision", "auto")
        set(v) = set("play.dolby_vision", v)

    /** Player › Sound: "original" (default), "dialogue" or "night". Kept on this device. */
    var soundMode: String
        get() = str("play.sound", "original")
        set(v) = set("play.sound", v)
    /** Settings › TV & Sound › Listening on: "auto", "tv" or "surround" (this device's own). */
    val listeningOn: String get() = str("play.listening", "auto")
    /** Settings › TV & Sound › HDR: the TV doesn't show it, so SDR sources come first within a quality. */
    val noHdr: Boolean get() = str("play.hdr", "auto") == "none"
    /** The order sources are sorted in by picture: SDR first on a TV without HDR, then your HDR priority. */
    val hdrOrder: List<String> get() = if (noHdr) listOf("SDR") + (hdrPriority - "SDR") else hdrPriority
    /** The time, top right on the main screens and with the player's controls (TV layout). */
    val clock: Boolean get() = bool("ui.clock", false)

    /** Play the source used last time for a title/episode straight away when it's found again. */
    var rememberSource: Boolean
        get() = bool("play.remember_source", false)
        set(v) = set("play.remember_source", v)

    /** Skip intro / Skip recap button from the segment databases. */
    var skipIntroButton: Boolean
        get() = bool("play.skip_intro", true)
        set(v) = set("play.skip_intro", v)

    /** Next episode card + countdown at the credits (or the last 40 seconds). */
    var nextEpisodeCountdown: Boolean
        get() = bool("play.next_episode", true)
        set(v) = set("play.next_episode", v)
    /**
     * "Are you still watching?": after this many episodes in a row with no button pressed, the next
     * one waits to be asked for. 0 = never ask.
     */
    var stillWatchingAfter: Int
        get() = int("play.still_watching", 3)
        set(v) = set("play.still_watching", v)
    var hideUncached: Boolean
        get() = bool("play.hide_uncached", true)
        set(v) = set("play.hide_uncached", v)
    /** One row per torrent listing every debrid that has it (on), or one row per debrid (off). */
    var groupSources: Boolean
        get() = bool("play.group_sources", true)
        set(v) = set("play.group_sources", v)
    /** 3D releases (SBS, Top-and-Bottom…) in the list; off puts them under "Hidden by settings". */
    var show3d: Boolean
        get() = bool("play.show_3d", false)
        set(v) = set("play.show_3d", v)
    /** Trailers, teasers, featurettes and samples in the list; off puts them under "Hidden by settings". */
    var showTrailers: Boolean
        get() = bool("play.show_trailers", false)
        set(v) = set("play.show_trailers", v)
    /** 0 = quality then size, 1 = size, 2 = seeders */
    var sortMode: Int
        get() = int("play.sort", 0)
        set(v) = set("play.sort", v)
    var scrapeTimeout: Int
        get() = int("scrape.timeout", 20)
        set(v) = set("scrape.timeout", v)

    /** Max source size in GB for movies or episodes; 0 = no limit. */
    fun sizeLimitGb(movie: Boolean): Double = str(if (movie) "size.movie_max" else "size.episode_max").toDoubleOrNull() ?: 0.0

    /** Preferred audio language (ISO 639-1), blank = the file's default track. */
    val audioLanguage: String get() = str("play.audio_lang", "en")
    /** "off", "forced", or an ISO 639-1 language code. */
    val subtitleMode: String get() = str("play.sub_mode", "forced")
    /** Subtitle text size: "small", "normal" (default), "large", "xl" or "huge" (SubtitleSize). */
    var subtitleSize: String
        get() = str("play.sub_size", "normal")
        set(v) = set("play.sub_size", v)
    /** Next audio language to try when the file doesn't have [audioLanguage]; blank = the file's default. */
    val audioLanguage2: String get() = str("play.audio_lang2", "")
    /** The age rating and IMDb's Parents Guide in the top left as playback starts (on unless turned off). */
    var contentWarnings: Boolean
        get() = bool("play.content_warnings", true)
        set(v) = set("play.content_warnings", v)
    /** How long they stay up, in milliseconds: 5 to 10 whole seconds. */
    val contentWarningsMs: Long get() = (str("play.content_warnings_ms").toLongOrNull() ?: 7_000L).coerceIn(5_000L, 10_000L) / 1000 * 1000
    /** Words that put a release at the bottom and out of Autoplay's reach (comma-separated). */
    val avoidWords: String get() = str("sources.avoid_words", "")
    /** Full subtitles in this language whenever the audio playing isn't your language; blank = off. */
    val foreignSubs: String get() = str("play.foreign_subs", "")
    /** Download subtitles from OpenSubtitles when the file has none in the language you want (off unless turned on). */
    var subsAuto: Boolean
        get() = bool("subs.auto", false)
        set(v) = set("subs.auto", v)
    /** Anime: "" (no preference), "dub" or "sub". */
    val animeAudio: String get() = str("play.anime_audio", "")
    /** Services in the order you want sources from them (debrid ids, "easynews", "usenet"); empty = never set. */
    var servicePriority: List<String>
        get() = str("sources.priority").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = set("sources.priority", v.joinToString(","))
    /** Settings › Player: "backup" (normal player, mpv when the TV can't decode the video), "exo_only" or "mpv". */
    val playerEngine: String get() = str("play.engine", "backup")
    /** Settings › Audio decoders: "device" (TV first, FFmpeg after), "app" (FFmpeg first) or "device_only". */
    val audioDecoders: String get() = str("play.audio_decoders", "device")
    /** How far ahead the player loads: "standard" (the player's own default), "large" or "xl". */
    val bufferSize: String get() = str("play.buffer", "standard")
    /** Trailer quality cap: "auto", "1080", "720", "480" or "360". */
    val trailerQuality: String get() = str("play.trailer_q", "auto")

    /** Your own servers' copies above everything but your debrid cloud's (Settings › My servers). */
    var serversFirst: Boolean
        get() = bool("servers.first", true)
        set(v) = set("servers.first", v)

    // ---- Debrid cloud (Settings › Sources › Scrape debrid cloud) ----
    /** Look in your own debrid accounts first, before the scrapers (off until switched on). */
    var cloudScrape: Boolean
        get() = bool("cloud.scrape", false)
        set(v) = set("cloud.scrape", v)
    /** One debrid's cloud, when [cloudScrape] is on (each starts on). */
    fun cloudOn(debrid: String): Boolean = bool("cloud.on.$debrid", true)
    fun setCloudOn(debrid: String, on: Boolean) = set("cloud.on.$debrid", on)
    /** A pack you play is added to your debrid cloud and kept there (off until switched on). */
    var cloudAddPacks: Boolean
        get() = bool("cloud.add_packs", false)
        set(v) = set("cloud.add_packs", v)

    /** A pack ValFlix added is removed a day after you finish it ([com.adamsbuilds.valflix.debrid.PackCleaner]; off until switched on). */
    var cloudRemovePacks: Boolean
        get() = bool("cloud.remove_packs", false)
        set(v) = set("cloud.remove_packs", v)

    /** Best results kept for each quality (3, 5 or 10); 0 = show them all. */
    var perQuality: Int
        get() = int("sources.per_quality", 0)
        set(v) = set("sources.per_quality", v)

    /** Sort priorities within a quality, highest first; empty = off (the normal order). */
    var audioPriority: List<String>
        get() = str("sort.audio").split(',').filter { it.isNotBlank() }
        set(v) = set("sort.audio", v.joinToString(","))
    var codecPriority: List<String>
        get() = str("sort.codec").split(',').filter { it.isNotBlank() }
        set(v) = set("sort.codec", v.joinToString(","))
    var hdrPriority: List<String>
        get() = str("sort.hdr").split(',').filter { it.isNotBlank() }
        set(v) = set("sort.hdr", v.joinToString(","))

    /** Wait for a better match: Autoplay plays your cloud's and servers' copies straight away only when they're what you prefer. */
    var autoplayWaitBetter: Boolean
        get() = bool("autoplay.wait_better", false)
        set(v) = set("autoplay.wait_better", v)

    /** IMAX copies first within a quality (by the file's name). */
    var preferImax: Boolean
        get() = bool("sort.imax", false)
        set(v) = set("sort.imax", v)

    /** Autoplay's own limits (the list can still show more): highest quality ("" = any) and sizes in GB (0 = any). */
    var autoplayMaxQuality: String
        get() = str("autoplay.max_quality")
        set(v) = set("autoplay.max_quality", v)
    fun autoplaySizeGb(movie: Boolean): Double = str(if (movie) "autoplay.size_movie" else "autoplay.size_episode").toDoubleOrNull() ?: 0.0

    /** Titles you hid from the rows ("movie:123", "tv:456"), newest last. */
    var hiddenTitles: List<String>
        get() = str("rows.hidden").split(',').filter { it.isNotBlank() }
        set(v) = set("rows.hidden", v.joinToString(","))

    fun qualityEnabled(q: String): Boolean = bool("q.$q", q !in setOf("CAM", "SCR", "TELE"))
    fun setQualityEnabled(q: String, on: Boolean) = set("q.$q", on)

    // ---- Progress (resume points) ----
    private val progress: SharedPreferences = context.getSharedPreferences("valflix_progress", Context.MODE_PRIVATE)

    // ---- Moving to another device ----

    /**
     * Settings, add-ons, keys, rows and resume points, for another device (Settings › About). Logins
     * are sent readable (they're encrypted again for the receiving device on the way). Left out: sign-ins
     * that renew themselves (only the newest copy works, so two devices sharing one would sign each
     * other out) and what belongs to this device alone.
     */
    fun exportForTransfer(): org.json.JSONObject {
        val out = org.json.JSONObject()
        val values = org.json.JSONObject()
        for ((k, v) in sp.all) if (transferable(k)) entry(k, v)?.let { values.put(k, it) }
        out.put("prefs", values)
        val prog = org.json.JSONObject()
        for ((k, v) in progress.all) if (v is String) prog.put(k, v)
        out.put("progress", prog)
        return out
    }

    /** A setting with its kind, as it goes in a copy (logins readable: the copy itself is encrypted). */
    private fun entry(k: String, v: Any?): org.json.JSONObject? {
        val o = org.json.JSONObject()
        when (v) {
            is String -> o.put("t", "s").put("v", str(k))
            is Boolean -> o.put("t", "b").put("v", v)
            is Int -> o.put("t", "i").put("v", v)
            is Long -> o.put("t", "l").put("v", v)
            is Float -> o.put("t", "f").put("v", v.toDouble())
            is Set<*> -> o.put("t", "ss").put("v", org.json.JSONArray(v.map { it.toString() }))
            else -> return null
        }
        return o
    }

    private fun apply(e: SharedPreferences.Editor, k: String, entry: org.json.JSONObject) {
        when (entry.optString("t")) {
            "s" -> put(e, k, entry.optString("v"))
            "b" -> e.putBoolean(k, entry.optBoolean("v"))
            "i" -> e.putInt(k, entry.optInt("v"))
            "l" -> e.putLong(k, entry.optLong("v"))
            "f" -> e.putFloat(k, entry.optDouble("v").toFloat())
            "ss" -> e.putStringSet(k, entry.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet())
        }
        plain.remove(k)
    }

    // ---- Backup file ----

    /**
     * For a backup file ([Backup]): everything another device would get, plus what only makes sense on this one:
     * its Visual Style, what it's plugged into, its ids with services, and the sign-ins that renew themselves.
     */
    fun exportForBackup(): org.json.JSONObject = exportForTransfer().apply {
        val own = org.json.JSONObject(); val signIns = org.json.JSONObject()
        for ((k, v) in sp.all) when {
            SAME_DEVICE.matches(k) -> entry(k, v)?.let { own.put(k, it) }
            RENEWING.matches(k) && !k.endsWith(".rejected") && !k.endsWith(".dead") -> entry(k, v)?.let { signIns.put(k, it) }
        }
        put("own", own).put("signins", signIns)
    }

    /**
     * Puts a backup back: settings it has replace these, and ones it doesn't have go back to how they start.
     * An account that's linked now is left as it is, whatever the backup has for it: this one is newer. Servers of
     * yours: the ones here stay and the backup's are added. Sign-ins that renew themselves only come back on the device
     * they're from ([sameDevice]), since two devices holding one would sign each other out. Resume points: the newer of each.
     */
    fun restoreBackup(o: org.json.JSONObject, sameDevice: Boolean) {
        val values = o.optJSONObject("prefs") ?: return
        val e = sp.edit()
        val linked = ACCOUNTS.filter { a -> listOf("token", "key", "pass").any { str("$a.$it").isNotBlank() } }.toSet()
        val here = serverIds(str("servers.list"))
        // What belongs to an account, or a server, that's set up here already.
        fun stays(k: String): Boolean = ACCOUNT_KEY.matchEntire(k)?.let { it.groupValues[1] in linked } == true ||
            k.startsWith("server.") && k.split('.').getOrNull(1) in here
        for (k in sp.all.keys) if (transferable(k) && !values.has(k) && !stays(k) && !(k == "servers.list" && here.isNotEmpty())) { e.remove(k); plain.remove(k) }
        for (k in values.keys()) if (transferable(k) && !stays(k)) values.optJSONObject(k)?.let { v ->
            if (k == "servers.list" && here.isNotEmpty()) put(e, k, bothServers(str(k), v.optString("v"))) else apply(e, k, v)
        }
        if (sameDevice) {
            o.optJSONObject("own")?.let { own -> for (k in own.keys()) if (SAME_DEVICE.matches(k)) own.optJSONObject(k)?.let { apply(e, k, it) } }
            o.optJSONObject("signins")?.let { all ->
                for (k in all.keys()) if (RENEWING.matches(k) && k.substringBefore('.') !in linked) all.optJSONObject(k)?.let { apply(e, k, it) }
            }
        }
        e.commit()
        o.optJSONObject("progress")?.let { prog ->
            fun at(v: String?) = v?.split("|", limit = 4)?.getOrNull(2)?.toLongOrNull() ?: 0L
            val pe = progress.edit()
            for (k in prog.keys()) { val v = prog.optString(k); if (at(v) >= at(progress.getString(k, null))) pe.putString(k, v) }
            pe.commit()
        }
        touched()
    }

    private fun servers(list: String): List<org.json.JSONObject> =
        runCatching { org.json.JSONArray(list).let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } }.getOrDefault(emptyList())
    private fun serverIds(list: String): Set<String> = servers(list).map { it.optString("id") }.toSet()
    private fun bothServers(here: String, backup: String): String {
        val ids = serverIds(here)
        return org.json.JSONArray().apply { (servers(here) + servers(backup).filter { it.optString("id") !in ids }).forEach { put(it) } }.toString()
    }

    /** Applies what another device sent, over this device's own settings (its own sign-ins stay). */
    fun importFromTransfer(o: org.json.JSONObject) {
        val values = o.optJSONObject("prefs") ?: org.json.JSONObject()
        val e = sp.edit()
        for (k in values.keys()) {
            if (!transferable(k)) continue
            values.optJSONObject(k)?.let { apply(e, k, it) }
        }
        e.commit()
        val prog = o.optJSONObject("progress")
        if (prog != null) {
            val pe = progress.edit()
            for (k in prog.keys()) pe.putString(k, prog.optString(k))
            pe.commit()
        }
        touched()
    }

    companion object {
        /** Sign-ins that renew themselves: never copied, linked again on the new device. */
        private val RENEWING = Regex("""^(trakt|simkl|punchplay|wetrakr|rd|mdblist)\.(token|refresh|expires|client|client_id|secret|user|username|dead|rejected|status|status_at)$""")
        /** This device's own: its id with services, update state, Watch Next entries, caches, logs. */
        // Visual Style stays with each device: a phone's Touch Device style sent to a TV (or the other way)
        // would leave it unusable. What a device is plugged into (Listening on, HDR) is its own too. A media server tells devices apart by their id: two with the same one would sign each other out. PunchPlay's change-feed cursor belongs to this install's sign-in.
        private val DEVICE_ONLY = Regex("""^(update|wn|cast|signin|cloudmatch|cloudpos|transfer|device|temp)\..*|^punchplay\.(device_id|changes)$|^servers\.device$|^ui\.style$|^play\.(listening|hdr)$""")

        /** Accounts you link, and what's kept for each. */
        private val ACCOUNTS = listOf("trakt", "simkl", "punchplay", "wetrakr", "mdblist", "rd", "pm", "ad", "tb", "oc", "opensubtitles", "easynews", "plex")
        private val ACCOUNT_KEY = Regex("^(" + ACCOUNTS.joinToString("|") + """)\.(token|refresh|expires|client|client_id|secret|key|user|username|pass|base|status|status_at)$""")

        /** Of those, what a backup puts back on the device it's from. */
        private val SAME_DEVICE = Regex("""^punchplay\.device_id$|^servers\.device$|^ui\.style$|^play\.(listening|hdr)$""")

        fun transferable(key: String): Boolean = !RENEWING.matches(key) && !DEVICE_ONLY.matches(key)
    }

    fun progressKey(tmdbId: Int, season: Int?, episode: Int?): String =
        if (season == null || episode == null) "m:$tmdbId" else "e:$tmdbId:$season:$episode"

    fun saveProgress(key: String, positionMs: Long, durationMs: Long, meta: String) {
        progress.edit().putString(key, "$positionMs|$durationMs|${System.currentTimeMillis()}|$meta").apply()
        touched()
    }

    /** Marks several items watched at once, in order: the last key counts as the most recently watched. */
    fun markWatchedLocally(keys: List<String>, meta: String) {
        val now = System.currentTimeMillis()
        progress.edit().apply {
            keys.forEachIndexed { i, key -> putString(key, "1|1|${now - (keys.size - 1 - i)}|$meta") }
        }.apply()
        touched()
    }

    fun clearProgress(key: String) {
        progress.edit().remove(key).apply()
        touched()
    }

    /** position, duration in ms, or null */
    fun getProgress(key: String): Pair<Long, Long>? {
        tick.intValue
        val raw = progress.getString(key, null) ?: return null
        val p = raw.split("|")
        val pos = p.getOrNull(0)?.toLongOrNull() ?: return null
        val dur = p.getOrNull(1)?.toLongOrNull() ?: return null
        return pos to dur
    }

    data class ProgressEntry(val key: String, val positionMs: Long, val durationMs: Long, val updated: Long, val meta: String)

    fun allProgress(): List<ProgressEntry> = progress.also { tick.intValue }.all.mapNotNull { (k, v) ->
        val p = (v as? String)?.split("|", limit = 4) ?: return@mapNotNull null
        val pos = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
        val dur = p.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
        val upd = p.getOrNull(2)?.toLongOrNull() ?: 0L
        ProgressEntry(k, pos, dur, upd, p.getOrNull(3) ?: "")
    }.sortedByDescending { it.updated }

    // ---- Recent searches (newest first) ----
    fun recentSearches(): List<String> = str("search.recent").split('\n').filter { it.isNotBlank() }

    fun addRecentSearch(query: String) {
        val q = query.trim()
        if (q.length < 2) return
        set("search.recent", (listOf(q) + recentSearches().filterNot { it.equals(q, ignoreCase = true) }).take(12).joinToString("\n"))
    }

    fun clearRecentSearches() = remove("search.recent")
}

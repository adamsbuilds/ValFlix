package com.adamsbuilds.valflix

import android.app.Application
import android.content.Context
import com.adamsbuilds.valflix.accounts.ListService
import com.adamsbuilds.valflix.accounts.LocalTracker
import com.adamsbuilds.valflix.accounts.MdbListAccount
import com.adamsbuilds.valflix.accounts.MetaAccount
import com.adamsbuilds.valflix.accounts.PersonalRows
import com.adamsbuilds.valflix.accounts.PunchPlay
import com.adamsbuilds.valflix.accounts.WeTrakr
import com.adamsbuilds.valflix.accounts.Simkl
import com.adamsbuilds.valflix.accounts.Trakt
import com.adamsbuilds.valflix.accounts.WatchProviders
import com.adamsbuilds.valflix.accounts.WatchState
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.debrid.AllDebrid
import com.adamsbuilds.valflix.debrid.DebridService
import com.adamsbuilds.valflix.debrid.Offcloud
import com.adamsbuilds.valflix.debrid.Premiumize
import com.adamsbuilds.valflix.debrid.RealDebrid
import com.adamsbuilds.valflix.debrid.TorBox
import com.adamsbuilds.valflix.scrape.Scrapers
import com.adamsbuilds.valflix.scrape.Easynews
import com.adamsbuilds.valflix.scrape.Usenet
import com.adamsbuilds.valflix.scrape.SourceEngine
import com.adamsbuilds.valflix.tmdb.Tmdb
import com.adamsbuilds.valflix.update.Updater

class ValFlixApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        com.adamsbuilds.valflix.core.AppLog.init(this)
        com.adamsbuilds.valflix.core.RateGuard.init(this)
        CrashLog.install(this)
        graph = AppGraph(this)
        // Settle the watch provider now (an existing install keeps Trakt), not part-way through loading a screen.
        runCatching { graph.providers.selectedId }
        registerActivityLifecycleCallbacks(AppVisibility)
        com.adamsbuilds.valflix.debrid.CloudWatch.load(graph.prefs)
    }
}

/**
 * Whether ValFlix is on screen, and whether something is playing (the player open): background work
 * (the cloud download check) waits while playing and only posts a notification when ValFlix is off screen.
 */
object AppVisibility : android.app.Application.ActivityLifecycleCallbacks {
    @Volatile private var started = 0
    @Volatile private var players = 0
    val onScreen: Boolean get() = started > 0
    val playing: Boolean get() = players > 0

    private fun isPlayer(a: android.app.Activity) = a is com.adamsbuilds.valflix.player.PlayerActivity
    override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {
        com.adamsbuilds.valflix.core.AppLog.opened()
        if (!isPlayer(a)) return
        players++
        // The player opening closes any long-press menu, so it isn't still open when playback ends.
        com.adamsbuilds.valflix.ui.CardMenu.close()
    }
    override fun onActivityDestroyed(a: android.app.Activity) { if (isPlayer(a)) players = (players - 1).coerceAtLeast(0) }
    override fun onActivityStarted(a: android.app.Activity) { started++ }
    override fun onActivityStopped(a: android.app.Activity) { started = (started - 1).coerceAtLeast(0) }
    override fun onActivityResumed(a: android.app.Activity) {}
    override fun onActivityPaused(a: android.app.Activity) {}
    override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
}

/**
 * Keeps the details of the last crash in a file so ValFlix can show them on the next start
 * (a photo of that screen is enough to track the problem down).
 */
object CrashLog {
    private fun file(context: Context) = java.io.File(context.filesDir, "last_crash.txt")

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Keep the system log from this session; after the crash it's gone otherwise.
            runCatching { com.adamsbuilds.valflix.core.AppLog.saveSystemLog() }
            runCatching {
                val trace = java.io.StringWriter().also { error.printStackTrace(java.io.PrintWriter(it)) }.toString()
                file(context).writeText(
                    "ValFlix ${BuildConfig.VERSION_NAME} · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MODEL}\n" +
                        "Thread: ${thread.name}\n\n" + trace.take(6000)
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The saved crash report, if ValFlix crashed since it was last shown. */
    fun read(context: Context): String? = file(context).takeIf { it.exists() }?.readText()?.ifBlank { null }

    /** Shown: kept for a day as the one a log includes (it used to be deleted, so a log sent after it had none). */
    fun clear(context: Context) {
        val shown = java.io.File(context.filesDir, "last_crash_shown.txt")
        shown.delete()
        if (!file(context).renameTo(shown)) file(context).delete()
    }

    /** The last crash for a log: one not shown yet, or one shown in the last day. */
    fun forLog(context: Context): String? = read(context)
        ?: java.io.File(context.filesDir, "last_crash_shown.txt").takeIf { it.exists() && System.currentTimeMillis() - it.lastModified() < 24 * 3_600_000L }
            ?.readText()?.ifBlank { null }
}

class AppGraph(context: Context) {
    val prefs = Prefs(context)
    val tmdb = Tmdb(prefs)

    val trakt = Trakt(prefs).also { t -> t.imdbOf = { type, id -> tmdb.details(type, id)?.imdbId } }
    val simkl = Simkl(prefs, tmdb)
    val mdblist = MdbListAccount(prefs, tmdb)
    val punchplay = PunchPlay(prefs, tmdb)
    val wetrakr = WeTrakr(prefs, tmdb)
    val metaAccounts: List<MetaAccount> = listOf(trakt, simkl, mdblist, punchplay, wetrakr)
    /** The watch provider (ValFlix, Trakt, Simkl, MDBList, PunchPlay or WeTrakr) and where watched changes go. */
    val providers = WatchProviders(prefs, listOf(trakt, simkl, mdblist, punchplay, wetrakr), LocalTracker(prefs, tmdb))
    val watch = WatchState(prefs, providers, tmdb)
    /** Exact air times for upcoming episodes (TVmaze, else Trakt or Simkl; TMDb only has dates). */
    val airTimes = com.adamsbuilds.valflix.accounts.AirTimes(trakt, simkl, providers, tmdb)
    /** Episodes already streaming though TMDb dates them later (TVmaze's earlier date). */
    val early = com.adamsbuilds.valflix.accounts.EarlyAir(prefs, tmdb).also { e ->
        tmdb.earlyDates = e::dates
        trakt.earlyOf = { id -> e.dates(id).keys }
        watch.onShows = e::check
        e.lastWatched = { providers.current.lastWatched() }
        e.onChange = { shows -> watch.recountAired(shows); com.adamsbuilds.valflix.ui.Rows.invalidatePersonal() }
    }
    /** TVmaze's pictures for episodes TMDb has none of yet. */
    val pictures = com.adamsbuilds.valflix.accounts.EpisodePictures(tmdb).also { p -> tmdb.episodePictures = p::of }
    /** When the episodes in Continue Watching and Next Episode came out, kept on the device. */
    val airDates = com.adamsbuilds.valflix.accounts.AirDates(
        java.io.File(prefs.filesDir, "air_dates.txt"),
        fetch = { show, season -> tmdb.seasonAsDated(show, season).map { com.adamsbuilds.valflix.accounts.AirDates.Ep(it.number, it.airDate, it.stillPath) } },
        sooner = { show -> early.dates(show).mapValues { (at, out) -> com.adamsbuilds.valflix.accounts.AirDates.Ep(at.second, out.date, out.picture.ifBlank { null }) } },
    )
    val personal = PersonalRows(prefs, tmdb, providers.drops, providers.spots, early, airDates, watch::allWatchedShows) { providers.current }
    /** Favorites (this device only), shown in Library. */
    val favorites = com.adamsbuilds.valflix.core.Favorites(prefs)
    val collectionFavorites = com.adamsbuilds.valflix.core.CollectionFavorites(prefs)
    /** Every linked service with lists. */
    fun listServices(): List<ListService> = listOf<ListService>(trakt, mdblist, punchplay, wetrakr).filter { it.linked }
    fun listService(id: String): ListService? = listOf<ListService>(trakt, mdblist, punchplay, wetrakr).firstOrNull { it.id == id }
    val updater = Updater(prefs)

    val torbox = TorBox(prefs)
    // Also the default order (until Service priority is set): which debrid plays a source cached on
    // several, and the order in the priority list. TorBox first, Real-Debrid last.
    val debrids: List<DebridService> = listOf(
        torbox, Premiumize(prefs), AllDebrid(prefs), Offcloud(prefs), RealDebrid(prefs),
    )

    val easynews = Easynews(prefs)
    val usenet = Usenet(prefs)
    val torrentIndexers = com.adamsbuilds.valflix.scrape.TorrentIndexers(prefs)
    val scrapers = Scrapers(prefs, easynews, usenet, torrentIndexers)
    val subtitles = com.adamsbuilds.valflix.subs.OpenSubtitles(prefs)
    /** Your own Plex, Jellyfin and Emby servers. */
    val servers = com.adamsbuilds.valflix.servers.MediaServers(prefs).also { s ->
        scrapers.servers = s::searches
        scrapers.hasServers = { s.any }
        scrapers.serverAway = s::awayNow
    }
    val sources = SourceEngine(prefs, scrapers, debrids, torbox, servers = servers, showsNamed = { name, year ->
        tmdb.searchTyped(name, com.adamsbuilds.valflix.tmdb.MediaType.TV, year)?.map { it.id to it.title }
    }, episodeTitles = { id, season -> tmdb.seasonAsDated(id, season).map { it.name } }) { id ->
        com.adamsbuilds.valflix.ui.Watchable.outAtHome(tmdb, prefs.filesDir, id)
    }.also { e ->
        e.cloud.watchedOf = { id -> watch.surelyWatched(id) }
        val app = context.applicationContext ?: context
        val tv by lazy { com.adamsbuilds.valflix.ui.isTelevision(app) }
        e.noDolby = { prefs.dolbyVision == "hdr10" || tv && com.adamsbuilds.valflix.player.SoundSystem.dolbyVision(app) == false }
    }
}

val Context.graph: AppGraph get() = (applicationContext as ValFlixApp).graph

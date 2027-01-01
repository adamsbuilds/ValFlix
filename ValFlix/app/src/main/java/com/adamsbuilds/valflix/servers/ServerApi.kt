package com.adamsbuilds.valflix.servers

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.HttpResult
import com.adamsbuilds.valflix.core.intOrNull
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import org.json.JSONObject
import java.net.URLEncoder

internal fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

/** A server, the address it's being reached on, and its sign-in. */
class Conn(val server: Server, val address: Address, val token: String) { val base: String get() = address.url }

class Page(val entries: List<Entry>, val total: Int)

/** What ValFlix asks a server, whichever kind it is. Every failure is a [ServerProblem] and is logged with its address (never the sign-in). */
interface ServerApi {
    suspend fun libraries(c: Conn): List<Library>
    /** A page of a library's movies or shows; [newest]: the latest added first. */
    suspend fun page(c: Conn, lib: Library, shows: Boolean, start: Int, size: Int, newest: Boolean = false): Page
    /** Titles by name, straight from the server (something added since its library was last read). */
    suspend fun named(c: Conn, libs: List<Library>, title: String, shows: Boolean): List<Entry>
    suspend fun seasons(c: Conn, show: String): List<ServerSeason>
    suspend fun episodes(c: Conn, show: String, season: ServerSeason): List<ServerEpisode>
    /** Every episode of a show in one request: a second way when going season by season doesn't work. */
    suspend fun allEpisodes(c: Conn, show: String): List<ServerEpisode>
    suspend fun files(c: Conn, item: String): List<ServerFile>
    /** [path] of a [ServerFile] or [ServerSub] as a link that plays, sign-in included. */
    fun link(c: Conn, path: String): String

    companion object {
        private val said = java.util.Collections.synchronizedSet(HashSet<String>())

        /** A library of something else (music, home videos, collections), once a session: why a server's own total can be higher. */
        fun notRead(c: Conn, name: String?, type: String) {
            if (said.add("${c.server.id}|$name|$type")) AppLog.i("servers", "${c.server.name}: library ${name ?: "?"} isn't read, its kind is \"$type\"")
        }

        /** What went wrong, in a few words. */
        fun why(r: HttpResult): String {
            val b = r.body.lowercase()
            return when {
                r.code == 401 -> "sign-in refused (401)"
                r.code == 403 -> "refused (403)"
                r.code > 0 -> "error ${r.code}"
                "unable to resolve" in b || "no address associated" in b -> "address not found"
                "timeout" in b || "timed out" in b -> "no answer in time"
                "trust anchor" in b || "certificate" in b || "ssl" in b || "handshake" in b || "not verified" in b -> "its secure certificate isn't accepted"
                "canceled" in b -> "no answer in time"
                else -> "couldn't connect"
            }
        }

        /** The words of an error page, short and with its markup gone. */
        fun words(body: String): String = body.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim().take(160)
    }
}

internal suspend fun ask(c: Conn, path: String, headers: Map<String, String>, timeoutSec: Int = 15): JSONObject {
    val started = System.currentTimeMillis()
    val r = Http.get(c.base + path, headers, timeoutSec)
    val ms = System.currentTimeMillis() - started
    val o = if (r.ok) r.obj() else null
    if (o != null) return o
    val why = if (r.ok) "its answer couldn't be read" else ServerApi.why(r)
    AppLog.w("servers", "${c.server.name} (${c.server.kind.label}): $why after $ms ms over ${c.address.label} · ${path.take(150)}" +
        ServerApi.words(r.body).let { if (it.isBlank()) "" else " · said: $it" })
    throw ServerProblem(why, r.code)
}

/** Plex (developer.plex.tv/pms). */
class PlexApi(private val headers: (String) -> Map<String, String>) : ServerApi {
    private suspend fun get(c: Conn, path: String, timeoutSec: Int = 15, extra: Map<String, String> = emptyMap()): JSONObject =
        ask(c, path, headers(c.token) + extra, timeoutSec).optJSONObject("MediaContainer") ?: throw ServerProblem("its answer couldn't be read")

    override suspend fun libraries(c: Conn): List<Library> =
        get(c, "/library/sections").optJSONArray("Directory")?.objects().orEmpty().mapNotNull { d ->
            val type = d.optString("type")
            if (type != "movie" && type != "show") null.also { ServerApi.notRead(c, d.str("title"), type) } else Library(d.optString("key"), d.str("title") ?: "Library", type == "show", type == "movie")
        }

    override suspend fun page(c: Conn, lib: Library, shows: Boolean, start: Int, size: Int, newest: Boolean): Page {
        val o = get(
            c, "/library/sections/${enc(lib.id)}/all?type=${if (shows) 2 else 1}&includeGuids=1" + if (newest) "&sort=addedAt:desc" else "", 45,
            mapOf("X-Plex-Container-Start" to "$start", "X-Plex-Container-Size" to "$size"),
        )
        val list = o.optJSONArray("Metadata")?.objects().orEmpty()
        return Page(list.mapNotNull { entry(it) }, o.intOrNull("totalSize") ?: (start + list.size))
    }

    override suspend fun named(c: Conn, libs: List<Library>, title: String, shows: Boolean): List<Entry> =
        libs.filter { if (shows) it.shows else it.movies }.flatMap { lib ->
            get(c, "/library/sections/${enc(lib.id)}/all?type=${if (shows) 2 else 1}&includeGuids=1&title=${enc(title)}", extra = mapOf("X-Plex-Container-Start" to "0", "X-Plex-Container-Size" to "30"))
                .optJSONArray("Metadata")?.objects().orEmpty().mapNotNull { entry(it) }
        }

    override suspend fun seasons(c: Conn, show: String): List<ServerSeason> =
        get(c, "/library/metadata/${enc(show)}/children").optJSONArray("Metadata")?.objects().orEmpty()
            .filter { it.optString("type", "season") == "season" }
            .mapNotNull { s -> val n = s.intOrNull("index"); val id = s.str("ratingKey"); if (n == null || id == null) null else ServerSeason(n, id) }

    override suspend fun episodes(c: Conn, show: String, season: ServerSeason): List<ServerEpisode> = episodesIn(get(c, "/library/metadata/${enc(season.id)}/children", 30), season.number)

    override suspend fun allEpisodes(c: Conn, show: String): List<ServerEpisode> = episodesIn(get(c, "/library/metadata/${enc(show)}/allLeaves", 45), null)

    override suspend fun files(c: Conn, item: String): List<ServerFile> =
        get(c, "/library/metadata/${enc(item)}").optJSONArray("Metadata")?.objects()?.firstOrNull()?.let { files(it) }.orEmpty()

    override fun link(c: Conn, path: String): String = c.base + path + (if ('?' in path) "&" else "?") + "X-Plex-Token=" + enc(c.token)

    /** The parsing, apart from the asking, so it can be tested. */
    companion object {
        private val tmdbId = Regex("""(?:tmdb|themoviedb)://(\d+)""")
        private val imdbId = Regex("""imdb://(tt\d+)""")

        fun entry(o: JSONObject): Entry? {
            val type = o.optString("type")
            if (type != "movie" && type != "show") return null
            val ids = o.optJSONArray("Guid")?.objects().orEmpty().mapNotNull { it.str("id") } + listOfNotNull(o.str("guid"))
            return Entry(
                type == "show", o.str("ratingKey") ?: return null,
                ids.firstNotNullOfOrNull { tmdbId.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0,
                ids.firstNotNullOfOrNull { imdbId.find(it)?.groupValues?.get(1) }.orEmpty(),
                o.str("title").orEmpty(), o.optInt("year"), o.optLong("addedAt"),
            )
        }

        fun episodesIn(o: JSONObject, season: Int?): List<ServerEpisode> = o.optJSONArray("Metadata")?.objects().orEmpty().mapNotNull { e ->
            ServerEpisode(e.intOrNull("parentIndex") ?: season ?: return@mapNotNull null, e.intOrNull("index") ?: return@mapNotNull null, e.str("ratingKey") ?: return@mapNotNull null, files(e))
        }

        fun files(o: JSONObject): List<ServerFile> = o.optJSONArray("Media")?.objects().orEmpty().mapNotNull { m ->
            val parts = m.optJSONArray("Part")?.objects().orEmpty()
            val p = parts.firstOrNull { it.str("key") != null } ?: return@mapNotNull null
            val streams = p.optJSONArray("Stream")?.objects().orEmpty()
            val video = streams.firstOrNull { it.optInt("streamType") == 1 }
            val sound = streams.filter { it.optInt("streamType") == 2 }.let { l -> l.firstOrNull { yes(it, "selected") } ?: l.firstOrNull { yes(it, "default") } ?: l.firstOrNull() }
            val title = o.str("grandparentTitle")?.let { "$it S%02dE%02d".format(o.optInt("parentIndex"), o.optInt("index")) }
                ?: (o.str("title").orEmpty() + (o.intOrNull("year")?.let { " ($it)" } ?: ""))
            val width = m.optInt("width"); val height = m.optInt("height")
            val res = m.optString("videoResolution").lowercase()
            val name = p.str("file")?.let { FileFacts.base(it) }?.ifBlank { null }
                ?: "$title ${if (res.toIntOrNull() != null) res + "p" else res} ${m.optString("videoCodec")}".trim()
            // Only told once the file's streams are listed: null leaves it to the name.
            val hdr = video?.let { v ->
                val dv = yes(v, "DOVIPresent")
                val curve = v.optString("colorTrc")
                // Profile 5 has no HDR10 picture, whatever its curve is called.
                listOfNotNull(if (dv) "DV" else null, if ((curve == "smpte2084" || curve == "arib-std-b67") && !(dv && v.optString("DOVIProfile") == "5")) "HDR" else null)
            }
            ServerFile(
                item = o.optString("ratingKey"), media = m.optString("id"), name = name, path = p.optString("key"), bytes = p.optLong("size"),
                quality = if (width > 0 || height > 0) FileFacts.quality(width, height, name)
                    else when (res) { "4k" -> "4K"; "1080" -> "1080p"; "720" -> "720p"; "" -> FileFacts.quality(0, 0, name); else -> "SD" },
                tags = FileFacts.tags(
                    name, m.optString("videoCodec"), hdr, m.optString("audioCodec"),
                    listOfNotNull(sound?.str("extendedDisplayTitle"), sound?.str("displayTitle"), sound?.str("title"), sound?.str("profile"), m.str("audioProfile")).joinToString(" "),
                    m.optInt("audioChannels"),
                ),
                subs = streams.filter { it.optInt("streamType") == 3 && it.str("key") != null }.map { s ->
                    ServerSub(s.optString("key"), (s.str("language") ?: s.str("languageCode") ?: "Subtitles") + " (" + s.optString("codec", "srt") + (if (yes(s, "forced")) ", forced" else "") + ")")
                },
                parts = parts.size,
            )
        }

        /** Plex says yes as true, 1 or "1". */
        private fun yes(o: JSONObject, key: String): Boolean = o.optBoolean(key) || o.optString(key) == "1"
    }
}

/** Jellyfin and Emby: one began as the other, and what ValFlix asks is the same but for the sign-in. */
class JellyApi(private val kind: ServerKind, private val headers: (String) -> Map<String, String>) : ServerApi {
    private suspend fun get(c: Conn, path: String, timeoutSec: Int = 15): JSONObject = ask(c, root(kind, "") + path, headers(c.token), timeoutSec)
    private fun user(c: Conn) = enc(c.server.userId)

    override suspend fun libraries(c: Conn): List<Library> =
        get(c, if (kind == ServerKind.EMBY) "/Users/${user(c)}/Views" else "/UserViews?userId=${user(c)}").optJSONArray("Items")?.objects().orEmpty().mapNotNull { v ->
            val type = v.optString("CollectionType").lowercase()
            // No type: movies and shows together.
            if (type !in setOf("movies", "tvshows", "", "mixed", "null")) null.also { ServerApi.notRead(c, v.str("Name"), type) }
            else Library(v.optString("Id"), v.str("Name") ?: "Library", shows = type != "movies", movies = type != "tvshows")
        }

    private fun items(c: Conn, more: String): String =
        (if (kind == ServerKind.EMBY) "/Users/${user(c)}/Items?" else "/Items?userId=${user(c)}&") + "Recursive=true&Fields=ProviderIds,DateCreated${if (kind == ServerKind.EMBY) ",ProductionYear" else ""}&EnableImages=false&EnableUserData=false&$more"

    override suspend fun page(c: Conn, lib: Library, shows: Boolean, start: Int, size: Int, newest: Boolean): Page {
        val o = get(c, items(c, "ParentId=${enc(lib.id)}&IncludeItemTypes=${if (shows) "Series" else "Movie"}&StartIndex=$start&Limit=$size&" +
            if (newest) "SortBy=DateCreated&SortOrder=Descending" else "SortBy=SortName&SortOrder=Ascending"), 45)
        val list = o.optJSONArray("Items")?.objects().orEmpty()
        return Page(list.mapNotNull { entry(it) }, o.intOrNull("TotalRecordCount") ?: (start + list.size))
    }

    override suspend fun named(c: Conn, libs: List<Library>, title: String, shows: Boolean): List<Entry> =
        libs.filter { if (shows) it.shows else it.movies }.flatMap { lib ->
            get(c, items(c, "ParentId=${enc(lib.id)}&IncludeItemTypes=${if (shows) "Series" else "Movie"}&Limit=30&SearchTerm=${enc(title)}"))
                .optJSONArray("Items")?.objects().orEmpty().mapNotNull { entry(it) }
        }

    override suspend fun seasons(c: Conn, show: String): List<ServerSeason> =
        get(c, "/Shows/${enc(show)}/Seasons?userId=${user(c)}").optJSONArray("Items")?.objects().orEmpty()
            .mapNotNull { s -> val n = s.intOrNull("IndexNumber"); val id = s.str("Id"); if (n == null || id == null) null else ServerSeason(n, id) }

    override suspend fun episodes(c: Conn, show: String, season: ServerSeason): List<ServerEpisode> =
        episodesIn(get(c, "/Shows/${enc(show)}/Episodes?userId=${user(c)}&seasonId=${enc(season.id)}&Fields=MediaSources,Path", 30), season.number, kind)

    override suspend fun allEpisodes(c: Conn, show: String): List<ServerEpisode> =
        episodesIn(get(c, "/Shows/${enc(show)}/Episodes?userId=${user(c)}&Fields=MediaSources,Path", 45), null, kind)

    override suspend fun files(c: Conn, item: String): List<ServerFile> =
        files(get(c, if (kind == ServerKind.EMBY) "/Users/${user(c)}/Items/${enc(item)}" else "/Items/${enc(item)}?userId=${user(c)}"), kind)

    override fun link(c: Conn, path: String): String =
        c.base + root(kind, "") + path + (if ('?' in path) "&" else "?") + (if (kind == ServerKind.EMBY) "api_key=" else "ApiKey=") + enc(c.token)

    companion object {
        /** Emby's own docs put its API under /emby; Jellyfin 12 took that away. */
        fun root(kind: ServerKind, base: String): String = base + if (kind == ServerKind.EMBY) "/emby" else ""

        /** A provider id, whatever its capitals ("Tmdb", "tmdb"). */
        private fun id(o: JSONObject, name: String): String {
            val ids = o.optJSONObject("ProviderIds") ?: return ""
            return ids.keys().asSequence().firstOrNull { it.equals(name, true) }?.let { ids.optString(it) }.orEmpty()
        }

        fun entry(o: JSONObject): Entry? {
            val type = o.optString("Type")
            if (type != "Movie" && type != "Series") return null
            val added = o.str("DateCreated")?.let { d -> runCatching { java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.parse(d.take(19))!!.time / 1000 }.getOrNull() } ?: 0L
            return Entry(type == "Series", o.str("Id") ?: return null, id(o, "tmdb").toIntOrNull() ?: 0, id(o, "imdb").takeIf { it.startsWith("tt") }.orEmpty(), o.str("Name").orEmpty(), o.optInt("ProductionYear"), added)
        }

        fun episodesIn(o: JSONObject, season: Int?, kind: ServerKind): List<ServerEpisode> = o.optJSONArray("Items")?.objects().orEmpty().flatMap { e ->
            // Episodes the server knows of and doesn't have.
            if (e.optString("LocationType") == "Virtual") return@flatMap emptyList()
            val s = e.intOrNull("ParentIndexNumber") ?: season ?: return@flatMap emptyList()
            val n = e.intOrNull("IndexNumber") ?: return@flatMap emptyList()
            val item = e.str("Id") ?: return@flatMap emptyList()
            // One file with several episodes in it (S01E01-E02).
            val last = (e.intOrNull("IndexNumberEnd") ?: n).coerceIn(n, n + 20)
            val f = files(e, kind)
            (n..last).map { ServerEpisode(s, it, item, f) }
        }

        fun files(o: JSONObject, kind: ServerKind): List<ServerFile> = o.optJSONArray("MediaSources")?.objects().orEmpty().mapNotNull { m ->
            val item = o.str("Id") ?: return@mapNotNull null
            val media = m.str("Id") ?: return@mapNotNull null
            // A disc's folder or image can't be played as one file.
            if (m.optString("VideoType").lowercase() in setOf("bluray", "dvd", "iso")) return@mapNotNull null
            val streams = m.optJSONArray("MediaStreams")?.objects().orEmpty()
            val video = streams.firstOrNull { it.optString("Type") == "Video" }
            val sound = streams.filter { it.optString("Type") == "Audio" }.let { l -> l.firstOrNull { it.optBoolean("IsDefault") } ?: l.firstOrNull() }
            val name = m.str("Path")?.let { FileFacts.base(it.substringBefore('?')) }?.ifBlank { null } ?: m.str("Name") ?: o.str("Name").orEmpty()
            val hdr = video?.let { v ->
                val said = listOf("VideoRangeType", "VideoRange", "ExtendedVideoType", "ExtendedVideoSubType").joinToString(" ") { k -> v.optString(k) }.lowercase()
                listOfNotNull(
                    if ("dovi" in said || "dolbyvision" in said || v.has("DvProfile") && !v.isNull("DvProfile")) "DV" else null,
                    if ("hdr10plus" in said) "HDR10+" else if ("hdr" in said || "hlg" in said) "HDR" else null,
                )
            }
            ServerFile(
                item = item, media = media, name = name, path = "/Videos/${enc(item)}/stream?static=true&mediaSourceId=${enc(media)}", bytes = m.optLong("Size"),
                quality = FileFacts.quality(video?.optInt("Width") ?: 0, video?.optInt("Height") ?: 0, name),
                tags = FileFacts.tags(name, video?.optString("Codec").orEmpty(), hdr, sound?.optString("Codec").orEmpty(),
                    listOfNotNull(sound?.str("DisplayTitle"), sound?.str("Title"), sound?.str("Profile")).joinToString(" "), sound?.optInt("Channels") ?: 0),
                subs = streams.filter { it.optString("Type") == "Subtitle" && it.optBoolean("IsExternal") }.mapNotNull { s ->
                    val codec = s.optString("Codec").lowercase()
                    val ext = when (codec) { "srt", "subrip" -> "srt"; "ass", "ssa" -> "ass"; "vtt", "webvtt" -> "vtt"; else -> return@mapNotNull null }
                    val lang = s.str("Language")?.let { java.util.Locale(it).getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { it } } ?: "Subtitles"
                    ServerSub("/Videos/${enc(item)}/${enc(media)}/Subtitles/${s.optInt("Index")}/Stream.$ext", "$lang ($ext${if (s.optBoolean("IsForced")) ", forced" else ""})")
                },
            )
        }
    }
}

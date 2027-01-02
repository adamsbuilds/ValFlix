package com.adamsbuilds.valflix.debrid

import com.adamsbuilds.valflix.accounts.CodeStyle
import com.adamsbuilds.valflix.accounts.DeviceCode
import com.adamsbuilds.valflix.accounts.completeUrl
import com.adamsbuilds.valflix.accounts.DeviceLinkable
import com.adamsbuilds.valflix.accounts.KeyLinkable
import com.adamsbuilds.valflix.accounts.PollResult
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.core.urlEncode
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Source
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// ---------------------------------------------------------------- Real-Debrid

class RealDebrid(private val prefs: Prefs) : DebridService(), DeviceLinkable {
    override val id = "rd"
    override val name = "Real-Debrid"
    override val short = "RD"
    private val openClientId = "X245A4XAIBGVM"
    private val api = "https://api.real-debrid.com/rest/1.0/"
    private val oauth = "https://api.real-debrid.com/oauth/v2/"

    override val linked: Boolean get() = prefs.str("rd.token").isNotBlank()

    override fun unlink() {
        prefs.remove("rd.token", "rd.refresh", "rd.client_id", "rd.secret", "rd.expires")
        signIn.forget()
    }

    override val needsRelink: Boolean get() = linked && signIn.rejected

    /** Access tokens last about an hour; the renewal code comes with this device's own client id and secret. */
    private val signIn = com.adamsbuilds.valflix.accounts.SignIn(
        prefs, "rd", "Real-Debrid", "rd.token", "rd.refresh", "rd.expires",
        earlySec = 120,
        send = { code -> exchange(code) },
        values = { o ->
            buildMap {
                put("rd.token", o.optString("access_token"))
                o.str("refresh_token")?.let { put("rd.refresh", it) }
                put("rd.expires", System.currentTimeMillis() / 1000 + o.optLong("expires_in", 3600))
            }
        },
        onGone = { unlink() },
    )

    private suspend fun exchange(code: String) = Http.postFormOnce(
        "${oauth}token", listOf(
            "client_id" to prefs.str("rd.client_id"),
            "client_secret" to prefs.str("rd.secret"),
            "code" to code,
            "grant_type" to "http://oauth.net/grant_type/device/1.0",
        )
    )

    override suspend fun startDeviceLink(): DeviceCode? {
        val res = Http.get("${oauth}device/code?client_id=$openClientId&new_credentials=yes")
        val o = res.obj() ?: return null
        val deviceCode = o.str("device_code") ?: return null
        return DeviceCode(
            userCode = o.optString("user_code"),
            verifyUrl = o.str("verification_url") ?: "https://real-debrid.com/device",
            intervalSec = o.optInt("interval", 5),
            expiresInSec = o.optInt("expires_in", 600),
            qrUrl = completeUrl(o, o.optString("user_code"), "https://real-debrid.com/device", CodeStyle.PATH),
        ) {
            val cred = Http.get("${oauth}device/credentials?client_id=$openClientId&code=$deviceCode").obj()
            val cid = cred?.str("client_id")
            val secret = cred?.str("client_secret")
            if (cid == null || secret == null) PollResult.PENDING
            else {
                prefs.setNow(mapOf("rd.client_id" to cid, "rd.secret" to secret, "rd.refresh" to deviceCode))
                val o = exchange(deviceCode).obj()?.takeIf { it.str("access_token") != null }
                if (o != null) { signIn.save(o); PollResult.DONE } else PollResult.FAILED
            }
        }
    }

    private suspend fun token(): String? {
        if (!linked || signIn.rejected) return null
        signIn.ensureFresh()
        return prefs.str("rd.token").ifBlank { null }
    }

    private suspend fun auth(): Map<String, String> = mapOf("Authorization" to "Bearer ${token() ?: ""}")

    override suspend fun status(): String? {
        val o = signIn.call { Http.get("${api}user", auth()) }.obj() ?: return null
        val until = o.str("expiration")?.take(10) ?: ""
        return "${o.optString("username")} · ${o.optString("type").replaceFirstChar { it.uppercase() }}" +
            if (until.isNotBlank()) " until $until" else ""
    }

    // (Lasts about an hour, unlike a permanent key.)
    override suspend fun checkerKey(): String? = token()

    // Real-Debrid has no cache check of its own any more: sources show as cached on it when one of the
    // user's add-ons (set up with their Real-Debrid key) or their cache checker marks them so.
    override suspend fun checkCached(hashes: List<String>, q: ScrapeQuery): Set<String> = emptySet()

    /**
     * A just-added torrent's files. Real-Debrid lists them only once it has read the magnet (status
     * "magnet_conversion" until then), and choosing files before that is refused as "parameter_missing":
     * asked again every 1.5 seconds for up to 15.
     */
    private suspend fun filesOf(torrentId: String, h: Map<String, String>): List<JSONObject> {
        repeat(11) { i ->
            if (i > 0) delay(1_500)
            val info = Http.get("${api}torrents/info/$torrentId", h).obj() ?: return@repeat
            val files = info.optJSONArray("files")?.objects().orEmpty()
            if (files.isNotEmpty()) return files
            if (info.optString("status") in setOf("magnet_error", "error", "virus", "dead")) return emptyList()
        }
        return emptyList()
    }

    override suspend fun resolve(source: Source, q: ScrapeQuery): String? {
        if (signIn.rejected) return null
        var added: String? = null
        try {
            // Adding isn't cut short when you leave: Real-Debrid would have it, and ValFlix not know which it was.
            withContext(NonCancellable) {
                added = signIn.call { Http.postForm("${api}torrents/addMagnet", listOf("magnet" to source.magnet), auth()) }.obj()?.str("id")
                added?.let { TempItems.using(this@RealDebrid, it); TempItems.added(prefs, this@RealDebrid, it, source.name, source.hash) }
            }
            val torrentId = added ?: return null
            val h = auth()
            val files = filesOf(torrentId, h)
            val file = FilePick.pick(files, { it.optString("path") }, { it.optLong("bytes") }, q, source) ?: return null
            Http.postForm("${api}torrents/selectFiles/$torrentId", listOf("files" to file.optString("id")), h)
            var link: String? = null
            repeat(6) {
                if (link != null) return@repeat
                val i = Http.get("${api}torrents/info/$torrentId", h).obj()
                if (i?.optString("status") == "downloaded") link = i.optJSONArray("links")?.optString(0)
                else delay(1000)
            }
            val l = link ?: return null
            val un = Http.postForm("${api}unrestrict/link", listOf("link" to l), h).obj() ?: return null
            return un.str("download")
        } finally {
            // Like Red Light: drop the temporary torrent; the unrestricted link keeps working.
            added?.let { TempItems.finish(prefs, this, it) }
        }
    }

    override val hasCloud: Boolean get() = true

    override suspend fun cloudList(): List<CloudItem>? {
        if (signIn.rejected) return null
        val r = signIn.call { Http.get("${api}torrents?limit=2500", auth(), timeoutSec = 25) }
        if (r.code == 204) return emptyList()
        val arr = r.arr() ?: return null
        return arr.objects().filter { it.optString("status") == "downloaded" }.map { o ->
            CloudItem(id, o.optString("id"), o.optString("filename"), o.optLong("bytes"), hash = o.str("hash")?.lowercase())
        }
    }

    /** A torrent's chosen files, each with its link (Real-Debrid lists links in the same order). */
    override suspend fun cloudFiles(item: CloudItem): List<CloudFile> {
        val info = Http.get("${api}torrents/info/${item.id}", auth()).obj() ?: return emptyList()
        val links = info.optJSONArray("links")
        return info.optJSONArray("files")?.objects().orEmpty().filter { it.optInt("selected") == 1 }.mapIndexed { i, f ->
            CloudFile(f.optString("id"), f.optString("path").trimStart('/'), f.optLong("bytes"), links?.optString(i)?.takeIf { it.isNotBlank() })
        }
    }

    override suspend fun cloudLink(ref: CloudRef): String? {
        val link = ref.link ?: cloudFiles(CloudItem(id, ref.itemId, "", 0L)).firstOrNull { it.id == ref.fileId }?.link ?: return null
        return Http.postForm("${api}unrestrict/link", listOf("link" to link), auth()).obj()?.str("download")
    }

    override suspend fun removeFromCloud(item: CloudItem): Boolean =
        Http.delete("${api}torrents/delete/${item.id}", auth()).let { it.ok || it.code == 204 || it.code == 404 }

    /** Added with every video file chosen, and left in your torrents. */
    override suspend fun keepInCloud(source: Source): Boolean {
        if (signIn.rejected) return false
        val res = signIn.call { Http.postForm("${api}torrents/addMagnet", listOf("magnet" to source.magnet), auth()) }
        val add = res.obj()
        val torrentId = add?.str("id")
        if (torrentId == null) {
            // Real-Debrid's own reason (too_many_active_downloads, infringing_file…), for the log.
            AppLog.w("cloud", "Real-Debrid: add refused (HTTP ${res.code}${add?.str("error")?.let { " $it" } ?: ""})")
            return refused(add?.str("error"))
        }
        val files = filesOf(torrentId, auth())
        if (files.isEmpty()) {
            // Real-Debrid took the magnet but couldn't read its file list (no one sharing it): files can't be
            // picked, so it would sit there unused. Removed, and said so.
            AppLog.w("cloud", "Real-Debrid: no file list for the torrent after waiting, removed it")
            Http.delete("${api}torrents/delete/$torrentId", auth())
            return refused("no_files")
        }
        val videos = files.filter { FilePick.isVideo(it.optString("path")) }.map { it.optString("id") }
        val r = Http.postForm("${api}torrents/selectFiles/$torrentId", listOf("files" to videos.joinToString(",").ifBlank { "all" }), auth())
        if (r.ok || r.code == 204) return true
        AppLog.w("cloud", "Real-Debrid: choosing the files was refused (HTTP ${r.code}${r.obj()?.str("error")?.let { " $it" } ?: ""})")
        return refused(r.obj()?.str("error"))
    }
}

// ---------------------------------------------------------------- Premiumize

/**
 * Links with a code through ValFlix's own Premiumize app when one is built in, otherwise with a pasted
 * API key. Premiumize's device page doesn't take the code from the link, so the QR just opens the page.
 */
class Premiumize(private val prefs: Prefs) : DebridService(), DeviceLinkable, KeyLinkable {
    override val id = "pm"
    override val name = "Premiumize"
    override val short = "PM"
    override val keyUrl = "https://www.premiumize.me/account"
    private val api = "https://www.premiumize.me/api/"
    private val clientId get() = prefs.premiumizeClientId
    override val codeLinking: Boolean get() = clientId.isNotBlank()
    private val key get() = prefs.str("pm.key")
    private val token get() = prefs.str("pm.token")

    override val linked: Boolean get() = key.isNotBlank() || token.isNotBlank()
    override fun unlink() = prefs.remove("pm.key", "pm.token", "pm.client")

    /** OAuth token goes in a header; an API key goes in the query string. */
    private fun url(path: String): String = if (token.isNotBlank()) "$api$path" else "$api$path?apikey=${key.urlEncode()}"
    private fun auth(): Map<String, String> = if (token.isNotBlank()) mapOf("Authorization" to "Bearer $token") else emptyMap()

    override suspend fun startDeviceLink(): DeviceCode? {
        if (clientId.isBlank()) return null
        val o = Http.postForm("https://www.premiumize.me/token", listOf("response_type" to "device_code", "client_id" to clientId)).obj() ?: return null
        val deviceCode = o.str("device_code") ?: return null
        val userCode = o.str("user_code") ?: return null
        val page = o.str("verification_uri") ?: "https://www.premiumize.me/device"
        return DeviceCode(
            userCode = userCode,
            verifyUrl = page,
            intervalSec = o.optInt("interval", 5),
            expiresInSec = o.optInt("expires_in", 600),
            qrUrl = page,
        ) {
            val r = Http.postForm(
                "https://www.premiumize.me/token",
                listOf("grant_type" to "device_code", "client_id" to clientId, "code" to deviceCode),
            ).obj()
            val access = r?.str("access_token")
            when {
                access != null -> { prefs.set("pm.token", access); prefs.set("pm.client", clientId); PollResult.DONE }
                r?.optString("error") == "access_denied" || r?.optString("error") == "expired_token" -> PollResult.FAILED
                else -> PollResult.PENDING
            }
        }
    }

    override suspend fun linkWithKey(key: String): String? {
        val o = Http.get("${api}account/info?apikey=${key.trim().urlEncode()}").obj()
        if (o?.optString("status") != "success") return o?.optString("message")?.ifBlank { null } ?: "Premiumize didn't accept that key."
        prefs.set("pm.key", key.trim())
        return null
    }

    override suspend fun status(): String? {
        val o = Http.get(url("account/info"), auth()).obj() ?: return null
        if (o.optString("status") != "success") return "Link rejected - unlink and link again"
        val until = o.optLong("premium_until", 0)
        return if (until > 0) "Premium until " + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(until * 1000))
        else "Free account"
    }

    override suspend fun checkCached(hashes: List<String>, q: ScrapeQuery): Set<String> {
        val out = HashSet<String>()
        hashes.chunked(100).forEach { chunk ->
            val form = chunk.map { "items[]" to it }
            val o = Http.postForm(url("cache/check"), form, auth(), timeoutSec = 30).obj() ?: return@forEach
            val resp = o.optJSONArray("response") ?: return@forEach
            chunk.forEachIndexed { i, h -> if (resp.optBoolean(i, false)) out += h }
        }
        return out
    }

    override suspend fun resolve(source: Source, q: ScrapeQuery): String? {
        val o = Http.postForm(url("transfer/directdl"), listOf("src" to source.magnet), auth()).obj() ?: return null
        if (o.optString("status") != "success") return null
        val files = o.optJSONArray("content")?.objects().orEmpty()
        val f = FilePick.pick(files, { it.optString("path") }, { it.optLong("size") }, q, source) ?: return null
        com.adamsbuilds.valflix.player.DiscLanguages.find(files, { it.optString("path") }, f, { it.optLong("size") }) { it.str("link") }
        return f.str("link") ?: f.str("stream_link")
    }

    override val hasCloud: Boolean get() = true

    /** Premiumize hands out a cached torrent's file list without storing anything in the cloud. */
    override suspend fun look(source: Source): List<CloudFile>? {
        val o = Http.postForm(url("transfer/directdl"), listOf("src" to source.magnet), auth(), timeoutSec = 8).obj() ?: return null
        if (o.optString("status") != "success") return null
        return o.optJSONArray("content")?.objects()?.map { CloudFile("", it.optString("path"), it.optLong("size")) }
    }

    private fun withParam(path: String, param: String) = url(path).let { if ('?' in it) "$it&$param" else "$it?$param" }

    /** Every file in your cloud; one item per top folder (a transfer), files at the top on their own. */
    override suspend fun cloudList(): List<CloudItem>? {
        val o = Http.get(url("item/listall"), auth(), timeoutSec = 30).obj() ?: return null
        if (o.optString("status") != "success") return null
        val files = o.optJSONArray("files")?.objects().orEmpty().map { f ->
            val name = f.optString("name")
            val path = f.optString("path").trim('/').let { p -> if (p.isBlank()) name else if (p.endsWith(name)) p else "$p/$name" }
            CloudFile(f.optString("id"), path, f.optLong("size"))
        }
        return files.groupBy { it.path.substringBefore('/', "") }.flatMap { (folder, fs) ->
            if (folder.isBlank()) fs.map { CloudItem(id, it.id, it.path, it.bytes, listOf(it)) }
            else listOf(CloudItem(id, "folder:$folder", folder, fs.sumOf { it.bytes }, fs))
        }
    }

    override suspend fun cloudLink(ref: CloudRef): String? {
        val o = Http.get(withParam("item/details", "id=${ref.fileId.urlEncode()}"), auth()).obj() ?: return null
        return o.str("link") ?: o.str("stream_link")
    }

    override suspend fun keepInCloud(source: Source): Boolean {
        val o = Http.postForm(url("transfer/create"), listOf("src" to source.magnet), auth()).obj() ?: return refused(null)
        return o.optString("status") == "success" || refused(o.str("message"))
    }

    /** Premiumize's cloud has files, not torrents: a torrent is ready when its transfer has finished. */
    override suspend fun readyHashes(hashes: List<String>): Set<String>? {
        val o = Http.get(url("transfer/list"), auth(), timeoutSec = 30).obj() ?: return null
        if (o.optString("status") != "success") return null
        val done = o.optJSONArray("transfers")?.objects().orEmpty()
            .filter { it.optString("status") in setOf("finished", "seeding") }
            .map { (it.optString("src") + " " + it.optString("name")).lowercase() }
        return hashes.map { it.lowercase() }.filter { h -> done.any { h in it } }.toSet()
    }

    /** A top-level file by its id; a transfer's folder by its name in your root folder. */
    override suspend fun removeFromCloud(item: CloudItem): Boolean {
        if (!item.id.startsWith("folder:")) {
            return Http.postForm(url("item/delete"), listOf("id" to item.id), auth()).obj()?.optString("status") == "success"
        }
        val name = item.id.removePrefix("folder:")
        val folder = Http.get(url("folder/list"), auth()).obj()?.optJSONArray("content")?.objects().orEmpty()
            .firstOrNull { it.optString("type") == "folder" && it.optString("name") == name } ?: return false
        return Http.postForm(url("folder/delete"), listOf("id" to folder.optString("id")), auth()).obj()?.optString("status") == "success"
    }
}

// ---------------------------------------------------------------- AllDebrid

class AllDebrid(private val prefs: Prefs) : DebridService(), DeviceLinkable {
    override val id = "ad"
    override val name = "AllDebrid"
    override val short = "AD"
    private val agent = "ValFlix"
    private val api = "https://api.alldebrid.com/v4/"
    private val key get() = prefs.str("ad.key")

    override val linked: Boolean get() = key.isNotBlank()
    override fun unlink() = prefs.remove("ad.key")

    private fun url(path: String, extra: String = "") = "$api$path?agent=$agent&apikey=${key.urlEncode()}$extra"

    override suspend fun startDeviceLink(): DeviceCode? {
        val d = Http.get("${api}pin/get?agent=$agent").obj()?.optJSONObject("data") ?: return null
        val pin = d.str("pin") ?: return null
        val check = d.str("check") ?: return null
        return DeviceCode(
            userCode = pin,
            verifyUrl = d.str("base_url") ?: "https://alldebrid.com/pin/",
            intervalSec = 5,
            expiresInSec = d.optInt("expires_in", 600),
            qrUrl = completeUrl(d, pin, "https://alldebrid.com/pin", CodeStyle.PIN),
        ) {
            val r = Http.get("${api}pin/check?agent=$agent&check=$check&pin=$pin").obj()
            val data = r?.optJSONObject("data")
            val apikey = data?.str("apikey")
            when {
                data?.optBoolean("activated") == true && apikey != null -> { prefs.set("ad.key", apikey); PollResult.DONE }
                r?.optString("status") == "error" -> PollResult.FAILED
                else -> PollResult.PENDING
            }
        }
    }

    override suspend fun status(): String? {
        val u = Http.get(url("user")).obj()?.optJSONObject("data")?.optJSONObject("user") ?: return null
        val until = u.optLong("premiumUntil", 0)
        val date = if (until > 0) java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(until * 1000)) else ""
        return u.optString("username") + if (date.isNotBlank()) " · Premium until $date" else ""
    }

    override suspend fun checkerKey(): String? = key.ifBlank { null }

    // Same as Real-Debrid: cached marks come from the user's add-ons or cache checker.
    override suspend fun checkCached(hashes: List<String>, q: ScrapeQuery): Set<String> = emptySet()

    private fun flatten(arr: JSONArray?, prefix: String, out: MutableList<Triple<String, Long, String>>) {
        arr?.objects()?.forEach { f ->
            val n = f.optString("n")
            val children = f.optJSONArray("e")
            if (children != null) flatten(children, "$prefix$n/", out)
            else f.str("l")?.let { out += Triple("$prefix$n", f.optLong("s"), it) }
        }
    }

    override suspend fun resolve(source: Source, q: ScrapeQuery): String? {
        // One you already have comes back under the same id: it's yours, and stays.
        val before = cloudList()?.map { it.id }?.toSet()
        var added: String? = null
        try {
            val magnet = withContext(NonCancellable) {
                val up = Http.get(url("magnet/upload", "&magnets[]=" + source.magnet.urlEncode())).obj()
                up?.optJSONObject("data")?.optJSONArray("magnets")?.optJSONObject(0)?.also { m ->
                    added = m.str("id")?.also { id ->
                        TempItems.using(this@AllDebrid, id)
                        noteTemp(prefs, before, id, source)
                    }
                }
            } ?: return null
            val magnetId = added ?: return null
            if (!magnet.optBoolean("ready", false)) return null
            val filesResp = Http.postForm(
                "${api}magnet/files?agent=$agent&apikey=${key.urlEncode()}",
                listOf("id[]" to magnetId),
            ).obj()
            val files = mutableListOf<Triple<String, Long, String>>()
            flatten(filesResp?.optJSONObject("data")?.optJSONArray("magnets")?.optJSONObject(0)?.optJSONArray("files"), "", files)
            val f = FilePick.pick(files, { it.first }, { it.second }, q, source) ?: return null
            com.adamsbuilds.valflix.player.DiscLanguages.find(files, { it.first }, f, { it.second }) { d -> Http.get(url("link/unlock", "&link=" + d.third.urlEncode())).obj()?.optJSONObject("data")?.str("link") }
            return Http.get(url("link/unlock", "&link=" + f.third.urlEncode())).obj()
                ?.optJSONObject("data")?.str("link")
        } finally {
            added?.let { TempItems.finish(prefs, this, it) }
        }
    }

    override val hasCloud: Boolean get() = true

    override suspend fun cloudList(): List<CloudItem>? {
        // (v4's own was replaced by this one.)
        val r = Http.postForm("https://api.alldebrid.com/v4.1/magnet/status?agent=$agent&apikey=${key.urlEncode()}", listOf("status" to "ready"))
        val o = r.obj()
        if (o?.optString("status") != "success") {
            com.adamsbuilds.valflix.core.AppLog.w("cloud", "AllDebrid's answer: HTTP ${r.code} ${o?.optJSONObject("error")?.str("code")?.take(40) ?: ""}")
            return null
        }
        val data = o.optJSONObject("data")
        val magnets = data?.optJSONArray("magnets")?.objects() ?: data?.optJSONObject("magnets")?.let { listOf(it) }.orEmpty()
        return magnets.filter { it.optInt("statusCode", 4) == 4 }.map { m ->
            val links = m.optJSONArray("links")?.objects()?.map { l ->
                CloudFile(l.optString("link"), l.optString("filename"), l.optLong("size"), l.str("link"))
            }?.takeIf { it.isNotEmpty() }
            CloudItem(id, m.optString("id"), m.optString("filename"), m.optLong("size"), links, m.str("hash")?.lowercase())
        }
    }

    override suspend fun cloudFiles(item: CloudItem): List<CloudFile> {
        item.files?.let { return it }
        val r = Http.postForm("${api}magnet/files?agent=$agent&apikey=${key.urlEncode()}", listOf("id[]" to item.id)).obj()
        val files = mutableListOf<Triple<String, Long, String>>()
        flatten(r?.optJSONObject("data")?.optJSONArray("magnets")?.optJSONObject(0)?.optJSONArray("files"), "", files)
        return files.map { (path, size, link) -> CloudFile(link, path, size, link) }
    }

    override suspend fun cloudLink(ref: CloudRef): String? {
        val link = ref.link ?: ref.fileId
        return Http.get(url("link/unlock", "&link=" + link.urlEncode())).obj()?.optJSONObject("data")?.str("link")
    }

    override suspend fun removeFromCloud(item: CloudItem): Boolean =
        Http.get(url("magnet/delete", "&id=${item.id}")).obj().let {
            it?.optString("status") == "success" || it?.optJSONObject("error")?.str("code") == "MAGNET_INVALID_ID"
        }

    override suspend fun keepInCloud(source: Source): Boolean {
        val up = Http.get(url("magnet/upload", "&magnets[]=" + source.magnet.urlEncode())).obj()
        val m = up?.optJSONObject("data")?.optJSONArray("magnets")?.optJSONObject(0)
        if (m?.str("id") != null) return true
        return refused(m?.optJSONObject("error")?.str("message") ?: up?.optJSONObject("error")?.str("message"))
    }
}

// ---------------------------------------------------------------- TorBox

/** Links with TorBox's own device code (no app credentials needed), or a pasted API key. */
class TorBox(private val prefs: Prefs) : DebridService(), DeviceLinkable, KeyLinkable {
    override val id = "tb"
    override val name = "TorBox"
    override val short = "TB"
    override val keyUrl = "https://torbox.app/settings"
    private val api = "https://api.torbox.app/v1/api/"
    private val key get() = prefs.str("tb.key")
    private fun auth(k: String = key) = mapOf("Authorization" to "Bearer $k")

    override val linked: Boolean get() = key.isNotBlank()
    override fun unlink() = prefs.remove("tb.key")

    override suspend fun startDeviceLink(): DeviceCode? {
        val start = Http.get("${api}user/auth/device/start?app=ValFlix").obj() ?: return null
        if (!start.optBoolean("success")) return null
        val d = start.optJSONObject("data") ?: return null
        val deviceCode = d.str("device_code") ?: return null
        val userCode = d.str("code") ?: return null
        val complete = d.str("verification_uri_complete") ?: d.str("friendly_verification_url")
        val qr = if (complete != null && complete.contains(userCode)) complete
        else "https://torbox.app/oauth/device?app=ValFlix&code=${userCode.urlEncode()}"
        return DeviceCode(
            userCode = userCode,
            verifyUrl = "https://torbox.app/oauth/device",
            intervalSec = d.optInt("interval", 5),
            expiresInSec = 900,
            qrUrl = qr,
        ) {
            val body = JSONObject().put("device_code", deviceCode).put("code", userCode).toString()
            val r = Http.postJson("${api}user/auth/device/token", body).obj()
            val data = r?.opt("data")
            val token = when {
                r?.optBoolean("success") != true -> null
                data is String && data.isNotBlank() -> data.trim()
                data is JSONObject -> listOf("token", "api_token", "api_key", "access_token").firstNotNullOfOrNull { data.str(it) }
                else -> null
            }
            val err = r?.optString("error").orEmpty().uppercase()
            when {
                token != null -> { prefs.set("tb.key", token); PollResult.DONE }
                err in setOf("ITEM_NOT_FOUND", "DEVICE_CODE_EXPIRED", "DEVICE_CODE_INVALID", "INVALID_DEVICE_CODE") -> PollResult.FAILED
                else -> PollResult.PENDING
            }
        }
    }

    override suspend fun linkWithKey(key: String): String? {
        val o = Http.get("${api}user/me", auth(key.trim())).obj()
        if (o?.optBoolean("success") != true) return o?.optString("detail")?.ifBlank { null } ?: "TorBox didn't accept that key."
        prefs.set("tb.key", key.trim())
        return null
    }

    override suspend fun status(): String? {
        val d = Http.get("${api}user/me", auth()).obj()?.optJSONObject("data") ?: return null
        val plan = when (d.optInt("plan", 0)) { 1 -> "Essential"; 2 -> "Pro"; 3 -> "Standard"; else -> "Free" }
        val until = d.optString("premium_expires_at").take(10)
        return d.optString("email") + " · $plan" + if (until.isNotBlank() && until != "null") " until $until" else ""
    }

    override suspend fun checkCached(hashes: List<String>, q: ScrapeQuery): Set<String> {
        val out = HashSet<String>()
        hashes.chunked(100).forEach { chunk ->
            val body = JSONObject().put("hashes", JSONArray(chunk)).toString()
            // Episodes: with each torrent's files, for a pack's exact sizes (the same one request). Should that be slow or fail, without.
            val o = (if (q.isMovie) null else Http.postJson("${api}torrents/checkcached?format=list&list_files=true", body, auth(), timeoutSec = 8).obj()?.takeIf { it.optBoolean("success") })
                ?: Http.postJson("${api}torrents/checkcached?format=list", body, auth(), timeoutSec = 10).obj() ?: return@forEach
            when (val data = o.opt("data")) {
                is JSONArray -> data.objects().forEach { t ->
                    val h = t.str("hash")?.lowercase() ?: return@forEach
                    out += h
                    val files = t.optJSONArray("files")?.objects().orEmpty()
                    TorrentFiles.put(h, files.map { f -> CloudFile(f.optInt("id").toString(), f.str("name") ?: f.optString("short_name"), f.optLong("size")) })
                }
                is JSONObject -> data.keys().forEach { out += it.lowercase() }
            }
        }
        return out
    }

    /**
     * Ids already in your TorBox list ([kind] "torrents" or "usenet"), so we never remove something you added
     * yourself. Null when it couldn't be read.
     */
    private suspend fun listIds(kind: String): Set<String>? = runCatching {
        val o = Http.get("$api$kind/mylist${fresh()}", auth(), timeoutSec = 15).obj()
        if (o?.optBoolean("success") != true) null
        else o.optJSONArray("data")?.objects().orEmpty().mapNotNull { it.optLong("id", -1).takeIf { id -> id > 0 } }.map { "${kind[0]}:$it" }.toSet()
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()

    override suspend fun resolve(source: Source, q: ScrapeQuery): String? {
        // Like Real-Debrid and AllDebrid (and Red Light): the torrent is only added to make the link,
        // then taken off your list again. The link keeps working. Anything already there stays.
        val before = listIds("torrents")
        var added: Long? = null
        try {
            // Adding isn't cut short when you leave: TorBox would have it, and ValFlix not know which it was.
            withContext(NonCancellable) {
                changedAt = System.currentTimeMillis()
                added = Http.postForm(
                    "${api}torrents/createtorrent",
                    listOf("magnet" to source.magnet, "seed" to "3", "allow_zip" to "false"),
                    auth(),
                ).obj()?.optJSONObject("data")?.optLong("torrent_id", -1)?.takeIf { it > 0 }
                added?.let { TempItems.using(this@TorBox, "t:$it"); noteTemp(prefs, before, "t:$it", source) }
            }
            val torrentId = added ?: return null
            var files: List<JSONObject> = emptyList()
            for (i in 0 until 10) {
                val item = Http.get("${api}torrents/mylist?id=$torrentId&bypass_cache=true", auth()).obj()?.optJSONObject("data")
                files = item?.optJSONArray("files")?.objects().orEmpty()
                if (files.isNotEmpty()) break
                delay(1000)
            }
            val f = FilePick.pick(files, { it.str("name") ?: it.optString("short_name") }, { it.optLong("size") }, q, source) ?: return null
            com.adamsbuilds.valflix.player.DiscLanguages.find(files, { it.str("name") ?: it.optString("short_name") }, f, { it.optLong("size") }) { d ->
                Http.get("${api}torrents/requestdl?token=${key.urlEncode()}&torrent_id=$torrentId&file_id=${d.optInt("id")}", auth(), timeoutSec = 6).obj()?.str("data")
            }
            val r = Http.get("${api}torrents/requestdl?token=${key.urlEncode()}&torrent_id=$torrentId&file_id=${f.optInt("id")}", auth(), timeoutSec = 28).obj()
            return r?.str("data")
        } finally {
            added?.let { TempItems.finish(prefs, this, "t:$it") }
        }
    }

    override val hasCloud: Boolean get() = true

    /**
     * When ValFlix last added or removed something, for a link too. TorBox asks that its list cache be skipped
     * only after a change, not on every look. It refreshes about every 10 minutes otherwise, so for that long
     * the cached list could still have something that's been taken off since.
     */
    @Volatile private var changedAt = 0L
    private fun fresh() = if (System.currentTimeMillis() - changedAt < 10 * 60_000L) "?bypass_cache=true" else ""

    /** Your finished torrents and Usenet downloads, with their files. */
    override suspend fun cloudList(): List<CloudItem>? {
        val t = Http.get("${api}torrents/mylist${fresh()}", auth(), timeoutSec = 25).obj() ?: return null
        if (!t.optBoolean("success")) return null
        fun items(kind: String, arr: List<JSONObject>) = arr
            .filter { it.optBoolean("download_finished") || it.optBoolean("download_present") }
            .map { o ->
                CloudItem(
                    id, "$kind:${o.optLong("id")}", o.optString("name"), o.optLong("size"),
                    o.optJSONArray("files")?.objects().orEmpty().map { f -> CloudFile(f.optInt("id").toString(), f.str("name") ?: f.optString("short_name"), f.optLong("size")) },
                    o.str("hash")?.lowercase(),
                )
            }
        val usenet = runCatching {
            Http.get("${api}usenet/mylist${fresh()}", auth(), timeoutSec = 25).obj()?.optJSONArray("data")?.objects().orEmpty()
        }.getOrDefault(emptyList())
        return items("t", t.optJSONArray("data")?.objects().orEmpty()) + items("u", usenet)
    }

    override suspend fun cloudLink(ref: CloudRef): String? {
        val kind = ref.itemId.substringBefore(':')
        val itemId = ref.itemId.substringAfter(':')
        val url = if (kind == "u") "${api}usenet/requestdl?token=${key.urlEncode()}&usenet_id=$itemId&file_id=${ref.fileId}"
        else "${api}torrents/requestdl?token=${key.urlEncode()}&torrent_id=$itemId&file_id=${ref.fileId}"
        return Http.get(url, auth(), timeoutSec = 28).obj()?.str("data")
    }

    override suspend fun removeFromCloud(item: CloudItem): Boolean {
        val id = item.id.substringAfter(':').toLongOrNull() ?: return false
        changedAt = System.currentTimeMillis()
        val r = if (item.id.startsWith("u:")) Http.postJson("${api}usenet/controlusenetdownload", JSONObject().put("usenet_id", id).put("operation", "delete").toString(), auth())
        else Http.postJson("${api}torrents/controltorrent", JSONObject().put("torrent_id", id).put("operation", "delete").toString(), auth())
        val o = r.obj()
        return o?.optBoolean("success") == true || r.code == 404 || o?.str("error")?.contains("NOT_FOUND") == true
    }

    override suspend fun keepInCloud(source: Source): Boolean {
        changedAt = System.currentTimeMillis()
        val o = Http.postForm("${api}torrents/createtorrent", listOf("magnet" to source.magnet, "seed" to "3", "allow_zip" to "false"), auth()).obj()
        return o?.optBoolean("success") == true || refused(o?.str("detail") ?: o?.str("error"))
    }

    // ---- Usenet (TorBox Pro): ported from Red Light's torbox_api usenet_hashes_cached / resolve_nzb ----

    /** Which NZBs (by the MD5 of their download link) TorBox already has, so they play straight away. */
    suspend fun usenetCached(md5s: List<String>): Set<String> {
        val out = HashSet<String>()
        md5s.filter { it.length == 32 }.distinct().chunked(100).forEach { chunk ->
            val body = JSONObject().put("hashes", JSONArray(chunk)).toString()
            val o = Http.postJson("${api}usenet/checkcached?format=list", body, auth(), timeoutSec = 15).obj() ?: return@forEach
            when (val data = o.opt("data")) {
                is JSONArray -> (0 until data.length()).forEach { i ->
                    when (val e = data.opt(i)) {
                        is String -> out += e.lowercase()
                        is JSONObject -> e.str("hash")?.lowercase()?.let { out += it }
                    }
                }
                is JSONObject -> data.keys().forEach { k ->
                    if (k.length == 32) out += k.lowercase()
                    data.optJSONObject(k)?.str("hash")?.lowercase()?.let { out += it }
                }
            }
        }
        return out
    }

    /** Sends the NZB to TorBox, waits for its files and returns a playable link to the right one. */
    suspend fun resolveNzb(link: String, name: String, q: ScrapeQuery): String? {
        changedAt = System.currentTimeMillis()
        val before = listIds("usenet")
        var added: Long? = null
        try {
            withContext(NonCancellable) {
                val created = Http.postForm("${api}usenet/createusenetdownload", listOf("link" to link, "name" to name), auth(), timeoutSec = 30)
                    .obj()?.optJSONObject("data")
                added = listOf("usenetdownload_id", "usenet_id", "id").firstNotNullOfOrNull { k -> created?.optLong(k, -1)?.takeIf { it > 0 } }
                added?.let { TempItems.using(this@TorBox, "u:$it"); noteTemp(prefs, before, "u:$it", name, "") }
            }
            val id = added ?: return null
            var files: List<JSONObject> = emptyList()
            for (i in 0 until 60) {
                val item = Http.get("${api}usenet/mylist?id=$id&bypass_cache=true", auth()).obj()?.let { o ->
                    o.optJSONObject("data") ?: o.optJSONArray("data")?.optJSONObject(0)
                }
                val finished = item != null && (item.optBoolean("download_finished") || item.optBoolean("cached") || item.optDouble("progress", 0.0) >= 0.99)
                files = item?.optJSONArray("files")?.objects().orEmpty()
                if (finished && files.isNotEmpty()) break
                delay(1500)
            }
            val f = FilePick.pick(files, { it.str("name") ?: it.optString("short_name") }, { it.optLong("size") }, q) ?: return null
            val r = Http.get("${api}usenet/requestdl?token=${key.urlEncode()}&usenet_id=$id&file_id=${f.optInt("id")}", auth(), timeoutSec = 28).obj()
            return r?.str("data")
        } finally {
            // Same as torrents: off your list again once the link is made, unless it was already there.
            added?.let { TempItems.finish(prefs, this, "u:$it") }
        }
    }
}

// ---------------------------------------------------------------- Offcloud

/** Links with a device code like Red Light (no key to type); a pasted API key also works. */
class Offcloud(private val prefs: Prefs) : DebridService(), DeviceLinkable, KeyLinkable {
    override val id = "oc"
    override val name = "Offcloud"
    override val short = "OC"
    override val keyUrl = "https://offcloud.com/#/account"
    private val api = "https://offcloud.com/api/"
    private val oauth = "https://offcloud.com/oauth/"
    private val key get() = prefs.str("oc.key")
    private val token get() = prefs.str("oc.token")

    override val linked: Boolean get() = key.isNotBlank() || token.isNotBlank()
    override fun unlink() = prefs.remove("oc.key", "oc.token")

    /** OAuth token as a Bearer header, or the API key as ?key= */
    private fun url(path: String): String =
        if (token.isNotBlank()) "$api$path" else "$api$path?key=${key.urlEncode()}"
    private fun auth(): Map<String, String> = if (token.isNotBlank()) mapOf("Authorization" to "Bearer $token") else emptyMap()

    override suspend fun startDeviceLink(): DeviceCode? {
        val o = Http.postJson("${oauth}device/code", "{}").obj() ?: return null
        val deviceCode = o.str("device_code") ?: return null
        val userCode = o.str("user_code") ?: return null
        return DeviceCode(
            userCode = userCode,
            verifyUrl = o.str("verification_uri") ?: o.str("verification_url") ?: "https://offcloud.com/activate",
            intervalSec = o.optInt("interval", 5),
            expiresInSec = o.optInt("expires_in", 600),
            qrUrl = completeUrl(o, userCode, "https://offcloud.com/activate", CodeStyle.QUERY),
        ) {
            val body = JSONObject()
                .put("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .put("device_code", deviceCode)
                .toString()
            val r = Http.postJson("${oauth}token", body).obj()
            val access = r?.str("access_token")
            when {
                access != null -> { prefs.set("oc.token", access); PollResult.DONE }
                r?.optString("error").let { it == "expired_token" || it == "access_denied" } -> PollResult.FAILED
                else -> PollResult.PENDING
            }
        }
    }

    override suspend fun linkWithKey(key: String): String? {
        val body = JSONObject().put("hashes", JSONArray(listOf("0000000000000000000000000000000000000000"))).toString()
        val res = Http.postJson("${api}cache?key=${key.trim().urlEncode()}", body)
        if (!res.ok || res.obj()?.has("error") == true) return "Offcloud didn't accept that key."
        prefs.set("oc.key", key.trim())
        return null
    }

    override suspend fun status(): String? = if (token.isNotBlank()) "Linked" else "API key linked"

    override suspend fun checkCached(hashes: List<String>, q: ScrapeQuery): Set<String> {
        val out = HashSet<String>()
        hashes.chunked(100).forEach { chunk ->
            val body = JSONObject().put("hashes", JSONArray(chunk)).toString()
            val o = Http.postJson(url("cache"), body, auth(), timeoutSec = 15).obj() ?: return@forEach
            val arr = o.optJSONArray("cachedItems") ?: return@forEach
            for (i in 0 until arr.length()) out += arr.optString(i).lowercase()
        }
        // Episodes: what's in the cached ones, for exact sizes. An extra: the search goes on without it if it's slow.
        // (Not for a single one: that's Resume asking, which waits only a few seconds.)
        if (!q.isMovie && out.isNotEmpty() && hashes.size > 1) kotlinx.coroutines.withTimeoutOrNull(6_000L) {
            hashes.map { it.lowercase() }.filter { it in out && TorrentFiles.get(it) == null }.distinct().chunked(100).forEach { filesInside(it) }
        }
        return out
    }

    /**
     * Many cached torrents' files in one request, adding nothing (not in Offcloud's docs; other debrid apps use it).
     * It wants whole magnets: a bare hash is answered as not cached. Answers come in the order asked.
     */
    private suspend fun filesInside(hashes: List<String>) {
        val body = JSONObject().put("urls", JSONArray(hashes.map { "magnet:?xt=urn:btih:$it" })).put("includeFiles", true).toString()
        val arr = Http.postJson(url("cache/info"), body, auth(), timeoutSec = 6).arr() ?: return
        if (arr.length() != hashes.size) return
        hashes.forEachIndexed { i, h ->
            TorrentFiles.put(h, arr.optJSONObject(i)?.optJSONArray("files")?.objects().orEmpty().map { f ->
                val folder = f.optJSONArray("folder")?.let { a -> (0 until a.length()).joinToString("/") { a.optString(it) } } ?: f.optString("folder")
                CloudFile("", "$folder/${f.optString("filename")}".trimStart('/'), f.optLong("size"))
            })
        }
    }

    override suspend fun resolve(source: Source, q: ScrapeQuery): String? {
        // Cached: Offcloud hands out the files straight away, nothing goes into your cloud (Red Light does this first).
        runCatching { fromCache(source, q) }.getOrNull()?.let { return it }
        if (FilePick.overLimit) return null
        // Otherwise through your cloud. Its links stop working once the item is removed, so it's
        // removed when the player closes (never something that was already in your cloud).
        val before = runCatching {
            Http.get(url("cloud/history"), auth(), timeoutSec = 15).arr()?.objects().orEmpty().mapNotNull { it.str("requestId") }.toSet()
        }.getOrDefault(emptySet())
        val body = JSONObject().put("url", source.magnet).toString()
        val o = Http.postJson(url("cloud"), body, auth()).obj() ?: return null
        val requestId = o.str("requestId")
        val ours = requestId != null && requestId !in before
        val link = runCatching { cloudLink(o, requestId, q, source) }.getOrNull()
        if (ours) {
            if (link == null) runCatching { removeFromCloud(requestId!!) }
            // Add packs to cloud keeps a pack; anything else is taken off when the player closes.
            else if (!DebridCloud.keeps(prefs, id, source, q)) PlaybackCleanup.add("Offcloud item") { removeFromCloud(requestId!!) }
        }
        return link
    }

    private suspend fun cloudLink(o: JSONObject, requestId: String?, q: ScrapeQuery, source: Source): String? {
        if (o.optString("status") != "downloaded") return null
        requestId ?: return null
        val explore = Http.get(url("cloud/explore/$requestId"), auth()).arr()
        if (explore == null || explore.length() == 0) return o.str("url")
        val links = (0 until explore.length()).map { explore.optString(it) }.filter { it.startsWith("http") }
        return FilePick.pick(links, { java.net.URLDecoder.decode(it.substringAfterLast('/'), "UTF-8") }, { 0L }, q, source)
            ?.also { f -> com.adamsbuilds.valflix.player.DiscLanguages.find(links, { java.net.URLDecoder.decode(it.substringAfterLast('/'), "UTF-8") }, f) { it } }
            ?: links.firstOrNull { FilePick.isVideo(it) }.takeIf { !q.isMovie || links.count { l -> FilePick.isVideo(l) } <= 1 }
    }

    /** A cached torrent's files without adding anything to your cloud. */
    private suspend fun cachedFiles(source: Source, timeoutSec: Int): List<JSONObject> {
        val body = JSONObject().put("url", source.magnet).toString()
        val r = Http.postJson(url("cache/download"), body, auth(), timeoutSec = timeoutSec)
        return (r.arr() ?: r.obj()?.optJSONArray("files") ?: r.obj()?.optJSONArray("data"))?.objects().orEmpty()
            .filter { it.str("url")?.startsWith("http") == true }
    }
    private fun fileName(o: JSONObject) = o.str("filename") ?: o.str("fileName") ?: o.optString("url").substringAfterLast('/')

    override suspend fun look(source: Source): List<CloudFile>? =
        cachedFiles(source, 8).map { CloudFile("", fileName(it), it.optLong("size")) }.ifEmpty { null }

    private suspend fun fromCache(source: Source, q: ScrapeQuery): String? {
        val files = cachedFiles(source, 20)
        if (files.isEmpty()) return null
        val f = FilePick.pick(files, { fileName(it) }, { it.optLong("size") }, q, source)
            ?: return null
        return f.str("url")?.replace(" ", "%20")
    }

    private suspend fun removeFromCloud(requestId: String) {
        Http.get(url("cloud/remove/$requestId"), auth(), timeoutSec = 15)
    }

    override val hasCloud: Boolean get() = true

    override suspend fun cloudList(): List<CloudItem>? {
        val arr = Http.get(url("cloud/history"), auth(), timeoutSec = 25).arr() ?: return null
        return arr.objects().filter { it.optString("status") == "downloaded" }.map { o ->
            val requestId = o.optString("requestId")
            val name = o.optString("fileName")
            val server = o.str("server")
            // A single file's link is known; a folder's files come from cloud/explore.
            val single = if (o.optBoolean("isDirectory") || server == null) null
            else listOf(CloudFile("0", name, o.optLong("fileSize"), "https://$server.offcloud.com/cloud/download/$requestId/${name.urlEncode().replace("+", "%20")}"))
            CloudItem(id, requestId, name, o.optLong("fileSize"), single)
        }
    }

    override suspend fun cloudFiles(item: CloudItem): List<CloudFile> {
        item.files?.let { return it }
        val explore = Http.get(url("cloud/explore/${item.id}"), auth()).arr() ?: return emptyList()
        return (0 until explore.length()).map { explore.optString(it) }.filter { it.startsWith("http") }.map { link ->
            CloudFile(link, item.name + "/" + java.net.URLDecoder.decode(link.substringAfterLast('/'), "UTF-8"), 0L, link)
        }
    }

    override suspend fun cloudLink(ref: CloudRef): String? = ref.link ?: ref.fileId.takeIf { it.startsWith("http") }

    override suspend fun removeFromCloud(item: CloudItem): Boolean = runCatching { removeFromCloud(item.id); true }.getOrDefault(false)

    override suspend fun keepInCloud(source: Source): Boolean {
        val o = Http.postJson(url("cloud"), JSONObject().put("url", source.magnet).toString(), auth()).obj() ?: return refused(null)
        return o.str("requestId") != null || refused(o.str("error") ?: o.str("message"))
    }
}

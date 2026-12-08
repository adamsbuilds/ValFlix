package com.adamsbuilds.valflix.update

import android.content.Context
import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import org.json.JSONArray

/**
 * What changed in each official release, newest first. The list is published next to the official
 * APK (valflix/changelog.json in the repo), so even older installs see newer releases; a copy ships
 * in the app (assets/changelog.json) for when that can't be reached.
 */
object Changelog {
    class Release(val version: String, val date: String, val notes: List<String>)

    private const val URL = "https://raw.githubusercontent.com/adamsbuilds/repo/master/valflix/changelog.json"

    @Volatile private var remote: List<Release>? = null

    /** The running version without its test/beta suffix ("0.1.111-test220" -> "0.1.111"). */
    val installed: String get() = BuildConfig.VERSION_NAME.substringBefore('-')

    fun bundled(context: Context): List<Release> =
        runCatching { parse(context.assets.open("changelog.json").bufferedReader().use { it.readText() }) }
            .onFailure { AppLog.w("update", "bundled changelog unreadable: ${it.message}") }
            .getOrDefault(emptyList())

    /** The published list merged with the bundled one (the published wording wins), newest first. */
    suspend fun load(context: Context): List<Release> {
        val published = remote ?: runCatching {
            val r = Http.get(URL, timeoutSec = 15)
            if (r.ok) parse(r.body) else { AppLog.w("update", "changelog -> HTTP ${r.code}"); null }
        }.getOrNull()?.also { remote = it }
        val byVersion = LinkedHashMap<String, Release>()
        bundled(context).forEach { byVersion[it.version] = it }
        published.orEmpty().forEach { byVersion[it.version] = it }
        return byVersion.values.sortedWith { a, b -> compare(b.version, a.version) }
    }

    fun parse(json: String): List<Release> {
        val arr = JSONArray(json)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val v = o.optString("version").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val n = o.optJSONArray("notes")
            Release(v, o.optString("date"), (0 until (n?.length() ?: 0)).map { n!!.optString(it) }.filter { it.isNotBlank() })
        }
    }

    fun compare(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    /** "2026-12-03" -> "Dec 3, 2026" (as given when it isn't a date). */
    fun prettyDate(date: String): String = runCatching {
        java.time.LocalDate.parse(date).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy", java.util.Locale.US))
    }.getOrDefault(date)
}

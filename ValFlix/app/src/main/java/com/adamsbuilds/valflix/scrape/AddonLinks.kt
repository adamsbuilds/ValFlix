package com.adamsbuilds.valflix.scrape

import org.json.JSONArray
import org.json.JSONObject

/**
 * An add-on's link as it goes into Send log: the address and settings stay readable, but every debrid
 * key (and any other key, token or password) is swapped for the service's name, so no one's personal
 * keys leave their device. Add-ons keep their settings in the link in three ways:
 *
 * - key=value pairs in a path segment or the query (Torrentio: `realdebrid=KEY|qualityfilter=…`);
 * - a base64 block of JSON (Comet, MediaFusion's older links and others), decoded, masked and shown;
 * - an encrypted block that can't be read (AIOStreams, newer MediaFusion links): shown as [config hidden].
 */
object AddonLinks {
    private val DEBRIDS = mapOf(
        "realdebrid" to "Real-Debrid", "real-debrid" to "Real-Debrid", "rd" to "Real-Debrid",
        "alldebrid" to "AllDebrid", "ad" to "AllDebrid",
        "premiumize" to "Premiumize", "pm" to "Premiumize",
        "torbox" to "TorBox", "tb" to "TorBox",
        "debridlink" to "Debrid-Link", "debrid-link" to "Debrid-Link", "dl" to "Debrid-Link",
        "offcloud" to "Offcloud", "oc" to "Offcloud",
        "easydebrid" to "EasyDebrid", "putio" to "Put.io",
    )

    private val SECRET = Regex("(?i)(key|token|apikey|api_key|password|passwd|pass|secret|auth|cookie|session)")

    /** [url] with its keys taken out. */
    fun forLog(url: String): String = runCatching {
        val scheme = url.substringBefore("://", "")
        val rest = if (scheme.isEmpty()) url else url.substringAfter("://")
        val pathAndQuery = rest.substringAfter('/', "")
        val host = rest.substringBefore('/')
        val path = pathAndQuery.substringBefore('?')
        val query = pathAndQuery.substringAfter('?', "")
        val segments = path.split('/').map { maskSegment(it) }
        val q = if (query.isEmpty()) "" else "?" + maskPairs(query, '&')
        (if (scheme.isEmpty()) "" else "$scheme://") + host + (if (path.isEmpty() && pathAndQuery.isEmpty()) "" else "/" + segments.joinToString("/")) + q
    }.getOrDefault("[link hidden]")

    private fun maskSegment(raw: String): String {
        if (raw.isEmpty()) return raw
        val seg = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        // A block of JSON in base64, checked first: base64 ends in "=" padding, which made padded blocks look
        // like key=value settings, so they went into the log whole, keys and all.
        // (Tried as sent too: decoding the address turns base64's "+" into a space.)
        if (seg.length >= 16) (decodeJson(raw) ?: decodeJson(seg))?.let { return "[config: ${maskJson(it, null).toString().take(400)}]" }
        // key=value settings (Torrentio and friends).
        if ('=' in seg && seg.length > 3) {
            val sep = listOf('|', '&', ',', ';').firstOrNull { it in seg } ?: '|'
            return maskPairs(seg, sep)
        }
        // A long run of letters and digits with no words: encrypted settings, or a key on its own.
        if (looksOpaque(seg)) return "[config hidden]"
        return raw
    }

    private fun maskPairs(text: String, sep: Char): String = text.split(sep).joinToString(sep.toString()) { pair ->
        val k = pair.substringBefore('=', "")
        val v = pair.substringAfter('=', "")
        // Not a pair after all (a long block ending in "="): hidden unless it reads as plain words.
        if (k.isEmpty() || v.trimEnd('=').isEmpty()) return@joinToString if (looksOpaque(pair.trimEnd('='))) "[config hidden]" else pair
        val debrid = DEBRIDS[k.lowercase()]
        when {
            debrid != null -> "$k=[$debrid key]"
            SECRET.containsMatchIn(k) -> "$k=[hidden]"
            looksOpaque(v) -> "$k=[hidden]"
            else -> pair
        }
    }

    /** Keys inside decoded settings: named after the debrid when the settings say which one. */
    private fun maskJson(any: Any?, service: String?): Any? = when (any) {
        is JSONObject -> {
            // "c": StremThru's stores ({"c":"pm","t":"<key>"}).
            val here = listOf("debridService", "service", "provider", "debrid", "store", "c", "id", "name")
                .firstNotNullOfOrNull { k -> any.optString(k).lowercase().let { DEBRIDS[it] } } ?: service
            val out = JSONObject()
            any.keys().forEach { k ->
                val v = any.opt(k)
                val debrid = DEBRIDS[k.lowercase()]
                out.put(k, when {
                    v is String && (SECRET.containsMatchIn(k) || debrid != null) && v.isNotBlank() -> "[${debrid ?: here ?: "a"} key]"
                    v is String && looksOpaque(v) -> "[hidden]"
                    // Inside settings for one debrid, a shorter key-like value is that debrid's key too
                    // (Premiumize's are 16 characters, under the 24 needed elsewhere).
                    v is String && here != null && looksOpaque(v, minLength = 10) -> "[$here key]"
                    else -> maskJson(v, debrid ?: here)
                })
            }
            out
        }
        is JSONArray -> JSONArray().apply { for (i in 0 until any.length()) put(maskJson(any.opt(i), service)) }
        is String -> if (looksOpaque(any)) "[hidden]" else any
        else -> any
    }

    private fun decodeJson(seg: String): Any? {
        val bytes = listOf(android.util.Base64.URL_SAFE, android.util.Base64.DEFAULT).firstNotNullOfOrNull { flags ->
            runCatching { android.util.Base64.decode(seg, flags or android.util.Base64.NO_WRAP) }.getOrNull()
        } ?: return null
        val text = runCatching { String(bytes, Charsets.UTF_8).trim() }.getOrNull() ?: return null
        return runCatching {
            when {
                text.startsWith("{") -> JSONObject(text)
                text.startsWith("[") -> JSONArray(text)
                else -> null
            }
        }.getOrNull()
    }

    /** Long and made of letters and digits only (with no spaces or dots): a key, token or encrypted block. */
    private fun looksOpaque(s: String, minLength: Int = 24): Boolean {
        if (s.length < minLength || s.contains(' ') || s.contains('.')) return false
        val alnum = s.count { it.isLetterOrDigit() }
        val digits = s.count { it.isDigit() }
        return alnum >= s.length * 0.85 && digits >= 3
    }
}

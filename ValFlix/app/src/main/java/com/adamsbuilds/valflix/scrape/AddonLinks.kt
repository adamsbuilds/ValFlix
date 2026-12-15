package com.adamsbuilds.valflix.scrape

/**
 * An add-on's link as it goes into Send log: only the site it's on (torrentio.strem.fun,
 * comet.elfhosted.com…), never the rest of the address. Add-ons keep their settings, debrid keys and
 * tokens in the address in many different ways, so none of it is sent, rather than trying to find and
 * hide each kind of key.
 */
object AddonLinks {
    /** The site [url] is on, and nothing else of it. */
    fun forLog(url: String): String = runCatching {
        val rest = url.substringAfter("://")
        rest.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@').ifBlank { null }
    }.getOrNull() ?: "[link hidden]"
}

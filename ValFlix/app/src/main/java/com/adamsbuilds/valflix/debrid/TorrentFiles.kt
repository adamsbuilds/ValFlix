package com.adamsbuilds.valflix.debrid

/**
 * What's inside torrents, by hash, with exact sizes: from whichever debrid said so (a torrent's files are the
 * same on all of them). TorBox and Offcloud tell while searching, Premiumize when asked, and every
 * service once a link is made. The newest 400, while ValFlix is open.
 */
object TorrentFiles {
    private val known = object : LinkedHashMap<String, List<CloudFile>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<CloudFile>>?): Boolean = size > 400
    }

    /** Only when every video's size is given (some lists have none). */
    fun put(hash: String, files: List<CloudFile>) {
        val videos = files.filter { FilePick.isVideo(it.path) }
        if (hash.isBlank() || videos.isEmpty() || videos.any { it.bytes <= 0 }) return
        synchronized(known) { known[hash.lowercase()] = files }
    }

    fun get(hash: String): List<CloudFile>? = synchronized(known) { known[hash.lowercase()] }
}

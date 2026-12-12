package com.adamsbuilds.valflix.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.adamsbuilds.valflix.core.AppLog
import java.io.IOException

/**
 * Reads a YouTube video file a piece at a time, each piece its own request (the way NewPipe's and
 * YouTube's own players do). Asked for the whole file in one go, YouTube's video servers send the
 * first stretch and then stop feeding it, which is the trailer that stalls partway and only carries
 * on after skipping ahead. A piece that fails is tried again from where it got to; if YouTube refuses
 * the link itself, [refresh] gets a fresh one and it carries on from the same spot.
 */
@UnstableApi
class ChunkedDataSource(
    private val upstream: HttpDataSource,
    private val what: String,
    private val pieceBytes: Long = 4L * 1024 * 1024,
    private val refresh: ((String) -> String?)? = null,
) : BaseDataSource(true) {
    private var spec: DataSpec? = null
    private var uri: Uri? = null
    /** Next byte to hand out, as a position in the whole file. */
    private var pos = 0L
    /** Where what was asked for ends (exclusive), or unset for "to the end of the file". */
    private var end = C.LENGTH_UNSET.toLong()
    /** The file's size once a reply says it. */
    private var total = C.LENGTH_UNSET.toLong()
    private var pieceLeft = 0L
    private var pieceOpen = false
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        uri = dataSpec.uri
        pos = dataSpec.position
        transferInitializing(dataSpec)
        openPiece()
        end = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.position + dataSpec.length
            total != C.LENGTH_UNSET.toLong() -> total
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return if (end != C.LENGTH_UNSET.toLong()) end - pos else C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (end != C.LENGTH_UNSET.toLong() && pos >= end) return C.RESULT_END_OF_INPUT
        var tries = 0
        while (true) {
            try {
                if (!pieceOpen || pieceLeft <= 0L) {
                    closePiece()
                    if (total != C.LENGTH_UNSET.toLong() && pos >= total) return C.RESULT_END_OF_INPUT
                    openPiece()
                }
                val n = upstream.read(buffer, offset, minOf(length.toLong(), pieceLeft).toInt())
                if (n == C.RESULT_END_OF_INPUT) {
                    closePiece()
                    // A short last piece when the size was never given: that's the end of the file.
                    if (total == C.LENGTH_UNSET.toLong()) return C.RESULT_END_OF_INPUT
                    if (pos >= total) return C.RESULT_END_OF_INPUT
                    continue
                }
                pos += n
                pieceLeft -= n
                bytesTransferred(n)
                return n
            } catch (e: IOException) {
                closePiece()
                if (++tries > 3) throw e
                retryAfter(e)
            }
        }
    }

    private fun openPiece() {
        var tries = 0
        while (true) {
            try {
                val stop = listOf(end, total).filter { it != C.LENGTH_UNSET.toLong() }.minOrNull()
                val len = if (stop != null) minOf(pieceBytes, stop - pos) else pieceBytes
                val s = spec!!.buildUpon().setUri(uri!!).setPosition(pos).setLength(len).build()
                val got = upstream.open(s)
                pieceOpen = true
                pieceLeft = if (got == C.LENGTH_UNSET.toLong()) len else got
                if (total == C.LENGTH_UNSET.toLong()) {
                    upstream.responseHeaders.entries.firstOrNull { it.key.equals("Content-Range", true) }
                        ?.value?.firstOrNull()?.substringAfter('/')?.toLongOrNull()?.let { total = it }
                }
                return
            } catch (e: IOException) {
                closePiece()
                if (++tries > 3) throw e
                retryAfter(e)
            }
        }
    }

    /** Waits a moment before trying again; when YouTube refused the link, swaps in a fresh one. */
    private fun retryAfter(e: IOException) {
        val code = (e as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            ?: (e.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        val mb = "%.1f".format(java.util.Locale.US, pos / 1_048_576.0)
        val renew = refresh
        if ((code == 403 || code == 410) && renew != null) {
            val fresh = runCatching { renew(uri.toString()) }.getOrNull()
            if (fresh != null) {
                AppLog.w("trailer", "$what: YouTube refused the link at $mb MB (HTTP $code), carrying on with a fresh one")
                uri = Uri.parse(fresh)
                return
            }
        }
        AppLog.w("trailer", "$what: download broke at $mb MB (${code?.let { "HTTP $it" } ?: e.javaClass.simpleName}), trying again")
        Thread.sleep(400)
    }

    private fun closePiece() {
        if (pieceOpen) runCatching { upstream.close() }
        pieceOpen = false
        pieceLeft = 0L
    }

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        closePiece()
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(
        private val upstream: HttpDataSource.Factory,
        private val what: String,
        private val refresh: ((String) -> String?)? = null,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = ChunkedDataSource(upstream.createDataSource(), what, refresh = refresh)
    }
}

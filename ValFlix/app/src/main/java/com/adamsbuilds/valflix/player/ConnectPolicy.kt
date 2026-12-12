package com.adamsbuilds.valflix.player

import androidx.media3.common.C
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy

/**
 * When the video server doesn't answer at all (each try waits 15 s for it), the player gives up
 * after two tries, about 30 s, instead of going on for over a minute. Everything else — a file
 * that's slow or drops partway, a quick refusal — keeps the player's usual retries.
 */
class ConnectPolicy : DefaultLoadErrorHandlingPolicy() {

    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        if (!isConnectTimeout(info.exception)) return super.getRetryDelayMsFor(info)
        return if (info.errorCount >= TRIES) C.TIME_UNSET else 1_000
    }

    companion object {
        const val TRIES = 2

        /** The server never answered the connection (nothing was downloaded). */
        fun isConnectTimeout(e: Throwable?): Boolean = chain(e).any {
            it is java.net.SocketTimeoutException && it.message.orEmpty().startsWith("failed to connect")
        }

        /** Couldn't get a connection to the server at all: no answer, refused, no route, or no such host. */
        fun isConnectFailure(e: Throwable?): Boolean = isConnectTimeout(e) || chain(e).any {
            it is java.net.ConnectException || it is java.net.NoRouteToHostException || it is java.net.UnknownHostException
        }

        private fun chain(e: Throwable?): Sequence<Throwable> = generateSequence(e) { it.cause }.take(8)
    }
}

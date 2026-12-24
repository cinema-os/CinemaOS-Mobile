// Adapted from VyseTV (GPL-3.0, github.com/ayman700-UX/VyseTV @ 26f7b66).
package com.nuvio.app.features.player

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.net.SocketTimeoutException

/** More patience with slow links, and waits as long as a busy server asks. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerLoadErrorPolicy : DefaultLoadErrorHandlingPolicy(6) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val causes = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }
        val http = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        if (http != null) {
            val code = http.responseCode
            if ((code == 429 || code == 503) && loadErrorInfo.errorCount <= 2) {
                busyServerDelayMs(http.headerFields)?.let { return it }
            }
            if (code in intArrayOf(400, 401, 403, 404, 410, 426)) return C.TIME_UNSET
        }
        if (causes.any { it is SocketTimeoutException }) {
            return when (loadErrorInfo.errorCount) {
                1 -> 750L
                2 -> 1_500L
                else -> 3_000L
            }
        }
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}

/** The Retry-After of a busy server in milliseconds, capped at 30 s. Adapted from VyseTV (GPL-3.0). */
internal fun busyServerDelayMs(headers: Map<String, List<String>>): Long? {
    val value = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
        ?.value?.firstOrNull()
    val seconds = value?.trim()?.toLongOrNull() ?: return null
    return if (seconds > 0) minOf(seconds, 30L) * 1_000L else null
}

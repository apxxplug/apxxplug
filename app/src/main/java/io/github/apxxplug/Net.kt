package io.github.apxxplug

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** One HTTP client for the app. Pings fail a dead socket, so reconnecting and the stop-on-loss rules run. */
val http: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .pingInterval(10, TimeUnit.SECONDS)
    .build()

/**
 * Reconnect delays: 1 s doubling to 30 s. Starts over only after a link was up 30 s, so a server that accepts
 * and drops at once keeps backing off.
 */
class Backoff {
    /** Failures since the last stable link. */
    var tries = 0; private set
    private var upAt = 0L

    fun up(now: Long) { upAt = now }

    /** The link failed at [now]: wait this long. */
    fun next(now: Long): Long {
        if (upAt > 0 && now - upAt > 30_000) tries = 0
        upAt = 0
        return (1000L shl tries.coerceAtMost(5)).coerceAtMost(30_000).also { tries++ }
    }

    fun reset() { tries = 0; upAt = 0 }
}

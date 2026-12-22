package com.quarkmedia.player.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

fun shouldPrefetch(
    positionMs: Long,
    durationMs: Long,
    playing: Boolean,
    foreground: Boolean,
    allowAutoNext: Boolean,
    scrubbing: Boolean,
    hasNext: Boolean
): Boolean {
    if (!playing || !foreground || !allowAutoNext || scrubbing || !hasNext) return false
    if (durationMs <= 0L || positionMs < 0L || positionMs >= durationMs) return false
    val remainingMs = durationMs - positionMs
    return remainingMs <= minOf(150_000L, (durationMs * 15L) / 100L)
}

class PrefetchMetrics(
    val requestCount: Int = 0,
    val reuseCount: Int = 0,
    val expiredFallbackCount: Int = 0
) {
    override fun toString() = "PrefetchMetrics(requestCount=$requestCount, reuseCount=$reuseCount, " +
        "expiredFallbackCount=$expiredFallbackCount)"
}

class NextEpisodePrefetcher(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS
) {
    companion object {
        const val DEFAULT_TTL_MS = 180_000L
    }

    private class Cached(
        val accountKeyId: String?,
        val sessionGeneration: Long,
        val fileFid: String,
        val streams: List<Stream>,
        val fetchedAtMs: Long,
        val expiresAtMs: Long
    )

    private var accountId: String? = null
    private var generation: Long? = null
    private val attempted = mutableSetOf<Pair<String, String>>()
    private var target: Pair<String, String>? = null
    private var pending: Job? = null
    private var cached: Cached? = null

    @Volatile
    var metrics = PrefetchMetrics()
        private set

    @Synchronized
    fun maybePrefetch(
        coroutineScope: CoroutineScope,
        sessionAccountId: String?,
        sessionGeneration: Long,
        currentFileFid: String,
        nextEntry: Entry?,
        positionMs: Long,
        durationMs: Long,
        playing: Boolean,
        foreground: Boolean,
        allowAutoNext: Boolean,
        scrubbing: Boolean,
        fetch: suspend (Entry) -> List<Stream>
    ) {
        if (generation == null) resetSession(sessionAccountId, sessionGeneration)
        if (accountId != sessionAccountId || generation != sessionGeneration) return

        if (nextEntry == null) {
            if (target != null) {
                cancelPending()
                cached = null
                target = null
            }
            return
        }
        val key = currentFileFid to nextEntry.fid
        if (target != null && target != key) {
            cancelPending()
            cached = null
            target = null
        }
        if (!coroutineScope.isActive) return
        if (!shouldPrefetch(positionMs, durationMs, playing, foreground, allowAutoNext, scrubbing, hasNext = true)) return
        if (!attempted.add(key)) return

        target = key
        metrics = PrefetchMetrics(metrics.requestCount + 1, metrics.reuseCount, metrics.expiredFallbackCount)
        pending = coroutineScope.launch {
            try {
                val streams = fetch(nextEntry)
                if (streams.isEmpty()) return@launch
                synchronized(this@NextEpisodePrefetcher) {
                    // Identity also fences a reset followed by another request for the same pair.
                    if (!isActive || target !== key || accountId != sessionAccountId ||
                        generation != sessionGeneration) return@launch
                    val fetchedAt = nowMs()
                    cached = Cached(sessionAccountId, sessionGeneration, nextEntry.fid,
                        streams.toList(), fetchedAt, fetchedAt + ttlMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Only an explicit selection may retry this file through the regular playback path.
            }
        }
    }

    @Synchronized
    fun consume(sessionAccountId: String?, sessionGeneration: Long, fileFid: String): List<Stream>? {
        val entry = cached ?: return null
        if (entry.accountKeyId != sessionAccountId || entry.sessionGeneration != sessionGeneration ||
            entry.fileFid != fileFid) return null
        cached = null
        if (nowMs() >= entry.expiresAtMs) {
            metrics = PrefetchMetrics(metrics.requestCount, metrics.reuseCount, metrics.expiredFallbackCount + 1)
            return null
        }
        metrics = PrefetchMetrics(metrics.requestCount, metrics.reuseCount + 1, metrics.expiredFallbackCount)
        return entry.streams
    }

    @Synchronized
    fun resetSession(accountId: String?, sessionGeneration: Long) {
        cancelAndClear()
        this.accountId = accountId
        generation = sessionGeneration
    }

    @Synchronized
    internal fun cancelPending() {
        pending?.cancel()
        pending = null
    }

    @Synchronized
    fun cancelAndClear() {
        cancelPending()
        target = null
        cached = null
        attempted.clear()
        accountId = null
        generation = null
    }
}

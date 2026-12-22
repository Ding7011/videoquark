package com.quarkmedia.player

import androidx.media3.common.PlaybackException
import com.quarkmedia.player.domain.CloudError
import com.quarkmedia.player.domain.Issue
import com.quarkmedia.player.domain.Stream
import com.quarkmedia.player.player.*
import com.quarkmedia.player.player.PlaybackErrorKind.*
import com.quarkmedia.player.player.RecoveryOutcome.Failed
import com.quarkmedia.player.player.RecoveryOutcome.Recovered
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class MediaRecoveryTest {
    private val source = Stream("4k", "https://media.quark.cn/master.m3u8", "Video-Auth=fixture", hls = true)
    private val snapshot = RecoverySnapshot("4k", 123_457L, playWhenReady = false)
    private val streams = listOf(Stream("hd", "https://cdn.quark.cn/hd"), Stream("4k", "https://cdn.quark.cn/4k"))
    private val controller = MediaRecoveryController()

    @Test fun credentialsRequireTrustedSourceAndTarget() {
        val target = "https://quark.cn/segment".toHttpUrl()
        assertEquals(source.credential, mediaCredential(source, target))
        assertNull(mediaCredential(Stream("hd", "https://[", source.credential), target))
        assertNull(mediaCredential(Stream("hd", source.uri, "Video-Auth=fixture; session=private"), target))
        for (url in listOf(
            "http://cdn.quark.cn/", "https://cdn.quark.cn:8443/",
            "https://user@quark.cn/", "https://:pass@cdn.quark.cn/",
            "https://quark.cn.example.org/", "https://badquark.cn/", "https://cdn.example.org/"
        )) {
            assertNull(mediaCredential(source, url.toHttpUrl()))
            assertNull(mediaCredential(Stream("hd", url, source.credential), target))
        }
    }

    private fun request(url: String) = Request.Builder().url(url)
        .header("Cookie", "session=external")
        .header("Authorization", "Bearer external")
        .header("Referer", "https://pan.quark.cn/")
        .header("Range", "bytes=1024-")
        .build()

    private fun reply(request: Request, location: String? = null) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1)
        .code(if (location == null) 200 else 302).message("fixture")
        .apply { if (location != null) header("Location", location) }
        .body("".toResponseBody()).build()

    @Test fun blocksCleartextBeforeTransportAndRejectsBadRedirects() {
        val client = mediaClientBuilder(source).addInterceptor { error("Unexpected transport") }.build()
        assertEquals(10_000, client.connectTimeoutMillis)
        assertEquals(20_000, client.readTimeoutMillis)
        assertFalse(client.followSslRedirects)
        assertThrows(UntrustedMediaOriginException::class.java) {
            client.newCall(request("http://media.quark.cn/master.m3u8")).execute().close()
        }
        for (location in listOf("http://cdn.quark.cn/part", "https://[", "https://user@quark.cn/", "file:///local", "")) {
            val offline = mediaClientBuilder(source).addInterceptor { reply(it.request(), location) }.build()
            assertThrows(UntrustedMediaOriginException::class.java) {
                offline.newCall(request(source.uri)).execute().close()
            }
        }
    }

    @Test fun redirectRechecksEachHopAndStripsInheritedSecrets() {
        val client = mediaClient(source)
        val seen = mutableListOf<Request>()
        // Model OkHttp's follow-up inside the application guard. Run the real network guard
        // before the offline transport on each hop, including the inherited Cookie.
        val offline = client.newBuilder()
            .addInterceptor { chain ->
                val first = chain.proceed(chain.request())
                val target = first.request.url.resolve(first.header("Location")!!)!!
                first.close()
                val next = first.request.newBuilder().url(target)
                    .header("Authorization", "Bearer inherited").header("Referer", source.uri).build()
                chain.proceed(next).newBuilder().priorResponse(first.newBuilder().body(null).build()).build()
            }
            .addInterceptor(client.networkInterceptors.single())
            .addInterceptor {
                val hop = it.request()
                seen += hop
                reply(hop, if (seen.size == 1) "//cdn.example.org/segment.ts" else null)
            }
            .build()
        offline.newCall(request(source.uri)).execute().close()
        assertEquals(2, seen.size)
        assertEquals(listOf(source.credential), seen.first().headers("Cookie"))
        assertEquals("cdn.example.org", seen.last().url.host)
        assertNull(seen.last().header("Cookie"))
        for (hop in seen) {
            assertNull(hop.header("Authorization"))
            assertNull(hop.header("Referer"))
            assertEquals("bytes=1024-", hop.header("Range"))
        }
    }

    @Test fun directPlaylistAndSegmentRequestsDoNotTrustCallerHeaders() {
        val offline = mediaClientBuilder(source).addInterceptor {
            val hop = it.request()
            assertNull(hop.header("Authorization"))
            assertNull(hop.header("Referer"))
            val expected = if (hop.url.host == "cdn.quark.cn") source.credential else null
            assertEquals(expected, hop.header("Cookie"))
            reply(hop)
        }.build()
        for (url in listOf("https://cdn.quark.cn/child.m3u8", "https://other.example/segment.ts")) {
            offline.newCall(request(url)).execute().close()
        }
    }

    @Test fun tenSegmentFailuresAwaitOneRefreshAndKeepPausedPosition() = runTest {
        val operation = PlaybackOperationToken()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val refresher = MediaStreamRefresher {
            calls++
            release.await()
            streams
        }
        val waiting = List(10) {
            async(start = CoroutineStart.UNDISPATCHED) {
                controller.recover(operation, MEDIA_EXPIRED, snapshot, refresher)
            }
        }
        assertTrue(waiting.none { it.isCompleted })
        release.complete(Unit)
        val results = waiting.awaitAll()
        assertEquals(1, calls)
        assertEquals(Recovered(streams, 1, 123_457L, false), results.first())
        results.forEach { assertSame(results.first(), it) }
        assertTrue(operation.isAutoRefreshUsed)
    }

    @Test fun rebuildingAndSwitchingQualityKeepBudgetUntilNewOperation() = runTest {
        val operation = PlaybackOperationToken()
        var calls = 0
        val refresher = MediaStreamRefresher { calls++; streams }
        assertTrue(controller.recover(operation, MEDIA_EXPIRED, snapshot, refresher) is Recovered)
        val switched = RecoverySnapshot("hd", 456_789L, true)
        val rebuilt = MediaRecoveryController()
        assertEquals(Failed(MEDIA_EXPIRED, true, switched.positionMs),
            rebuilt.recover(operation, MEDIA_EXPIRED, switched, refresher))
        assertEquals(1, calls)
        assertFalse(operation.tryConsumeAutoRefresh())

        val retry = PlaybackOperationToken()
        assertNotEquals(operation.id, retry.id)
        assertEquals(Recovered(streams, 0, switched.positionMs, true),
            rebuilt.recover(retry, MEDIA_EXPIRED, switched, refresher))
        assertEquals(2, calls)
    }

    @Test fun cdnAuthResponsesOnlySignalMediaExpiry() = runTest {
        for (status in listOf(401, 403, 410)) {
            val kind = playbackErrorKind(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, status)
            assertEquals(MEDIA_EXPIRED, kind)
            val result = controller.recover(PlaybackOperationToken(), kind, RecoverySnapshot("missing", -1, true)) {
                streams
            }
            assertEquals(Recovered(streams, 0, 0L, true), result)
        }
        assertEquals(NETWORK, playbackErrorKind(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 500))
    }

    @Test fun onlyMainApiSessionFailureConfirmsAccountExpiry() = runTest {
        for ((issue, expected) in listOf(
            Issue.SESSION to ACCOUNT_SESSION_EXPIRED, Issue.FORBIDDEN to MEDIA_FORBIDDEN,
            Issue.NETWORK to NETWORK, Issue.TIMEOUT to NETWORK, Issue.BUSY to NETWORK,
            Issue.VIDEO to MEDIA_EXPIRED
        )) {
            val operation = PlaybackOperationToken()
            val result = controller.recover(operation, MEDIA_EXPIRED, snapshot) { throw CloudError(issue) }
            assertEquals(Failed(expected, expected != NETWORK, snapshot.positionMs), result)
            if (expected != NETWORK) {
                assertEquals(Failed(MEDIA_EXPIRED, true, snapshot.positionMs),
                    controller.recover(operation, MEDIA_EXPIRED, snapshot) { throw AssertionError("Repeated refresh") })
            }
        }
    }

    @Test fun emptyAndUnexpectedResponsesExhaustBudget() = runTest {
        for (refresher in listOf(MediaStreamRefresher { emptyList() }, MediaStreamRefresher { throw IOException() })) {
            val operation = PlaybackOperationToken()
            assertEquals(Failed(MEDIA_EXPIRED, true, snapshot.positionMs),
                controller.recover(operation, MEDIA_EXPIRED, snapshot, refresher))
            assertTrue(operation.isAutoRefreshUsed)
        }
    }

    @Test fun otherErrorsKeepPositionAndSkipRefresh() = runTest {
        val operation = PlaybackOperationToken()
        for ((code, kind) in listOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT to NETWORK,
            PlaybackException.ERROR_CODE_DECODING_FAILED to DECODER,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED to DECODER,
            PlaybackException.ERROR_CODE_UNSPECIFIED to UNKNOWN
        )) {
            assertEquals(kind, playbackErrorKind(code))
            assertEquals(Failed(kind, false, snapshot.positionMs),
                controller.recover(operation, kind, snapshot) { error("Unexpected refresh") })
        }
        assertFalse(operation.isAutoRefreshUsed)
    }

    @Test fun backgroundPauseResumesOnceAndOnlyIfPlaying() {
        val gate = PlaybackLifecycleGate()
        assertFalse(gate.onForeground())
        gate.onStart(true)
        assertTrue(gate.onBackground())
        assertFalse(gate.onBackground())
        assertTrue(gate.pausedByBackground)
        assertFalse(gate.playingWhenReady)
        assertTrue(gate.onForeground())
        assertFalse(gate.onForeground())
        assertTrue(gate.playingWhenReady)
        assertFalse(gate.pausedByBackground)
        gate.onUserPause()
        assertFalse(gate.onBackground())
        assertFalse(gate.onForeground())
    }

    @Test fun pauseHeadphoneRemovalFocusLossAndEndCancelPendingResume() {
        for (event in listOf(
            PlaybackLifecycleGate::onUserPause, PlaybackLifecycleGate::onAudioBecomingNoisy,
            PlaybackLifecycleGate::onAudioFocusLost, PlaybackLifecycleGate::onEnded
        )) {
            val gate = PlaybackLifecycleGate()
            gate.onForeground()
            gate.onStart(true)
            assertTrue(gate.onBackground())
            event(gate)
            assertFalse(gate.pausedByBackground)
            assertFalse(gate.playingWhenReady)
            assertFalse(gate.onForeground())
            gate.onStart(true)
            event(gate)
            assertFalse(gate.onBackground())
            assertFalse(gate.onForeground())
        }
    }

    @Test fun backgroundPreparationHonorsPlayIntentAndNeverRestartsEndedMedia() {
        val gate = PlaybackLifecycleGate()
        gate.onStart(true)
        assertFalse(gate.playingWhenReady)
        assertTrue(gate.onForeground())
        gate.onEnded()
        assertTrue(gate.ended)
        assertFalse(gate.onBackground())
        assertFalse(gate.onForeground())
        gate.onBackground()
        gate.onStart(false)
        assertFalse(gate.ended)
        assertFalse(gate.onForeground())
    }
}

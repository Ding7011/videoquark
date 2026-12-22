package com.quarkmedia.player

import com.quarkmedia.player.data.*
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.player.mediaCredential
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    private val challenge = LoginChallenge("https://test.invalid/", "fixture")
    private class FakeDrive : Drive {
        var polls = 0
        var rootRead = false
        var failId = false
        var networkErrors = 0
        var expires = false
        override suspend fun begin() = error("not used")
        override suspend fun poll(code: LoginChallenge): Scan {
            if (expires) return Scan.Expired
            if (networkErrors-- > 0) throw CloudError(Issue.NETWORK)
            return if (++polls == 1) Scan.Waiting else Scan.Confirmed("fixture")
        }
        override suspend fun authorize(confirmed: Scan.Confirmed): AccountKey {
            if (failId) throw CloudError(Issue.IDENTITY)
            return AccountKey("a")
        }
        override suspend fun list(folder: String, page: Int): Page {
            check(folder == "0" && page == 1)
            rootRead = true
            return Page(emptyList(), false)
        }
        override suspend fun streams(entry: Entry) = error("unexpected media request")
        override fun close() {}
    }

    @Test fun accountAndRootMustBothSucceed() = runTest {
        val drive = FakeDrive()
        val steps = mutableListOf<SignInStep>()
        val result = SignIn(drive).complete(challenge) { steps.add(it) }
        assertEquals(SignInStep.entries.toList(), steps)
        assertTrue(result.root.items.isEmpty() && drive.rootRead)
        assertEquals(2, drive.polls)
    }

    @Test fun noRootOnMissingId() = runTest {
        val drive = FakeDrive().apply { failId = true }
        val ex = runCatching { SignIn(drive).complete(challenge) {} }.exceptionOrNull()
        assertEquals(Issue.IDENTITY, (ex as CloudError).issue)
        assertFalse(drive.rootRead)
    }

    @Test fun expiredAndDisconnectedAreDistinct() = runTest {
        for (issue in listOf(Issue.NETWORK, Issue.EXPIRED)) {
            val drive = FakeDrive().apply { expires = issue == Issue.EXPIRED; networkErrors = 9 }
            val ex = runCatching { SignIn(drive).complete(challenge) {} }.exceptionOrNull()
            assertEquals(issue, (ex as CloudError).issue)
            assertFalse(drive.rootRead)
        }
    }

    @Test fun refreshCancelsOldPolling() = runTest {
        val drive = FakeDrive()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { SignIn(drive).complete(challenge) {} }
        job.cancelAndJoin()
        assertFalse(drive.rootRead)
        assertEquals(0, drive.polls)
    }

    @Test fun stableIdentityIgnoresAvatarAndSession() {
        fun key(data: String) = Responses.identity(JSONObject("""{"data":$data}"""))
        val first = key("""{"uid":"25","nickname":"a"}""")
        assertTrue(first.sameAs(key("""{"uid":25,"nickname":"b"}""")))
        assertFalse(first.sameAs(key("""{"uid":34,"nickname":"a"}""")))
        for (input in listOf("""{"nickname":"25"}""", """{"uid":"0"}""", """{"uid":null}""")) {
            assertThrows(CloudError::class.java) { key(input) }
        }
    }

    @Test fun scanStatesAndTicketShapes() {
        assertEquals(Scan.Expired, Responses.scan(JSONObject("""{"status":50004002}""")))
        assertEquals(Scan.Waiting, Responses.scan(JSONObject("""{"status":0}""")))
        for (data in listOf("""{"service_ticket":"ok"}""", """{"members":{"service_ticket":"ok"}}""")) {
            assertTrue(Responses.scan(JSONObject("""{"status":2000000,"data":$data}""")) is Scan.Confirmed)
        }
        assertThrows(CloudError::class.java) { Responses.scan(JSONObject("""{"status":2000000}""")) }
    }

    @Test fun pageFiltersWithoutTriggeringMediaQueries() {
        val page = Responses.page(JSONObject("""{"data":{"list":[
            {"fid":"a","file_type":0,"file_name":"电视剧"},
            {"fid":"b","file_type":1,"file_name":"movie.MKV"},
            {"fid":"c","file_type":1,"file_name":"movie.srt"},
            {"fid":"d","file_type":1,"file_name":"poster.jpg","obj_category":"video"},
            {"fid":"e","file_type":1,"file_name":"notes.nfo"},
            {"fid":"b","file_type":1,"file_name":"movie.MKV"}
        ]}}"""), 1, 6)
        assertEquals(listOf("a","b"), page.items.map { it.fid })
        assertTrue(page.items.first().folder && page.more)
        assertThrows(CloudError::class.java) { mergePages(page.items, page) }
        val joined = mergePages(page.items, Page(listOf(page.items[1], Entry("f","x.mp4",false)),false))
        assertEquals(3, joined.items.size)
    }

    @Test fun badResponseIsNotAnEmptyDirectory() {
        assertThrows(CloudError::class.java) { Responses.page(JSONObject(), 1, 50) }
        assertEquals(Issue.SESSION, assertThrows(CloudError::class.java) {
            Responses.checkStatus(200, JSONObject("""{"status":401}"""))
        }.issue)
        assertEquals(Issue.FORBIDDEN, assertThrows(CloudError::class.java) { Responses.checkStatus(403) }.issue)
    }

    @Test fun qualitiesAndHls() {
        val streams = Responses.streams(JSONObject("""{"data":{"video_list":[
            {"resolution":"high","video_info":{"url":"https://cdn.quark.cn/file.mp4"}},
            {"resolution":"4k","video_info":{"url":"https://cdn.quark.cn/v.m3u8?one=1"}},
            {"resolution":"high","video_info":{"url":"https://cdn.quark.cn/b"}},
            {"resolution":"2k","video_info":{"url":"http://cdn.quark.cn/c"}}
        ]}}"""), "")
        assertEquals(listOf("4k", "high"), streams.map { it.quality })
        assertTrue(streams.first().hls)
        assertFalse(streams.last().hls)
    }

    @Test fun sessionJarHonorsDomainPathExpiryAndTeardown() {
        val jar = SessionCookies()
        val pan = "https://pan.quark.cn/account/info".toHttpUrl()
        val drive = "https://drive-pc.quark.cn/1/clouddrive/file/sort".toHttpUrl()
        val valid = "session=demo; Domain=quark.cn; Path=/; Secure"
        jar.saveFromResponse(pan, listOf(valid, "Video-Auth=demo; Domain=quark.cn; Path=/", "private=ok")
            .map { Cookie.parse(pan, it)!! })
        assertEquals(listOf("session"), jar.loadForRequest(drive).map { it.name })
        assertTrue(jar.loadForRequest("https://media.quark.cn/".toHttpUrl()).isEmpty())
        jar.saveFromResponse(pan, listOf(Cookie.parse(pan, "$valid; Max-Age=0")!!))
        assertTrue(jar.loadForRequest(drive).isEmpty())
        jar.clear()
        jar.saveFromResponse(pan, listOf(Cookie.parse(pan, valid)!!))
        assertTrue(jar.loadForRequest(pan).isEmpty())
    }

    @Test fun mediaDoesNotForwardAuthToUnknownDestinations() {
        val video = Stream("4k","https://cdn.quark.cn/file","Video-Auth=fixture")
        assertNotNull(mediaCredential(video, "https://cdn.quark.cn/part".toHttpUrl()))
        for (url in listOf("https://quark.cn.example.org/", "https://badquark.cn/", "http://cdn.quark.cn/")) {
            assertNull(mediaCredential(video,url.toHttpUrl()))
        }
    }
}

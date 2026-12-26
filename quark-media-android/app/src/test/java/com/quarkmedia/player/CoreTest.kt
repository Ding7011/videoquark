package com.quarkmedia.player

import com.quarkmedia.player.data.*
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.player.mediaCredential
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CoreTest {
    private val challenge = LoginChallenge("https://test.invalid/", "fixture")
    private class FakeDrive(private val authorizationFailure: Exception? = null) : Drive {
        val root = Page(emptyList(), false)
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
            authorizationFailure?.let { throw it }
            if (failId) throw CloudError(Issue.IDENTITY)
            return AccountKey("a")
        }
        override suspend fun list(folder: String, page: Int): Page {
            check(folder == "0" && page == 1)
            rootRead = true
            return root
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

    @Test fun guestSignInReadsRootWithOrWithoutIdentity() = runTest {
        for (missing in listOf(false, true)) {
            val drive = FakeDrive().apply { failId = missing }
            val steps = mutableListOf<SignInStep>()
            val result = SignIn(drive).completeOrGuest(challenge) { steps.add(it) }
            assertEquals(SignInStep.entries.toList(), steps)
            assertTrue(drive.rootRead)
            assertSame(drive.root, result.root)
            assertEquals(!missing, result.persistent)
            if (missing) assertNull(result.account) else assertEquals("a", result.account?.storageId())
        }
    }

    @Test fun guestSignInPropagatesOtherAuthorizationFailures() = runTest {
        val errors = Issue.entries.filter { it != Issue.IDENTITY }.map { CloudError(it) }
        for (failure in errors + CancellationException("cancelled")) {
            val drive = FakeDrive(failure)
            val ex = runCatching { SignIn(drive).completeOrGuest(challenge) {} }.exceptionOrNull()
            assertSame(failure, ex)
            assertFalse(drive.rootRead)
        }
    }

    @Test fun guestSignInDoesNotIgnoreIdentityErrorsWhilePolling() = runTest {
        val fake = FakeDrive()
        val failure = CloudError(Issue.IDENTITY)
        val drive = object : Drive by fake {
            override suspend fun poll(code: LoginChallenge): Scan = throw failure
        }
        val ex = runCatching { SignIn(drive).completeOrGuest(challenge) {} }.exceptionOrNull()
        assertSame(failure, ex)
        assertFalse(fake.rootRead)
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

    @Test fun storageIdIsStableAndExcludedFromToString() {
        val id = "uid:123456"
        val key = AccountKey(id)
        assertEquals(id, key.storageId())
        assertEquals(key.storageId(), AccountKey(id).storageId())
        assertFalse(key.toString().contains(id))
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

    @Test fun stableIdentityUsesFieldPriorityAcrossProfiles() {
        val keys = listOf("uid", "puid", "user_id", "userId", "member_id", "memberId",
            "account_id", "accountId", "uc_id", "ucId", "open_id", "openId", "id")
        val data = JSONObject()
        for (key in keys.asReversed()) {
            val numeric = Responses.identity(JSONObject().put("data", data.put(key, 42)))
            assertEquals("$key:42", numeric.storageId())
            assertTrue(numeric.sameAs(Responses.identity(JSONObject("""{"data":{"$key":"42"}}"""))))
        }
        for (profile in listOf("user", "user_info", "userInfo", "account", "members", "member_info", "memberInfo")) {
            val json = JSONObject("""{"data":{"puid":0,"id":55,"$profile":{"puid":"42"}}}""")
            assertEquals("puid:42", Responses.identity(json).storageId())
        }
    }

    @Test fun identityRejectsDisplayFieldsCredentialsAndPlaceholders() {
        val display = JSONObject("""{"nickname":"name","avatar":"photo","avatarUri":"https://test.invalid/",
            "mobilekps":"private","token":"secret","service_ticket":"ticket"}""")
        for (value in listOf(0, -1, "0", " -1 ", "", "  ", "null", JSONObject.NULL)) {
            val json = JSONObject().put("data", display.put("id", value))
            assertEquals(Issue.IDENTITY, assertThrows(CloudError::class.java) { Responses.identity(json) }.issue)
        }
        assertEquals(Issue.IDENTITY, assertThrows(CloudError::class.java) {
            Responses.identity(JSONObject("""{"uid":42}"""))
        }.issue)
    }

    @Test fun keySummaryIncludesOnlySafeDirectKeys() {
        val json = JSONObject("""{"status":200,"code":0,"bad.key":"secret","data":{
            "nickname":"private","avatarUri":"https://test.invalid/","config":{"uid":456},
            "bad/key":"secret","非法":"secret","":"secret"}}""")
        json.put("x".repeat(33), "secret")
        assertEquals("top=[code,data,status] data=[avatarUri,config,nickname]", Responses.keySummary(json))
        assertEquals("top=[data] data=array", Responses.keySummary(JSONObject("""{"data":[{"uid":456}]}""")))
        assertEquals("top=[user-id_1] data=missing", Responses.keySummary(JSONObject("""{"user-id_1":456}""")))
    }

    @Test fun keySummaryLimitsEachLevelAfterSorting() {
        val data = JSONObject()
        val json = JSONObject().put("data", data)
        for (c in 'z' downTo 'm') {
            json.put(c.toString(), "secret")
            data.put(c.toString(), "secret")
        }
        assertEquals("top=[data,m,n,o,p,q,r,s,t,u,v,w] data=[m,n,o,p,q,r,s,t,u,v,w,x]", Responses.keySummary(json))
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

    @Test fun pageReadsUpdateTimesAndOriginalIdsInOrder() {
        val page = Responses.page(JSONObject("""{"data":{"list":[
            {"fid":"a","file_name":"a.mp4","updated_at":1700000000000,"l_updated_at":1},
            {"fid":"b","file_name":"b.srt"},
            {"fid":"c","file_name":"c.mp4","updated_at":"123"},
            {"fid":"d","file_name":"d.mp4","updated_at":0,"l_updated_at":"456"},
            {"fid":"e","file_name":"e.mp4","l_updated_at":789},
            {"fid":"f","file_name":"f.mp4","updated_at":-1,"l_updated_at":"bad"},
            {"fid":"g","file_name":"g.mp4","updated_at":"bad","l_updated_at":42},
            {"fid":"b","file_name":"b.srt"},{"fid":"h"},{"fid":" "},{"fid":null}
        ]}}"""), 1, 50)
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g", "h"), page.rawFids)
        assertEquals(listOf(1700000000000L, 123L, 456L, 789L, 0L, 42L), page.items.map { it.updatedAt })
    }

    @Test fun filteredMiddlePageAdvancesUntilRawIdsRepeat() {
        val old = listOf(Entry("a", "a.mp4", false))
        val seen = setOf("a")
        val middle = Responses.page(JSONObject("""{"data":{"list":[
            {"fid":"b","file_name":"b.srt"},{"fid":"c","file_name":"c.jpg"}
        ]}}"""), 2, 2)
        assertTrue(middle.items.isEmpty())
        assertEquals(listOf("b", "c"), middle.rawFids)
        val merged = mergePages(old, seen, middle)
        assertEquals(old, merged.items)
        assertTrue(merged.more)
        assertEquals(setOf("a", "b", "c"), merged.seenRawFids)
        assertEquals(Issue.REPEAT, assertThrows(CloudError::class.java) {
            mergePages(merged.items, merged.seenRawFids, middle)
        }.issue)

        val video = Entry("d", "d.mp4", false)
        val last = mergePages(merged.items, merged.seenRawFids, Page(old + video + video, false))
        assertEquals(old + video, last.items)
        assertEquals(setOf("a", "b", "c", "d"), last.seenRawFids)
        assertFalse(last.more)
    }

    @Test fun noPlayableStreamCodeRespectsHttpAndStatusErrors() {
        val empty = JSONObject("""{"code":21005}""")
        assertEquals(Issue.EMPTY, assertThrows(CloudError::class.java) { Responses.checkStatus(200, empty) }.issue)
        assertEquals(Issue.EMPTY, assertThrows(CloudError::class.java) {
            Responses.checkStatus(200, JSONObject("""{"status":400,"code":21005}"""))
        }.issue)
        assertEquals(Issue.EMPTY, assertThrows(CloudError::class.java) {
            Responses.checkStatus(400, JSONObject("""{"status":400,"code":21005}"""))
        }.issue)
        assertEquals(Issue.EMPTY, assertThrows(CloudError::class.java) {
            Responses.checkStatus(400, JSONObject("""{"status":400,"code":31001}"""), allowEmptyOnBadRequest = true)
        }.issue)
        assertEquals(Issue.UNSUPPORTED, assertThrows(CloudError::class.java) {
            Responses.checkStatus(400, JSONObject("""{"status":400,"code":31001}"""), allowEmptyOnBadRequest = false)
        }.issue)
        assertEquals(Issue.FORBIDDEN, assertThrows(CloudError::class.java) { Responses.checkStatus(403, empty) }.issue)
        assertEquals(Issue.SESSION, assertThrows(CloudError::class.java) {
            Responses.checkStatus(200, JSONObject("""{"status":401,"code":21005}"""))
        }.issue)
    }

    @Test fun streamsBadRequestMapsToEmptyWhileListRemainsUnsupported() = runTest {
        val drive = QuarkDrive { jar ->
            offlineClient(jar) { request ->
                val url = request.url.toString()
                when (request.url.encodedPath.substringAfterLast('/')) {
                    "play" -> response(url, code = 400, json = """{"status":400,"code":31001}""")
                    "sort" -> response(url, code = 400, json = """{"status":400,"code":31001}""")
                    else -> throw IOException("Unexpected request")
                }
            }
        }
        try {
            val streamErr = runCatching { drive.streams(Entry("f1", "broken.mp4", false)) }.exceptionOrNull()
            assertEquals(Issue.EMPTY, (streamErr as CloudError).issue)
            val listErr = runCatching { drive.list("0", 1) }.exceptionOrNull()
            assertEquals(Issue.UNSUPPORTED, (listErr as CloudError).issue)
        } finally {
            drive.close()
        }
    }

    @Test fun retryAfterIsBoundedAndOnlyRateLimitsCarryACooldown() {
        for ((header, ms) in listOf(null to 2_000L, "-1" to 2_000L, "1.2" to 2_000L,
            "0" to 1_000L, " 7 " to 7_000L, "61" to 60_000L, "9".repeat(30) to 60_000L)) {
            val error = assertThrows(CloudError::class.java) {
                Responses.checkStatus(429, retryAfterHeader = header)
            }
            assertEquals(Issue.RATE_LIMITED, error.issue)
            assertEquals(ms, error.retryAfterMs)
        }
        for (key in listOf("status", "code")) {
            val error = assertThrows(CloudError::class.java) {
                Responses.checkStatus(200, JSONObject().put(key, 429), retryAfterHeader = "3")
            }
            assertEquals(Issue.RATE_LIMITED, error.issue)
            assertEquals(3_000L, error.retryAfterMs)
        }
        val busy = assertThrows(CloudError::class.java) { Responses.checkStatus(503, retryAfterHeader = "4") }
        assertEquals(Issue.BUSY, busy.issue)
        assertNull(busy.retryAfterMs)
    }

    @Test fun driveForwardsRetryAfterForHttpAndBodyLimits() = runTest {
        for (status in listOf(429, 200)) {
            val drive = QuarkDrive { jar ->
                offlineClient(jar) { request ->
                    response(request.url.toString(), code = status, json = """{"code":429}""")
                        .newBuilder().header("Retry-After", "5").build()
                }
            }
            try {
                val error = runCatching { drive.list("0", 1) }.exceptionOrNull() as CloudError
                assertEquals(Issue.RATE_LIMITED, error.issue)
                assertEquals(5_000L, error.retryAfterMs)
            } finally {
                drive.close()
            }
        }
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

    private fun response(
        url: String,
        vararg cookies: String,
        prior: Response? = null,
        location: String? = null,
        code: Int = if (location == null) 200 else 302,
        json: String? = null
    ): Response = Response.Builder()
        .request(Request.Builder().url(url).build())
        .protocol(Protocol.HTTP_1_1).code(code).message("fixture")
        .priorResponse(prior)
        .apply {
            cookies.forEach { addHeader("Set-Cookie", it) }
            if (location != null) header("Location", location)
            if (json != null) body(json.toResponseBody())
        }.build()

    private fun offlineClient(jar: SessionCookies = SessionCookies(), reply: (Request) -> Response) =
        driveClient(jar).newBuilder().addInterceptor { reply(it.request()) }.build()

    private val confirmed = Scan.Confirmed("ticket-secret")
    private val infoSchema = "info: top=[data,status] data=[nickname]"

    private fun authorizationDrive(withSession: Boolean = true, member: (String) -> Response) = QuarkDrive { jar ->
        offlineClient(jar) { request ->
            val url = request.url.toString()
            if (request.method != "GET") throw IOException("Unexpected method")
            when (url) {
                "https://pan.quark.cn/account/info?st=ticket-secret&lw=scan" -> {
                    if (withSession) {
                        val cookie = Cookie.parse(request.url, "session=cookie-secret; Domain=quark.cn; Path=/; Secure")!!
                        jar.saveFromResponse(request.url, listOf(cookie))
                    }
                    response(url, json = """{"status":200,"data":{"nickname":"name-secret"}}""")
                }
                "https://drive-pc.quark.cn/1/clouddrive/member?pr=ucpro&fr=pc&fetch_subscribe=true&fetch_identity=true" ->
                    member(url)
                else -> throw IOException("Unexpected request")
            }
        }
    }

    @Test fun authorizeFallsBackToMemberOnceWithSession() = runTest {
        val drive = authorizationDrive { url ->
            response(url, json = """{"data":{"member_info":{"uc_id":"user-secret"}}}""")
        }
        try {
            assertEquals("uc_id:user-secret", drive.authorize(confirmed).storageId())
            assertEquals(listOf("authorize", "authorize"), drive.diagnostics().map { it.stage })
            assertEquals("$infoSchema; member: top=[data] data=[member_info]", drive.lastIdentitySchema())
        } finally {
            drive.close()
        }
        assertEquals("", drive.lastIdentitySchema())
    }

    @Test fun authorizeUsesMemberUhx6AndCreatedAtCompositeIdentity() = runTest {
        val drive = authorizationDrive { url ->
            response(url, json = """{"data":{"uhx6":"a1b2c3","created_at":1700000000000,"nickname":"ignored"}}""")
        }
        try {
            val first = drive.authorize(confirmed)
            assertEquals("member:a1b2c3:1700000000000", first.storageId())
            assertTrue(first.sameAs(Responses.identity(JSONObject("""{"data":{"uhx6":"a1b2c3","created_at":"1700000000000"}}"""))))
            assertThrows(CloudError::class.java) { Responses.identity(JSONObject("""{"data":{"uhx6":"a1b2c3"}}""")) }
            assertThrows(CloudError::class.java) { Responses.identity(JSONObject("""{"data":{"created_at":1700000000000}}""")) }
        } finally {
            drive.close()
        }
    }

    @Test fun authorizeSkipsMemberWhenSessionIsUnconfirmed() = runTest {
        val drive = authorizationDrive(withSession = false) { throw IOException("Unexpected member request") }
        try {
            val error = runCatching { drive.authorize(confirmed) }.exceptionOrNull()
            assertEquals(Issue.UNCONFIRMED, (error as CloudError).issue)
            assertEquals(listOf(200), drive.diagnostics().map { it.statusCode })
            assertEquals(infoSchema, drive.lastIdentitySchema())
        } finally {
            drive.close()
        }
    }

    @Test fun authorizeKeepsSessionAndBothSchemasWhenMemberHasNoId() = runTest {
        val drive = authorizationDrive { url ->
            response(url, json = """{"data":{"avatarUri":"https://test.invalid/","mobilekps":"private"}}""")
        }
        try {
            val error = runCatching { drive.authorize(confirmed) }.exceptionOrNull()
            assertEquals(Issue.IDENTITY, (error as CloudError).issue)
            assertTrue(drive.restoreSession())
            assertEquals(listOf(200, 200), drive.diagnostics().map { it.statusCode })
            assertEquals("$infoSchema; member: top=[data] data=[avatarUri,mobilekps]", drive.lastIdentitySchema())
        } finally {
            drive.clearSession()
        }
        assertEquals("", drive.lastIdentitySchema())
    }

    @Test fun memberFailuresKeepInfoSchemaAndDistinguishExpiredSessions() = runTest {
        for (code in listOf(404, 500, 403, null, 401)) {
            val drive = authorizationDrive { url ->
                if (code == null) throw IOException("network-secret")
                response(url, code = code, json = """{"message":"error-secret"}""")
            }
            try {
                val error = runCatching { drive.authorize(confirmed) }.exceptionOrNull()
                assertEquals(if (code == 401) Issue.SESSION else Issue.IDENTITY, (error as CloudError).issue)
                assertEquals(listOf(200, code), drive.diagnostics().map { it.statusCode })
                assertEquals(infoSchema, drive.lastIdentitySchema())
                if (code != 401) assertTrue(drive.restoreSession())
            } finally {
                drive.close()
            }
        }
    }

    @Test fun untrustedRequestsAndRedirectsAreRejectedOffline() = runTest {
        val trusted = "https://pan.quark.cn/account/info"
        for (url in listOf("http://pan.quark.cn/account/info", "https://pan.quark.cn.example.org/")) {
            val client = offlineClient { response(it.url.toString(), location = url, json = "{}") }
            for (start in listOf(url, trusted)) {
                val error = runCatching { client.fetch(Request.Builder().url(start).build()) }.exceptionOrNull()
                assertEquals(Issue.UNTRUSTED, (error as CloudError).issue)
            }
            client.releaseAsync()
        }
    }

    @Test fun wrappedUntrustedErrorsKeepTheirIssueInBothCallbacks() = runTest {
        val request = Request.Builder().url("https://pan.quark.cn/").build()
        val failure = IOException("fixture", UntrustedOriginException("blocked"))
        val failed = offlineClient { throw failure }
        val received = offlineClient { response(it.url.toString(), json = "{}") }
        val connection = runCatching { failed.fetch(request) }.exceptionOrNull()
        val reading = runCatching { received.fetch(request) { _, _, _ -> throw failure } }.exceptionOrNull()
        assertEquals(Issue.UNTRUSTED, (connection as CloudError).issue)
        assertEquals(Issue.UNTRUSTED, (reading as CloudError).issue)
        failed.releaseAsync()
        received.releaseAsync()
    }

    @Test fun mediaCookiesFollowRedirectOrderAndFinalHostAndPath() {
        val url = "https://drive-pc.quark.cn/1/clouddrive/file/play"
        val first = response("https://pan.quark.cn/start",
            "__puus=old; Domain=quark.cn; Path=/",
            "Video-Auth=wrong-host; Path=/1/clouddrive/file",
            "__puus=wrong-path; Domain=quark.cn; Path=/1/cloud",
            "account=private; Domain=quark.cn; Path=/", location = url)
        val middle = response(url,
            "__puus=updated; Domain=quark.cn; Path=/",
            "Video-Auth=fallback; Path=/", "Video-Auth=scoped; Path=/1/clouddrive",
            prior = first, location = "/1/clouddrive/file/play")
        assertEquals("Video-Auth=scoped; __puus=updated", extractMediaCookie(response(url, prior = middle)))
        val last = response(url, "__puus=final; Domain=quark.cn; Path=/", prior = middle)
        assertEquals("Video-Auth=scoped; __puus=final", extractMediaCookie(last))
    }

    @Test fun mediaDeletionOnlyRemovesTheMatchingDomainAndPath() {
        val url = "https://drive-pc.quark.cn/1/play"
        val first = response(url, "__puus=old; Path=/", "Video-Auth=keep; Domain=quark.cn; Path=/",
            "Video-Auth=remove; Domain=quark.cn; Path=/1", location = url)
        val last = response(url, "__puus=deleted; Max-Age=0; Path=/",
            "Video-Auth=deleted; Domain=quark.cn; Path=/1; Max-Age=0",
            "Video-Auth=deleted; Path=/; Max-Age=0", prior = first)
        assertEquals("Video-Auth=keep", extractMediaCookie(last))
    }

    private class MemoryStore : SessionCookieStore {
        var saved = emptyList<StoredCookie>()
        var clears = 0
        override fun load() = saved
        override fun save(cookies: List<StoredCookie>) { saved = cookies }
        override fun clear() {
            saved = emptyList()
            clears++
        }
    }

    @Test fun sessionSnapshotsPersistOnlyLiveAccountCookiesAndRestoreTheirScope() {
        val store = MemoryStore()
        var time = 1000L
        val pan = "https://pan.quark.cn/account/info".toHttpUrl()
        val drive = "https://drive-pc.quark.cn/1/play".toHttpUrl()
        val jar = SessionCookies(store) { time }
        val shared = "session=first; Domain=quark.cn; Path=/; Secure; HttpOnly"
        val local = Cookie.Builder().name("private").value("host-secret").hostOnlyDomain(pan.host)
            .path("/account").expiresAt(1500L).build()
        jar.saveFromResponse(pan, listOf(local, Cookie.parse(pan, shared)!!,
            Cookie.parse(pan, "Video-Auth=media")!!, Cookie.parse(pan, "__puus=media")!!))
        assertEquals(listOf("private", "session"), store.saved.map { it.name })
        assertFalse(store.saved.first().toString().contains("host-secret"))
        jar.saveFromResponse(pan, listOf(Cookie.parse(pan, shared.replace("first", "second"))!!))
        assertEquals("second", store.saved.last().value)

        val restored = SessionCookies(store) { time }
        assertTrue(restored.restore())
        assertEquals(local, restored.loadForRequest(pan).first())
        val session = restored.loadForRequest(drive).single()
        assertTrue(session.secure && session.httpOnly && !session.hostOnly)
        assertEquals("second", session.value)
        restored.saveFromResponse(pan, listOf(Cookie.parse(pan, "$shared; Max-Age=0")!!))
        assertEquals("private", store.saved.single().name)
        assertTrue(restored.hasValidSession())
        time = 1500L
        assertFalse(restored.hasValidSession())
        restored.saveFromResponse(pan, listOf(Cookie.parse(pan, "__puus=media")!!))
        assertTrue(store.saved.isEmpty())
    }

    @Test fun sessionRestoreSkipsExpiredMalformedPlaybackAndUnrelatedRecords() {
        val store = MemoryStore()
        fun saved(name: String, domain: String = ".quark.cn", path: String = "/", expires: Long = 2000L) =
            StoredCookie(name, "secret", domain, path, expires, false, true, false)
        store.saved = listOf(saved("__puus"), saved("Video-Auth"), saved("expired", expires = 1000L),
            saved("bad-path", path = "invalid"), saved("bad-name\n"), saved("fake", "badquark.cn"),
            saved("outside", "quark.cn.example.org"))
        val jar = SessionCookies(store) { 1000L }
        assertFalse(jar.restore())
        store.saved += saved("session")
        assertTrue(jar.restore())
        val url = "https://pan.quark.cn/".toHttpUrl()
        assertEquals("session", jar.loadForRequest(url).single().name)
        jar.clear()
        jar.saveFromResponse(url, listOf(Cookie.parse(url, "session=late")!!))
        assertFalse(jar.restore())
        assertFalse(jar.hasValidSession())
        assertTrue(store.saved.isEmpty())
        assertEquals(1, store.clears)
    }

    @Test fun driveClosePreservesTheStoredSessionUntilExplicitLogout() {
        val store = MemoryStore()
        val pan = "https://pan.quark.cn/".toHttpUrl()
        val first = QuarkDrive(store) { jar ->
            jar.saveFromResponse(pan, listOf(Cookie.parse(pan, "session=secret")!!))
            driveClient(jar)
        }
        first.close()
        assertFalse(first.restoreSession())
        assertEquals(0, store.clears)
        val second = QuarkDrive(store)
        assertTrue(second.restoreSession())
        second.clearSession()
        assertFalse(second.restoreSession())
        assertEquals(1, store.clears)
        assertTrue(store.saved.isEmpty())
        val third = QuarkDrive(store)
        assertFalse(third.restoreSession())
        third.close()
    }

    @Test fun qrOptionsAndDiagnosticsCoverAllStagesWithoutSecrets() = runTest {
        var time = 1000L
        val drive = QuarkDrive(now = { time }) { jar ->
            offlineClient(jar) { request ->
                time += 13
                val url = request.url.toString()
                when (request.url.encodedPath.substringAfterLast('/')) {
                    "getTokenForQrcodeLogin" -> response(url,
                        json = """{"data":{"members":{"token":"token-secret"}}}""")
                    "getServiceTicketByQrcodeToken" -> response(url,
                        json = """{"status":2000000,"data":{"service_ticket":"ticket-secret"}}""")
                    "info" -> {
                        jar.saveFromResponse(request.url,
                            listOf(Cookie.parse(request.url, "session=account-secret; Domain=quark.cn; Path=/")!!))
                        response(url, json = """{"data":{"uid":"user-secret"}}""")
                    }
                    "sort" -> response(url, json = """{"data":{"list":[]}}""")
                    "play" -> {
                        val first = response(url, "Video-Auth=media-secret; Path=/", location = url)
                        val middle = response(url, prior = first, location = url)
                        response(url, prior = middle, code = 201, json = """{"data":{"video_list":[
                            {"resolution":"high","video_info":{"url":"https://cdn.quark.cn/video-secret"}}
                        ]}}""")
                    }
                    else -> throw IOException("Unexpected request")
                }
            }
        }
        try {
            val login = drive.begin()
            assertEquals("S:custom|OPT:SAREA@0|OPT:IMMERSIVE@1|OPT:BACK_BTN_STYLE@0",
                login.link.toHttpUrl().queryParameter("uc_biz_str"))
            drive.authorize(drive.poll(login) as Scan.Confirmed)
            drive.list("0", 1)
            val streams = drive.streams(Entry("file-secret", "movie.mp4", false))
            assertEquals("Video-Auth=media-secret", streams.single().credential)

            val log = drive.diagnostics()
            assertEquals(listOf("begin", "poll", "authorize", "list", "streams"), log.map { it.stage })
            assertEquals(listOf(200, 200, 200, 200, 201), log.map { it.statusCode })
            assertEquals(listOf(0, 0, 0, 0, 2), log.map { it.redirects })
            assertEquals(listOf(false, false, true, true, true), log.map { it.hasSessionCookie })
            assertEquals(listOf(false, false, false, false, true), log.map { it.hasMediaCookie })
            assertTrue(log.all { it.durationMs == 13L && it.issue == null })
            val text = log.toString()
            for (sensitive in listOf("https://", "quark.cn", "?", "secret", "token", "Video-Auth", "uid", "video_list")) {
                assertFalse(text.contains(sensitive))
            }
        } finally {
            drive.close()
        }
    }

    @Test fun diagnosticsRecordFailuresAndRetainOnlyTheLastTwentyRequests() = runTest {
        var calls = 0
        val drive = QuarkDrive { jar ->
            offlineClient(jar) { request ->
                val url = request.url.toString()
                when (++calls) {
                    1 -> throw IOException("secret", UntrustedOriginException("secret"))
                    2 -> response(url, code = 403, json = "secret")
                    3 -> response(url, json = """{"data":{}}""")
                    else -> response(url, json = "{}")
                }
            }
        }
        try {
            for (issue in listOf(Issue.UNTRUSTED, Issue.FORBIDDEN, Issue.UNSUPPORTED)) {
                val failure = runCatching { drive.begin() }.exceptionOrNull()
                assertEquals(issue, (failure as CloudError).issue)
                assertEquals(issue, drive.diagnostics().last().issue)
            }
            val snapshot = drive.diagnostics()
            assertEquals(listOf(null, 403, 200), snapshot.map { it.statusCode })
            assertFalse(snapshot.toString().contains("secret"))
            repeat(19) { drive.poll(challenge) }
            val recent = drive.diagnostics()
            assertEquals(20, recent.size)
            assertEquals(Issue.UNSUPPORTED, recent.first().issue)
            assertTrue(recent.drop(1).all { it.stage == "poll" && it.issue == null })
            assertEquals(3, snapshot.size)
        } finally {
            drive.close()
        }
    }
}

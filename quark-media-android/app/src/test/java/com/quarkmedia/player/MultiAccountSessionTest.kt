package com.quarkmedia.player

import com.quarkmedia.player.data.*
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.ui.*
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class MultiAccountSessionTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private var failWrite = false
    private val vault by lazy {
        SecretVault(temp.root) { iv ->
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                if (iv == null) {
                    check(!failWrite)
                    init(Cipher.ENCRYPT_MODE, key)
                } else init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            }
        }
    }

    private fun cookies(value: String) = listOf(
        StoredCookie("fixture", value, "quark.cn", "/", Long.MAX_VALUE, false, true, true)
    )
    private fun slot(id: String, v: Long = 1) =
        (vault.loadAccountCookies(id, v) as? CookieLoadResult.Loaded)?.cookies?.single()?.value
    private fun profile(id: String) = AccountProfile(AccountKey(id), "verified-$id")
    private val rows = linkedMapOf<String, SavedAccountEntity>()
    private val events = mutableListOf<String>()
    private val jars = mutableMapOf<QuarkDrive, SessionCookies>()
    private val stores = mutableMapOf<QuarkDrive, SessionCookieStore>()
    private var gen = 0L
    private var onCommit: () -> Unit = {}
    private var probe: suspend (QuarkDrive) -> AccountProfile = { profile(stores.getValue(it).load().single().value) }
    private var approval: suspend () -> String? = { awaitCancellation() }
    private fun seed(vararg ids: String) {
        ids.forEachIndexed { index, id ->
            rows[id] = SavedAccountEntity(id, id, isActive = index == 0, lastActiveAt = 100L - index)
            assertTrue(vault.writeAccountCookies(id, 1, cookies(id)))
        }
    }

    private val accounts = object : SessionAccounts {
        override suspend fun list() = rows.values.toList()
        override suspend fun select(id: String) {
            rows.replaceAll { key, row -> row.copy(isActive = id == key) }
        }
        override suspend fun commit(profile: AccountProfile, version: Long) {
            onCommit()
            val id = profile.account.storageId()
            events += "commit-$id"
            rows[id] = SavedAccountEntity(id, id, credentialVersion = version)
            select(id)
        }
        override suspend fun refresh(profile: AccountProfile) {
            val id = profile.account.storageId()
            events += "refresh-$id"
            rows[id]?.let { rows[id] = it.copy(displayName = profile.displayName!!) }
        }
        override suspend fun expire(id: String) {
            rows[id]?.let { rows[id] = it.copy(sessionStatus = AccountSessionStatus.EXPIRED) }
        }
        override suspend fun remove(id: String, clear: Boolean) {
            events += "remove-$id-$clear"
            rows.remove(id)
        }
        override suspend fun migrate(profile: AccountProfile, cookies: List<StoredCookie>): Boolean {
            val id = profile.account.storageId()
            if (id !in rows) {
                check(vault.writeAccountCookies(id, 1, cookies))
                commit(profile, 1)
            }
            return vault.markLegacySingleSlotMigrated()
        }
        override fun activate(key: AccountKey?) = SessionScope(key, ++gen)
        override fun deactivate() { events += "deactivate" }
    }

    private fun TestScope.controller() = MultiAccountSessionController(
        this, accounts, { vault }, { events += "stop" }, clearRuntime = { events += "prefs-$it" },
        clearAvatar = { events += "avatar-$it" },
        io = StandardTestDispatcher(testScheduler),
        client = { store ->
            lateinit var jar: SessionCookies
            QuarkDrive(store) { jar = it; OkHttpClient() }.also {
                jars[it] = jar
                stores[it] = store
            }
        },
        verify = { probe(it) },
        scan = { sandbox, _ ->
            val id = approval()
            sandbox.seed(cookies(id ?: "guest"))
            id?.let(::profile)
        }
    )
    private fun lateResponse(drive: QuarkDrive) {
        jars.getValue(drive).saveFromResponse("https://pan.quark.cn/".toHttpUrl(),
            listOf(Cookie.Builder().name("fixture").value("late").domain("quark.cn").path("/").build()))
    }

    @Test fun delayedOldGenerationCannotRefreshExpireOrRewrite() = runTest {
        seed("A", "B")
        val c = controller()
        val delayed = CompletableDeferred<Unit>()
        var count = 0
        probe = { drive ->
            val id = stores.getValue(drive).load().single().value
            if (count++ == 0) {
                delayed.await()
                lateResponse(drive)
                AccountProfile(AccountKey("A"), "stale")
            } else profile(id)
        }
        c.restoreSession()
        runCurrent()
        val oldScope = c.activeSessionState.value.scope!!
        c.switchAccount("B")
        runCurrent()
        val oldB = c.activeSessionState.value.verifiedDrive!!
        c.switchAccount("A")
        runCurrent()
        val firstA = c.activeSessionState.value.verifiedDrive!!
        val expire = firstA.onSessionExpired!!
        c.switchAccount("B")
        runCurrent()
        c.switchAccount("A")
        runCurrent()
        val fresh = c.activeSessionState.value
        val b = rows["B"]
        delayed.complete(Unit)
        c.reportSessionExpired(oldScope)
        expire()
        lateResponse(firstA)
        lateResponse(oldB)
        runCurrent()
        assertSame(fresh, c.activeSessionState.value)
        assertEquals(SessionAuthState.Verified, fresh.authState)
        assertEquals("verified-A", rows["A"]?.displayName)
        assertEquals(b, rows["B"])
        assertEquals("A", slot("A"))
        assertEquals("B", slot("B"))
        assertEquals(2, events.count { it == "refresh-A" })
        c.close()
    }

    @Test fun delayedWrongIdentityOnlyExposesExpectedCache() = runTest {
        seed("B")
        val gate = CompletableDeferred<Unit>()
        lateinit var candidate: QuarkDrive
        probe = {
            candidate = it
            lateResponse(it)
            gate.await()
            profile("C")
        }
        val c = controller()
        c.restoreSession()
        runCurrent()
        val before = c.activeSessionState.value
        var scans = 0
        val gatekeeper = SessionScanGate({ c.activeSessionState.value }) { _, _, _, _ -> scans++ }
        gatekeeper.onShown()
        assertEquals(0, scans)
        assertEquals("B", before.scope?.accountId)
        assertEquals(SessionAuthState.Verifying, before.authState)
        assertNull(before.verifiedDrive)
        assertEquals(1, jars.size)
        assertTrue(stores.values.all { it is InMemoryCookieStore })
        assertEquals(0, candidate.diagnostics().size)
        gate.complete(Unit)
        runCurrent()
        assertSame(before.scope, c.activeSessionState.value.scope)
        assertEquals(SessionAuthState.IdentityMismatch, c.activeSessionState.value.authState)
        assertNull(c.activeSessionState.value.verifiedDrive)
        assertFalse(jars.getValue(candidate).hasValidSession())
        assertEquals("B", slot("B"))
        assertNull(slot("C"))
        assertEquals(setOf("B"), rows.keys)
        assertTrue(events.isEmpty())
        c.close()
    }

    @Test fun renewalAtCapacityRevokesOldJarAndRejectsSixthAndCancelledAttempt() = runTest {
        seed("A", "B", "C", "D", "E")
        val c = controller()
        c.restoreSession()
        runCurrent()
        val old = c.activeSessionState.value.verifiedDrive!!
        onCommit = {
            assertFalse(jars.getValue(old).hasValidSession())
            assertEquals("A", slot("A", 2))
            assertEquals(listOf("stop", "deactivate"), events.takeLast(2))
        }
        approval = { "A" }
        c.addAccount()
        runCurrent()
        lateResponse(old)
        assertEquals(2L, rows["A"]?.credentialVersion)
        assertNull(slot("A"))
        assertEquals("A", slot("A", 2))
        val current = c.activeSessionState.value
        approval = { "F" }
        c.addAccount()
        runCurrent()
        assertTrue((c.loginState.value as LoginState.Failed).message!!.contains("5"))
        assertNull(slot("F"))
        c.cancelLogin()
        runCurrent()
        val gate = CompletableDeferred<String>()
        approval = { withContext(NonCancellable) { gate.await() } }
        c.addAccount()
        runCurrent()
        c.cancelLogin()
        gate.complete("B")
        runCurrent()
        assertSame(current, c.activeSessionState.value)
        assertNull(slot("B", 2))
        assertEquals(5, rows.size)
        c.close()
    }

    @Test fun wrongReauthRequiresFreshConsentBeforeAnyWrite() = runTest {
        seed("A", "B")
        accounts.expire("B")
        val c = controller()
        c.restoreSession()
        runCurrent()
        val current = c.activeSessionState.value
        approval = { "C" }
        c.switchAccount("B")
        runCurrent()
        assertTrue(c.loginState.value is LoginState.AccountMismatchConfirmation)
        assertNull(slot("C"))
        assertSame(current, c.activeSessionState.value)
        approval = { awaitCancellation() }
        c.refreshLogin()
        runCurrent()
        c.confirmLogin()
        runCurrent()
        assertNull(slot("C"))
        c.cancelLogin()
        runCurrent()
        assertSame(current, c.activeSessionState.value)
        approval = { "C" }
        c.requestReauth()
        runCurrent()
        assertTrue(c.loginState.value is LoginState.AccountMismatchConfirmation)
        c.confirmLogin()
        runCurrent()
        assertEquals("C", slot("C"))
        assertEquals("B", slot("B"))
        assertEquals("A", slot("A"))
        assertEquals("C", c.activeSessionState.value.accountId)
        c.close()
    }

    @Test fun roomVersionWinsAcrossCrashAndRemovalUsesActiveThenExpired() = runTest {
        seed("A", "B", "C", "D")
        accounts.expire("B")
        assertTrue(vault.writeAccountCookies("A", 2, cookies("orphan")))
        val c = controller()
        c.restoreSession()
        runCurrent()
        assertEquals(SessionAuthState.Verified, c.activeSessionState.value.authState)
        assertEquals("A", stores.getValue(c.activeSessionState.value.verifiedDrive!!).load().single().value)
        c.close()
        assertTrue(vault.writeAccountCookies("A", 2, cookies("A")))
        accounts.commit(profile("A"), 2)
        val restart = controller()
        restart.restoreSession()
        runCurrent()
        assertEquals(SessionAuthState.Verified, restart.activeSessionState.value.authState)
        val live = restart.activeSessionState.value
        restart.removeAccount("D", true).join()
        assertTrue("prefs-D" in events)
        assertTrue("avatar-D" in events)
        assertNull(slot("D"))
        assertSame(live, restart.activeSessionState.value)
        withTimeout(1000) { restart.removeAccount("A").join() }
        runCurrent()
        assertEquals("C", restart.activeSessionState.value.accountId)
        assertNull(slot("A", 2))
        assertFalse("prefs-A" in events)
        assertFalse("avatar-A" in events)
        restart.logout()
        runCurrent()
        assertEquals("B", restart.activeSessionState.value.accountId)
        assertEquals(SessionAuthState.Expired, restart.activeSessionState.value.authState)
        restart.logout()
        runCurrent()
        assertEquals(StartupState.NeedLogin, restart.startupState.value)
        restart.close()
    }

    @Test fun retryPromotesSameScopeAndOnlySessionFailureExpires() = runTest {
        seed("B")
        val c = controller()
        probe = { throw CloudError(Issue.TIMEOUT) }
        c.restoreSession()
        runCurrent()
        val scope = c.activeSessionState.value.scope!!
        assertEquals(SessionAuthState.TransientError(Issue.TIMEOUT), c.activeSessionState.value.authState)
        assertEquals("B", slot("B"))
        probe = { throw CloudError(Issue.FORBIDDEN) }
        c.retrySessionVerification()
        runCurrent()
        assertEquals(AccountSessionStatus.ACTIVE, rows["B"]?.sessionStatus)
        probe = { lateResponse(it); profile("B") }
        c.retrySessionVerification()
        runCurrent()
        assertSame(scope, c.activeSessionState.value.scope)
        assertEquals("late", slot("B"))
        var scans = 0
        val gate = SessionScanGate({ c.activeSessionState.value }) { _, _, mode, _ ->
            assertEquals(ScanMode.QUICK, mode)
            scans++
        }
        gate.onShown()
        gate.onShown()
        assertEquals(1, scans)
        c.activeSessionState.value.verifiedDrive!!.onSessionExpired!!.invoke()
        runCurrent()
        assertSame(scope, c.activeSessionState.value.scope)
        assertNull(c.activeSessionState.value.verifiedDrive)
        assertEquals(AccountSessionStatus.EXPIRED, rows["B"]?.sessionStatus)
        c.close()
    }

    @Test fun failedWriteRestoresOldVersionWithoutCommitting() = runTest {
        seed("A")
        val c = controller()
        c.restoreSession()
        runCurrent()
        failWrite = true
        approval = { "A" }
        c.requestReauth()
        runCurrent()
        assertEquals(1L, rows["A"]?.credentialVersion)
        assertTrue(c.loginState.value is LoginState.Failed)
        assertEquals(SessionAuthState.Verified, c.activeSessionState.value.authState)
        assertEquals("A", slot("A"))
        assertNull(slot("A", 2))
        c.close()
    }

    @Test fun migrationRetryAndMarkerPreventResurrection() = runTest {
        vault.save(cookies("A"))
        val c = controller()
        probe = { throw CloudError(Issue.NETWORK) }
        c.restoreSession()
        runCurrent()
        assertTrue(vault.hasLegacySingleSlot())
        assertTrue(rows.isEmpty())
        probe = { profile("A") }
        c.restoreSession()
        runCurrent()
        assertTrue(vault.isLegacySingleSlotMigrated())
        c.logout()
        runCurrent()
        c.close()
        val next = controller()
        next.restoreSession()
        runCurrent()
        assertEquals(StartupState.NeedLogin, next.startupState.value)
        assertTrue(rows.isEmpty())
        next.close()
    }

    @Test fun missingSlotDoesNotEvictLiveAccountAndColdStartRetainsCache() = runTest {
        seed("A", "B")
        vault.cleanupAccountSlots("B")
        val c = controller()
        c.restoreSession()
        runCurrent()
        val original = c.activeSessionState.value
        c.switchAccount("B")
        runCurrent()
        assertEquals("B", (c.loginMode.value as LoginMode.Reauth).expectedAccountId)
        c.cancelLogin()
        runCurrent()
        assertSame(original, c.activeSessionState.value)
        assertEquals(AccountSessionStatus.EXPIRED, rows["B"]?.sessionStatus)
        c.close()
        vault.cleanupAccountSlots("A")
        val restart = controller()
        restart.restoreSession()
        runCurrent()
        assertEquals("A", restart.activeSessionState.value.scope?.accountId)
        assertEquals(SessionAuthState.Expired, restart.activeSessionState.value.authState)
        assertNull(restart.activeSessionState.value.verifiedDrive)
        restart.close()
    }

    @Test fun driveReportsOnlyAccount401FromDirectoryOrStreamApi() = runBlocking {
        var status = 403
        val drive = QuarkDrive(null) {
            OkHttpClient.Builder().addInterceptor { chain ->
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(status).message("fixture").body("{}".toResponseBody()).build()
            }.build()
        }
        var expirations = 0
        drive.onSessionExpired = { expirations++ }
        try {
            val file = Entry("x", "x.mp4", false)
            assertEquals(Issue.FORBIDDEN, (runCatching { drive.list("0", 1) }.exceptionOrNull() as CloudError).issue)
            assertEquals(0, expirations)
            status = 401
            assertEquals(Issue.SESSION, (runCatching { drive.list("0", 1) }.exceptionOrNull() as CloudError).issue)
            assertEquals(1, expirations)
            assertEquals(Issue.SESSION, (runCatching { drive.streams(file) }.exceptionOrNull() as CloudError).issue)
            assertEquals(2, expirations)
        } finally {
            drive.close()
        }
    }

    @Test fun guestDoesNotPersist() = runTest {
        val c = controller()
        approval = { null }
        c.restoreSession()
        runCurrent()
        assertTrue(c.activeSessionState.value.isGuest)
        assertTrue(rows.isEmpty())
        assertFalse(temp.root.resolve("sessions").exists())
        c.close()
    }

    @Test fun navigationOnlyRestoresKnownMatchingOwnerAndPreservesTab() {
        val scope = SessionScope(AccountKey("A"), 10)
        val detail = AppRoute.MovieDetail("same", "name", "raw", false, "dir")
        val saved = Navigation(MediaType.MOVIE, detail, restored = true)
        assertEquals(AppRoute.MovieLibrary, saved.forSession(scope).current)
        assertEquals(AppRoute.MovieLibrary, saved.copy(owner = "B").forSession(scope).current)
        val restored = saved.copy(owner = "A").forSession(scope)
        assertEquals(detail, restored.current)
        assertEquals(AppRoute.MovieLibrary, restored.forSession(SessionScope(AccountKey("B"), 11)).current)
    }

    @Test fun accountUiHelpersFormatInitialsAndStatusAccurately() {
        assertEquals("主", accountInitial("主力 4K 盘"))
        assertEquals("A", accountInitial("  anime "))
        assertEquals("夸", accountInitial("   "))

        val accA = SavedAccountEntity("A", "夸克账号 1", alias = "主力盘", sessionStatus = AccountSessionStatus.ACTIVE)
        val accB = SavedAccountEntity("B", "夸克账号 2", sessionStatus = AccountSessionStatus.EXPIRED)
        val verifying = ActiveSessionState(SessionScope(AccountKey("A"), 1), authState = SessionAuthState.Verifying)
        assertEquals("当前账号 · 校验中…" to false, accountStatusText(accA, verifying))
        assertEquals("登录已失效" to true, accountStatusText(accB, verifying))

        val verified = verifying.copy(authState = SessionAuthState.Verified)
        assertEquals("当前使用" to false, accountStatusText(accA, verified))

        val mismatch = verifying.copy(authState = SessionAuthState.IdentityMismatch)
        assertEquals("身份不符，需重新验证" to true, accountStatusText(accA, mismatch))

        val transient = verifying.copy(authState = SessionAuthState.TransientError(Issue.NETWORK))
        assertEquals("当前账号 · 网络待重试" to true, accountStatusText(accA, transient))
    }
}

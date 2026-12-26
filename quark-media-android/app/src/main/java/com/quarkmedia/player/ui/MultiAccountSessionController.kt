package com.quarkmedia.player.ui

import com.quarkmedia.player.data.*
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val MAX_SAVED_ACCOUNTS = 5

sealed interface SessionAuthState {
    data object Verifying : SessionAuthState
    data object Verified : SessionAuthState
    data class TransientError(val issue: Issue) : SessionAuthState
    data object Expired : SessionAuthState
    data object IdentityMismatch : SessionAuthState
}

data class ActiveSessionState(
    val scope: SessionScope? = null,
    val accountId: String? = scope?.accountId,
    val authState: SessionAuthState = SessionAuthState.Verifying,
    val verifiedDrive: QuarkDrive? = null,
    val isGuest: Boolean = false,
    val credentialWarning: String? = null
) {
    override fun toString() = "ActiveSessionState(auth=$authState, guest=$isGuest)"
}

// Shared by both retained library tabs. Recheck authorization after any suspended settings edit.
internal class SessionScanGate(
    private val snapshot: () -> ActiveSessionState,
    private val submit: (SessionScope, Drive, ScanMode, Set<String>?) -> Unit
) {
    private var quickGeneration = -1L

    fun onShown() {
        val scope = snapshot().scope ?: return
        if (scope.generation == quickGeneration) return
        if (request(scope, ScanMode.QUICK)) quickGeneration = scope.generation
    }

    fun request(scope: SessionScope, mode: ScanMode, keys: Set<String>? = null): Boolean {
        val current = snapshot()
        if (!scope.persistent || !scope.matches(current.scope)) return false
        val drive = current.verifiedDrive ?: return false
        submit(scope, drive, mode, keys)
        return true
    }
}

internal sealed interface LoginMode {
    data object Initial : LoginMode
    data object AddAccount : LoginMode
    class Reauth(val expectedAccountId: String, val expectedLabel: String) : LoginMode
}

internal interface SessionAccounts {
    suspend fun list(): List<SavedAccountEntity>
    suspend fun select(id: String)
    suspend fun commit(profile: AccountProfile, version: Long)
    suspend fun refresh(profile: AccountProfile)
    suspend fun expire(id: String)
    suspend fun remove(id: String, clear: Boolean)
    suspend fun migrate(profile: AccountProfile, cookies: List<StoredCookie>): Boolean
    fun activate(key: AccountKey?): SessionScope
    fun deactivate()
}

internal class MultiAccountSessionController(
    private val tasks: CoroutineScope,
    private val accounts: SessionAccounts,
    private val vault: () -> SecretVault,
    private val stopOperations: suspend () -> Unit,
    private val onActivated: (SessionScope) -> Unit = {},
    private val clearRuntime: (String) -> Unit = {},
    private val clearAvatar: suspend (String) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val client: (SessionCookieStore) -> QuarkDrive = { QuarkDrive(it) },
    private val verify: suspend (QuarkDrive) -> AccountProfile = {
        it.list("0", 1)
        it.fetchProfile()
    },
    private val scan: suspend (InMemoryCookieStore, (LoginState) -> Unit) -> AccountProfile? = ::signIn
) {
    private val sessionMutex = Mutex()
    private val active = MutableStateFlow(ActiveSessionState())
    private val startup = MutableStateFlow<StartupState>(StartupState.Restoring)
    private val mode = MutableStateFlow<LoginMode?>(null)
    private val login = MutableStateFlow<LoginState>(LoginState.Generating)
    val activeSessionState = active.asStateFlow()
    val startupState = startup.asStateFlow()
    val loginMode = mode.asStateFlow()
    val loginState = login.asStateFlow()

    private var attemptId = 0L
    private var guestJar: InMemoryCookieStore? = null
    private var polling: Job? = null
    private var pending: Approval? = null
    private class Approval(val attempt: Long, val profile: AccountProfile?, val cookies: List<StoredCookie>)

    // Commands run on the owner dispatcher. Once admitted, finish the local handoff even on teardown.
    private fun command(block: suspend () -> Unit) = tasks.launch {
        sessionMutex.withLock { withContext(NonCancellable) { block() } }
    }

    private suspend fun find(id: String) = accounts.list().firstOrNull { it.accountId == id }

    private var restoring = false
    fun restoreSession() = command {
        if (restoring) return@command
        if (active.value.scope != null || mode.value != null) return@command
        startup.value = StartupState.Restoring
        val legacy = withContext(io) {
            val store = vault()
            if (!store.isLegacySingleSlotMigrated() && store.hasLegacySingleSlot()) store.loadLegacySingleSlot() else null
        }
        when (legacy) {
            null -> resumeSavedLocked()
            is CookieLoadResult.Loaded -> {
                restoring = true
                verifyOutsideLock(null, legacy.cookies)
            }
            else -> startup.value = StartupState.RestoreError(Issue.UNCONFIRMED)
        }
    }

    private suspend fun resumeSavedLocked(afterRemoval: Boolean = false) {
        val rows = accounts.list()
        val next = rows.maxWithOrNull(compareBy<SavedAccountEntity> {
            if (afterRemoval) it.sessionStatus == AccountSessionStatus.ACTIVE else it.isActive
        }.thenBy { it.lastActiveAt })
        if (next != null) switchAccountLocked(next.accountId)
        else {
            active.value = ActiveSessionState()
            startup.value = StartupState.NeedLogin
            beginLocked(LoginMode.Initial)
        }
    }

    private suspend fun finishLegacy() = withContext(io) {
        val store = vault()
        if (!store.hasLegacySingleSlot()) true
        else store.markLegacySingleSlotMigrated().also { if (it) store.clearLegacySingleSlot() }
    }

    fun abandonLegacy() = command {
        if (startup.value is StartupState.RestoreError && finishLegacy()) resumeSavedLocked()
    }

    fun switchAccount(id: String) = command {
        if (mode.value == null && startup.value != StartupState.Restoring) switchAccountLocked(id)
    }

    private fun usable(cookies: List<StoredCookie>) =
        cookies.isNotEmpty() && SessionCookies(InMemoryCookieStore().apply { seed(cookies) }).restore()

    private fun sameCookies(a: List<StoredCookie>, b: List<StoredCookie>): Boolean {
        if (a.size != b.size) return false
        fun StoredCookie.key() = listOf(name, value, domain, path, expiresAt, hostOnly, secure, httpOnly)
        return a.mapTo(hashSetOf()) { it.key() } == b.mapTo(hashSetOf()) { it.key() }
    }

    private suspend fun switchAccountLocked(targetAccountId: String) {
        if (active.value.accountId == targetAccountId) return
        val row = find(targetAccountId) ?: return
        val slot = if (row.sessionStatus == AccountSessionStatus.EXPIRED) null else withContext(io) {
            vault().loadAccountCookies(targetAccountId, row.credentialVersion)
        }
        val cookies = (slot as? CookieLoadResult.Loaded)?.cookies.orEmpty()
        val usable = usable(cookies)
        val warning = when (slot) {
            CookieLoadResult.KeystoreInvalidated -> "设备密钥已失效，已保存账号和自定义 TMDB 令牌可能需要重新授权"
            CookieLoadResult.CorruptedSlot -> "该账号的本机凭据已损坏，请重新扫码"
            CookieLoadResult.Missing -> "该账号的本机凭据缺失，请重新扫码"
            else -> null
        }
        if (!usable) {
            if (slot != null) accounts.expire(targetAccountId)
            if (active.value.scope != null) {
                beginLocked(LoginMode.Reauth(targetAccountId, row.label))
                return
            }
        }
        suspendCurrentSessionLocked()
        accounts.select(targetAccountId)
        val scope = accounts.activate(AccountKey(targetAccountId))
        active.value = ActiveSessionState(scope, authState = if (usable) SessionAuthState.Verifying
            else SessionAuthState.Expired, credentialWarning = warning)
        startup.value = StartupState.Authenticated
        onActivated(scope)
        if (usable) verifyOutsideLock(scope, cookies)
    }

    fun retrySessionVerification() = command {
        val current = active.value
        val scope = current.scope ?: return@command
        if (current.authState !is SessionAuthState.TransientError) return@command
        val row = find(scope.accountId ?: return@command) ?: return@command
        val slot = withContext(io) { vault().loadAccountCookies(row.accountId, row.credentialVersion) }
        if (slot !is CookieLoadResult.Loaded || !usable(slot.cookies)) {
            expireLocked(scope)
        } else {
            active.value = current.copy(authState = SessionAuthState.Verifying)
            verifyOutsideLock(scope, slot.cookies)
        }
    }

    // A null scope denotes the one-time legacy probe. Never expose the sandbox to UI consumers.
    private fun verifyOutsideLock(scope: SessionScope?, seed: List<StoredCookie>) {
        tasks.launch {
            yield()
            val jar = InMemoryCookieStore().apply { seed(seed) }
            val candidate = client(jar)
            try {
                if (!candidate.restoreSession()) throw CloudError(Issue.UNCONFIRMED)
                val profile = verify(candidate)
                sessionMutex.withLock {
                    withContext(NonCancellable) {
                        if (scope == null) {
                            restoring = false
                            if (startup.value != StartupState.Restoring) return@withContext
                            val id = profile.account.storageId()
                            val rows = accounts.list()
                            val existing = rows.any { it.accountId == id }
                            if (!existing && rows.size >= MAX_SAVED_ACCOUNTS) throw CloudError(Issue.BUSY)
                            // The migration callback only copies the already verified snapshot.
                            if (!withContext(io) { accounts.migrate(profile, jar.snapshot()) }) throw CloudError(Issue.BUSY)
                            candidate.close()
                            if (existing) {
                                // Room may already reference a newer version than the legacy file.
                                resumeSavedLocked()
                            } else {
                                val drive = restoreDrive(id, 1)
                                val activated = accounts.activate(profile.account)
                                publishVerified(activated, drive)
                                onActivated(activated)
                            }
                        } else if (verifying(scope)) {
                            if (!profile.account.sameAs(checkNotNull(scope.account))) {
                                candidate.close()
                                jar.clear()
                                active.value = active.value.copy(authState = SessionAuthState.IdentityMismatch)
                                return@withContext
                            }
                            val id = checkNotNull(scope.accountId)
                            val row = find(id) ?: return@withContext
                            val cookies = jar.snapshot()
                            if (!sameCookies(cookies, seed)) {
                                val written = withContext(io) {
                                    vault().writeAccountCookies(id, row.credentialVersion, cookies)
                                }
                                if (!written) throw CloudError(Issue.BUSY)
                            }
                            candidate.close()
                            accounts.refresh(profile)
                            val drive = restoreDrive(id, row.credentialVersion)
                            publishVerified(scope, drive)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val issue = (e as? CloudError)?.issue ?: Issue.NETWORK
                sessionMutex.withLock {
                    if (scope == null) {
                        restoring = false
                        if (startup.value == StartupState.Restoring) startup.value = StartupState.RestoreError(issue)
                    } else if (verifying(scope)) {
                        if (issue == Issue.SESSION) {
                            expireLocked(scope)
                        } else {
                            active.value = active.value.copy(authState = SessionAuthState.TransientError(issue))
                        }
                    }
                }
            } finally {
                candidate.close()
                jar.clear()
            }
        }
    }

    private fun verifying(scope: SessionScope) =
        scope.matches(active.value.scope) && active.value.authState == SessionAuthState.Verifying

    private suspend fun restoreDrive(id: String, version: Long) = withContext(io) {
        client(vault().cookieStoreFor(id, version)).also {
            if (!it.restoreSession()) {
                it.close()
                throw CloudError(Issue.UNCONFIRMED)
            }
        }
    }

    private fun publishVerified(scope: SessionScope, drive: QuarkDrive) {
        drive.onSessionExpired = { reportSessionExpired(scope) }
        active.value = ActiveSessionState(scope, authState = SessionAuthState.Verified,
            verifiedDrive = drive, isGuest = !scope.persistent)
        startup.value = StartupState.Authenticated
    }

    fun reportSessionExpired(scope: SessionScope) = command { expireLocked(scope) }

    private suspend fun expireLocked(scope: SessionScope) {
        val current = active.value
        if (!scope.matches(current.scope) || current.authState == SessionAuthState.Expired) return
        active.value = current.copy(authState = SessionAuthState.Expired, verifiedDrive = null)
        if (current.verifiedDrive != null) {
            stopOperations()
            current.verifiedDrive.close()
        }
        scope.accountId?.let { accounts.expire(it) }
    }

    fun addAccount() = command {
        if (active.value.scope != null && mode.value == null) beginLocked(LoginMode.AddAccount)
    }

    fun requestReauth() = command {
        val current = active.value
        when {
            current.isGuest -> removeLocked(null, false)
            current.accountId != null -> find(current.accountId)?.let {
                beginLocked(LoginMode.Reauth(it.accountId, it.label))
            }
            startup.value is StartupState.RestoreError -> {
                startup.value = StartupState.NeedLogin
                beginLocked(LoginMode.Initial)
            }
        }
    }

    fun refreshLogin() = command { mode.value?.let { beginLocked(it) } }
    fun cancelLogin() = command { if (mode.value != LoginMode.Initial) dismissLocked() }
    fun confirmLogin() = command { pending?.let { commitLocked(it) } }

    private fun dismissLocked() {
        polling?.cancel()
        polling = null
        pending = null
        mode.value = null
        login.value = LoginState.Generating
    }

    private fun beginLocked(target: LoginMode) {
        dismissLocked()
        mode.value = target
        val attempt = ++attemptId
        polling = tasks.launch {
            yield()
            val sandbox = InMemoryCookieStore()
            try {
                val profile = scan(sandbox) {
                    if (attempt == attemptId && mode.value === target) login.value = it
                }
                ensureActive()
                sessionMutex.withLock {
                    if (attempt != attemptId || mode.value !== target) return@withLock
                    polling = null
                    val approval = Approval(attempt, profile, sandbox.snapshot())
                    when {
                        profile == null && target != LoginMode.Initial -> login.value = LoginState.Failed(Issue.IDENTITY)
                        target is LoginMode.Reauth && profile?.account?.storageId() != target.expectedAccountId -> {
                            pending = approval
                            login.value = LoginState.AccountMismatchConfirmation(target.expectedLabel,
                                profile?.displayName ?: "其他夸克账号")
                        }
                        else -> withContext(NonCancellable) { commitLocked(approval) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sessionMutex.withLock {
                    if (attempt == attemptId && mode.value === target)
                        login.value = LoginState.Failed((e as? CloudError)?.issue ?: Issue.NETWORK)
                }
            } finally {
                sandbox.clear()
            }
        }
    }

    private suspend fun commitLocked(approval: Approval) {
        if (approval.attempt != attemptId || mode.value == null) return
        pending = null
        val profile = approval.profile
        val id = profile?.account?.storageId()
        val rows = accounts.list()
        val old = rows.firstOrNull { it.accountId == id }
        if (id != null && old == null && rows.size >= MAX_SAVED_ACCOUNTS) {
            login.value = LoginState.Failed(Issue.BUSY, "最多保存 5 个账号，请先移除一个后再添加")
            return
        }
        val jar = InMemoryCookieStore().apply { seed(approval.cookies) }
        if (!SessionCookies(jar).restore()) {
            login.value = LoginState.Failed(Issue.UNCONFIRMED)
            return
        }
        val previous = active.value
        val previousGuest = guestJar
        val version = (old?.credentialVersion ?: 0L) + 1L
        var committed = false
        suspendCurrentSessionLocked()
        try {
            val drive = if (profile != null && id != null) {
                check(withContext(io) { vault().writeAccountCookies(id, version, approval.cookies) })
                accounts.commit(profile, version)
                committed = true
                check(finishLegacy())
                restoreDrive(id, version)
            } else {
                guestJar = jar
                client(jar).also { check(it.restoreSession()) }
            }
            val scope = accounts.activate(profile?.account)
            publishVerified(scope, drive)
            dismissLocked()
            onActivated(scope)
            if (id != null) withContext(io) { vault().cleanupAccountSlots(id, version) }
        } catch (_: Exception) {
            if (committed) {
                dismissLocked()
                switchAccountLocked(checkNotNull(id))
            } else {
                if (previousGuest != null) {
                    val restored = client(previousGuest)
                    if (restored.restoreSession()) {
                        guestJar = previousGuest
                        publishVerified(accounts.activate(null), restored)
                    } else {
                        restored.close()
                        dismissLocked()
                        resumeSavedLocked()
                    }
                } else previous.accountId?.let { switchAccountLocked(it) }
                login.value = LoginState.Failed(Issue.BUSY, "无法保存登录凭据，请检查本机存储后重试")
            }
        }
    }

    fun removeAccount(id: String, clearLocalData: Boolean = false) = command { removeLocked(id, clearLocalData) }
    fun logout() {
        val scope = active.value.scope ?: return
        command { if (scope.matches(active.value.scope)) removeLocked(scope.accountId, false) }
    }

    private suspend fun removeLocked(id: String?, clear: Boolean) {
        val current = active.value.accountId == id
        if (current || (mode.value as? LoginMode.Reauth)?.expectedAccountId == id) dismissLocked()
        if (current) suspendCurrentSessionLocked()
        if (id != null) {
            accounts.remove(id, clear)
            if (clear) clearAvatar(id)
            withContext(io) {
                vault().cleanupAccountSlots(id)
                if (clear) clearRuntime(id)
            }
        }
        if (current) resumeSavedLocked(afterRemoval = true)
    }

    private suspend fun suspendCurrentSessionLocked() {
        val old = active.value
        if (old.scope == null) return
        active.value = old.copy(verifiedDrive = null, authState = SessionAuthState.Verifying)
        stopOperations()
        accounts.deactivate()
        old.verifiedDrive?.close()
        guestJar = null
        active.value = ActiveSessionState()
    }

    suspend fun close() = sessionMutex.withLock {
        dismissLocked()
        suspendCurrentSessionLocked()
    }
}

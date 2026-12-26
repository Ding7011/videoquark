package com.quarkmedia.player.data.local

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.quarkmedia.player.BuildConfig
import com.quarkmedia.player.data.InMemoryCookieStore
import com.quarkmedia.player.data.RevocableCookieStore
import com.quarkmedia.player.data.SessionCookieStore
import com.quarkmedia.player.domain.AccountProfile
import com.quarkmedia.player.data.StoredCookie
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

sealed interface CookieLoadResult {
    class Loaded(val cookies: List<StoredCookie>) : CookieLoadResult
    data object Missing : CookieLoadResult
    data object CorruptedSlot : CookieLoadResult
    data object KeystoreInvalidated : CookieLoadResult
}

class SecretVault internal constructor(
    private val directory: File,
    private val cipherFactory: ((ByteArray?) -> Cipher)? = null
) : SessionCookieStore {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, "quark_vault"))

    private val sessions = File(directory, "sessions")
    private val migrated = File(directory, "legacy_single_slot_migrated")
    private val sessionFile = File(directory, "session_cookies.bin")
    private val tokenFile = File(directory, "tmdb_token.bin")
    val hasDefaultTmdbToken: Boolean = defaultTmdbToken.isNotEmpty()
    val customTmdbTokenConfigured: StateFlow<Boolean> = customConfigured.asStateFlow()
    val tmdbTokenConfigured: StateFlow<Boolean> = configured.asStateFlow()
    val tmdbTokenRevision: StateFlow<Long> = tokenRevision.asStateFlow()

    init {
        synchronized(lock) { updateTokenState(readToken() != null) }
    }

    private fun prefix(accountId: String): String {
        require(accountId.isNotBlank())
        val hash = MessageDigest.getInstance("SHA-256").digest(accountId.encodeToByteArray())
        return hash.joinToString("") { "%02x".format(it) } + "_v"
    }

    private fun slot(accountId: String, version: Long): File {
        require(version > 0)
        return File(sessions, "${prefix(accountId)}$version.bin")
    }

    fun writeAccountCookies(accountId: String, version: Long, cookies: List<StoredCookie>): Boolean =
        synchronized(lock) { saveCookies(slot(accountId, version), cookies) }

    fun loadAccountCookies(accountId: String, version: Long): CookieLoadResult =
        synchronized(lock) { loadCookies(slot(accountId, version)) }

    fun cookieStoreFor(accountId: String, version: Long): RevocableCookieStore =
        VersionedSlotCookieStore(slot(accountId, version))

    private inner class VersionedSlotCookieStore(private val file: File) : RevocableCookieStore {
        private var revoked = false

        override fun revoke() = synchronized(lock) { revoked = true }

        override fun load(): List<StoredCookie> = synchronized(lock) {
            if (revoked) emptyList() else (loadCookies(file) as? CookieLoadResult.Loaded)?.cookies.orEmpty()
        }

        override fun save(cookies: List<StoredCookie>) {
            synchronized(lock) { if (!revoked) saveCookies(file, cookies) }
        }

        override fun clear() = synchronized(lock) { if (!revoked) remove(file) }
    }

    fun cleanupAccountSlots(accountId: String, keepVersion: Long? = null) = synchronized(lock) {
        val start = prefix(accountId)
        val keep = keepVersion?.let { slot(accountId, it).name }
        for (file in sessions.listFiles().orEmpty()) {
            if (file.name.startsWith(start) && file.name != keep &&
                (file.name.endsWith(".bin") || file.name.endsWith(".bin.tmp"))) deleteQuietly(file)
        }
    }

    fun isLegacySingleSlotMigrated() = synchronized(lock) { migrated.isFile }
    fun hasLegacySingleSlot() = synchronized(lock) { !migrated.exists() && sessionFile.isFile }
    fun loadLegacySingleSlot(): CookieLoadResult = synchronized(lock) {
        if (migrated.exists()) CookieLoadResult.Missing else loadCookies(sessionFile)
    }

    fun markLegacySingleSlotMigrated(): Boolean = synchronized(lock) {
        migrated.isFile || publish(migrated, byteArrayOf(1)) { it.readBytes().contentEquals(byteArrayOf(1)) }
    }

    fun clearLegacySingleSlot() = synchronized(lock) { remove(sessionFile) }

    // The caller serializes session changes and verifies root access and identity in the sandbox.
    // A retry after a Room commit must never overwrite credentials already referenced by Room.
    suspend fun migrateLegacySingleSlot(
        accounts: AccountStore, nowMs: Long, verify: suspend (InMemoryCookieStore) -> AccountProfile
    ): Boolean {
        val legacy = loadLegacySingleSlot() as? CookieLoadResult.Loaded ?: return false
        val sandbox = InMemoryCookieStore().apply { seed(legacy.cookies) }
        val profile = verify(sandbox)
        val id = profile.account.storageId()
        if (accounts.getSavedAccount(id) == null) {
            if (!writeAccountCookies(id, 1, sandbox.snapshot())) return false
            accounts.commitAccountSession(profile, 1, setActive = true, nowMs = nowMs)
        }
        if (!markLegacySingleSlotMigrated()) return false
        clearLegacySingleSlot()
        return true
    }

    // Compatibility for the original single-account client until startup switches to versioned stores.
    override fun load() = (loadLegacySingleSlot() as? CookieLoadResult.Loaded)?.cookies.orEmpty()

    override fun save(cookies: List<StoredCookie>) {
        synchronized(lock) {
            if (!migrated.exists()) {
                if (cookies.isEmpty()) remove(sessionFile) else saveCookies(sessionFile, cookies)
            }
        }
    }

    private fun loadCookies(file: File): CookieLoadResult = try {
        if (!file.exists()) CookieLoadResult.Missing
        else CookieLoadResult.Loaded(decodeCookies(decrypt(file)))
    } catch (_: UnrecoverableKeyException) {
        CookieLoadResult.KeystoreInvalidated
    } catch (_: KeyPermanentlyInvalidatedException) {
        CookieLoadResult.KeystoreInvalidated
    } catch (_: Exception) {
        CookieLoadResult.CorruptedSlot
    }

    private fun decodeCookies(json: String): List<StoredCookie> {
        val array = JSONArray(json)
        return List(array.length()) { checkNotNull(array.getJSONObject(it).toStoredCookie()) }
    }

    private fun saveCookies(file: File, cookies: List<StoredCookie>): Boolean {
        if (cookies.isEmpty()) return false
        val array = JSONArray()
        for (cookie in cookies) {
            array.put(JSONObject()
                .put("name", cookie.name)
                .put("value", cookie.value)
                .put("domain", cookie.domain)
                .put("path", cookie.path)
                .put("expiresAt", cookie.expiresAt)
                .put("hostOnly", cookie.hostOnly)
                .put("secure", cookie.secure)
                .put("httpOnly", cookie.httpOnly))
        }
        return write(file, array.toString()) { decodeCookies(it) }
    }

    private fun JSONObject.toStoredCookie(): StoredCookie? {
        val name = opt("name") as? String ?: return null
        val domain = opt("domain") as? String ?: return null
        val path = opt("path") as? String ?: return null
        val expiresAt = when (val expiry = opt("expiresAt")) {
            is Long -> expiry
            is Int -> expiry.toLong()
            else -> return null
        }
        if (name.isBlank() || domain.isBlank() || !path.startsWith('/') || expiresAt <= 0) return null
        return StoredCookie(
            name, opt("value") as? String ?: return null, domain, path, expiresAt,
            opt("hostOnly") as? Boolean ?: return null,
            opt("secure") as? Boolean ?: return null,
            opt("httpOnly") as? Boolean ?: return null
        )
    }

    override fun clear() = clearLegacySingleSlot()

    fun saveTmdbToken(raw: String) = synchronized(lock) {
        val token = raw.trim()
        if (token.isEmpty()) return@synchronized clearTmdbToken()
        val saved = write(tokenFile, token) || readToken() != null
        updateTokenState(saved)
        if (saved) tokenRevision.value++
    }

    fun clearTmdbToken() = synchronized(lock) {
        remove(tokenFile)
        updateTokenState(false)
        tokenRevision.value++
    }

    internal fun <T> withTmdbToken(block: (String) -> T): T? {
        val custom = synchronized(lock) {
            readToken().also { updateTokenState(it != null) }
        }
        val effective = custom ?: defaultTmdbToken.takeIf { it.isNotEmpty() } ?: return null
        return block(effective)
    }

    private fun updateTokenState(hasCustom: Boolean) {
        customConfigured.value = hasCustom
        configured.value = hasCustom || hasDefaultTmdbToken
    }

    private fun readToken(): String? = try {
        if (tokenFile.exists()) decrypt(tokenFile).trim().ifEmpty { null } else null
    } catch (_: Exception) {
        null
    }

    private fun decrypt(file: File, purpose: File = file): String {
        check(file.length() in (HEADER_SIZE + TAG_BITS / 8).toLong()..MAX_FILE_SIZE)
        val bytes = file.readBytes()
        check(bytes[0] == VERSION)
        val iv = bytes.copyOfRange(1, HEADER_SIZE)
        val plain = cipher(purpose, iv).doFinal(bytes, HEADER_SIZE, bytes.size - HEADER_SIZE)
        return try {
            plain.decodeToString(throwOnInvalidSequence = true)
        } finally {
            plain.fill(0)
        }
    }

    private fun write(file: File, value: String, validate: (String) -> Unit = {}): Boolean = try {
        val cipher = cipher(file)
        val iv = cipher.iv
        check(iv.size == IV_SIZE)
        val plain = value.encodeToByteArray()
        val encrypted = try {
            check(plain.size + HEADER_SIZE.toLong() + TAG_BITS / 8 <= MAX_FILE_SIZE)
            cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
        publish(file, byteArrayOf(VERSION) + iv + encrypted) { staged ->
            val restored = decrypt(staged, file)
            validate(restored)
            restored == value
        }
    } catch (_: Exception) {
        false
    }

    // Verify the synced bytes under the final name's AAD before atomically replacing a live slot.
    private fun publish(file: File, bytes: ByteArray, verify: (File) -> Boolean): Boolean {
        val temp = tempFile(file)
        return try {
            file.parentFile?.mkdirs()
            temp.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            if (!verify(temp)) return false
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            true
        } catch (_: Exception) {
            false
        } finally {
            deleteQuietly(temp)
        }
    }

    private fun tempFile(file: File) = File(file.parentFile, file.name + ".tmp")

    private fun remove(file: File) {
        deleteQuietly(file)
        deleteQuietly(tempFile(file))
    }

    private fun deleteQuietly(file: File) {
        try {
            file.delete()
        } catch (_: SecurityException) {
            // Cleanup must not propagate an error from a failed read or write.
        }
    }

    // Encryption uses the Keystore-generated IV. Authenticate the file's purpose as well as its version.
    private fun cipher(file: File, iv: ByteArray? = null): Cipher {
        val cipher = cipherFactory?.invoke(iv) ?: androidCipher(iv)
        cipher.updateAAD(byteArrayOf(VERSION) + file.name.encodeToByteArray())
        return cipher
    }

    private fun androidCipher(iv: ByteArray?): Cipher {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        try {
            val key = store.getKey(ALIAS, null) as? SecretKey
            if (iv == null) {
                cipher.init(Cipher.ENCRYPT_MODE, key ?: generateKey())
            } else {
                cipher.init(Cipher.DECRYPT_MODE, key ?: throw UnrecoverableKeyException(), GCMParameterSpec(TAG_BITS, iv))
            }
        } catch (e: GeneralSecurityException) {
            if (e !is KeyPermanentlyInvalidatedException && e !is UnrecoverableKeyException) throw e
            store.deleteEntry(ALIAS)
            updateTokenState(false)
            if (iv != null) throw e
            cipher.init(Cipher.ENCRYPT_MODE, generateKey())
        }
        return cipher
    }

    private fun generateKey(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(spec)
            generateKey()
        }
    }

    override fun toString() = "SecretVault"

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "quark_media_vault_v1"
        const val VERSION: Byte = 1
        const val IV_SIZE = 12
        const val HEADER_SIZE = 1 + IV_SIZE
        const val TAG_BITS = 128
        const val MAX_FILE_SIZE = 4L * 1024 * 1024

        // All instances in this installation use the same files and Keystore alias.
        val defaultTmdbToken: String = BuildConfig.DEFAULT_TMDB_TOKEN.trim()
        val lock = Any()
        val customConfigured = MutableStateFlow(false)
        val configured = MutableStateFlow(defaultTmdbToken.isNotEmpty())
        val tokenRevision = MutableStateFlow(0L)
    }
}

object OfficialQuarkLauncher {
    const val OFFICIAL_PACKAGE = "com.quark.browser"

    @Suppress("DEPRECATION")
    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(OFFICIAL_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun launchLogin(context: Context, loginLink: String): Boolean {
        return try {
            val link = Uri.parse(loginLink)
            if (link.scheme != "https" || link.encodedAuthority != "su.quark.cn" ||
                link.encodedPath?.startsWith('/') != true ||
                loginLink.any { it.isWhitespace() || it.isISOControl() || it == '\\' }
            ) return false
            if (!isInstalled(context)) return false
            val target = Uri.parse("quark://browser?url=" + Uri.encode(loginLink))
            val intent = Intent(Intent.ACTION_VIEW, target).setPackage(OFFICIAL_PACKAGE)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent.resolveActivity(context.packageManager) == null) return false
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}

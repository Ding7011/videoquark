package com.quarkmedia.player.data.local

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.quarkmedia.player.BuildConfig
import com.quarkmedia.player.data.SessionCookieStore
import com.quarkmedia.player.data.StoredCookie
import java.io.File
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

class SecretVault(context: Context) : SessionCookieStore {
    private val directory = File(context.applicationContext.noBackupFilesDir, "quark_vault")
    private val sessionFile = File(directory, "session_cookies.bin")
    private val tokenFile = File(directory, "tmdb_token.bin")
    val hasDefaultTmdbToken: Boolean = defaultTmdbToken.isNotEmpty()
    val customTmdbTokenConfigured: StateFlow<Boolean> = customConfigured.asStateFlow()
    val tmdbTokenConfigured: StateFlow<Boolean> = configured.asStateFlow()
    val tmdbTokenRevision: StateFlow<Long> = tokenRevision.asStateFlow()

    init {
        synchronized(lock) { updateTokenState(readToken() != null) }
    }

    override fun load(): List<StoredCookie> = synchronized(lock) {
        read(sessionFile) { json ->
            val array = JSONArray(json)
            buildList {
                for (index in 0 until array.length()) {
                    array.optJSONObject(index)?.toStoredCookie()?.let { add(it) }
                }
            }
        }.orEmpty()
    }

    override fun save(cookies: List<StoredCookie>) = synchronized(lock) {
        if (cookies.isEmpty()) return@synchronized remove(sessionFile)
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
        if (!write(sessionFile, array.toString())) clear()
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

    override fun clear() = synchronized(lock) { remove(sessionFile) }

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

    private fun readToken(): String? = read(tokenFile) { value ->
        value.trim().also { check(it.isNotEmpty()) }
    }

    private fun <T> read(file: File, decode: (String) -> T): T? {
        return try {
            if (!file.exists()) return null
            // Reject oversized corrupt files before allocating a buffer for the ciphertext.
            check(file.length() in (HEADER_SIZE + TAG_BITS / 8).toLong()..MAX_FILE_SIZE)
            val bytes = file.readBytes()
            check(bytes[0] == VERSION)
            val iv = bytes.copyOfRange(1, HEADER_SIZE)
            val plain = cipher(file, iv).doFinal(bytes, HEADER_SIZE, bytes.size - HEADER_SIZE)
            try {
                decode(plain.decodeToString(throwOnInvalidSequence = true))
            } finally {
                plain.fill(0)
            }
        } catch (_: Exception) {
            remove(file)
            null
        }
    }

    private fun write(file: File, value: String): Boolean {
        val temp = tempFile(file)
        return try {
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
            directory.mkdirs()
            temp.outputStream().use {
                it.write(VERSION.toInt())
                it.write(iv)
                it.write(encrypted)
                it.fd.sync()
            }
            if (!temp.renameTo(file)) temp.copyTo(file, overwrite = true)
            true
        } catch (_: Exception) {
            false
        } finally {
            deleteQuietly(temp)
        }
    }

    private fun tempFile(file: File) = File(directory, file.name + ".tmp")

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
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        try {
            val key = store.getKey(ALIAS, null) as? SecretKey
            if (iv == null) {
                cipher.init(Cipher.ENCRYPT_MODE, key ?: generateKey())
            } else {
                cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key), GCMParameterSpec(TAG_BITS, iv))
            }
        } catch (e: GeneralSecurityException) {
            if (e !is KeyPermanentlyInvalidatedException && e !is UnrecoverableKeyException) throw e
            store.deleteEntry(ALIAS)
            updateTokenState(false)
            if (iv != null) throw e
            cipher.init(Cipher.ENCRYPT_MODE, generateKey())
        }
        cipher.updateAAD(byteArrayOf(VERSION) + file.name.encodeToByteArray())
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

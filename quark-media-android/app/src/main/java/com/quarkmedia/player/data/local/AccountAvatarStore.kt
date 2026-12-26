package com.quarkmedia.player.data.local

import android.content.Context
import android.graphics.BitmapFactory
import androidx.annotation.DrawableRes
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.quarkmedia.player.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID

enum class AvatarMode {
    FOLLOW_QUARK,
    BUILTIN,
    TEXT,
    CUSTOM_IMAGE;

    companion object {
        fun parse(raw: String?): AvatarMode = entries.firstOrNull { it.name == raw } ?: FOLLOW_QUARK
    }
}

data class BuiltinAvatarPreset(
    val id: String,
    val label: String,
    @param:DrawableRes val drawableRes: Int
)

object BuiltinAvatarPresets {
    val all: List<BuiltinAvatarPreset> = listOf(
        BuiltinAvatarPreset("preset_1", "小猫", R.drawable.avatar_preset_1),
        BuiltinAvatarPreset("preset_2", "稻穗", R.drawable.avatar_preset_2),
        BuiltinAvatarPreset("preset_3", "羽冠", R.drawable.avatar_preset_3),
        BuiltinAvatarPreset("preset_4", "水手", R.drawable.avatar_preset_4),
        BuiltinAvatarPreset("preset_5", "粉发", R.drawable.avatar_preset_5),
        BuiltinAvatarPreset("preset_6", "小狐", R.drawable.avatar_preset_6),
        BuiltinAvatarPreset("preset_7", "品茶", R.drawable.avatar_preset_7),
        BuiltinAvatarPreset("preset_8", "兔耳", R.drawable.avatar_preset_8)
    )

    val defaultId: String = all.first().id

    fun find(id: String?): BuiltinAvatarPreset =
        all.firstOrNull { it.id == id } ?: all.first()

    fun normalizeId(id: String?): String = find(id).id
}

data class AccountAvatarConfig(
    val mode: AvatarMode = AvatarMode.FOLLOW_QUARK,
    val presetId: String = BuiltinAvatarPresets.defaultId,
    val customText: String = "",
    val colorIndex: Int = 0,
    val imageVersionFile: String? = null
) {
    override fun toString() = "AccountAvatarConfig(mode=$mode, hasImage=${imageVersionFile != null})"
}

data class AccountAvatarSnapshot(
    val loaded: Boolean = false,
    val configs: Map<String, AccountAvatarConfig> = emptyMap()
) {
    fun configFor(accountId: String?): AccountAvatarConfig {
        if (accountId.isNullOrBlank()) return AccountAvatarConfig()
        return configs[accountAvatarHash(accountId)] ?: AccountAvatarConfig()
    }
}

internal fun accountAvatarHash(accountId: String): String {
    require(accountId.isNotBlank())
    val digest = MessageDigest.getInstance("SHA-256").digest(accountId.encodeToByteArray())
    return digest.joinToString("") { "%02x".format(it) }
}

internal fun sanitizeAvatarText(raw: String): String {
    val cleaned = raw.trim().filterNot(Char::isISOControl)
    if (cleaned.isEmpty()) return ""
    val count = cleaned.codePointCount(0, cleaned.length)
    return if (count <= 2) cleaned else cleaned.substring(0, cleaned.offsetByCodePoints(0, 2))
}

internal fun isSafeAvatarFileName(name: String?): Boolean =
    name != null && SAFE_IMAGE_FILE_REGEX.matches(name)

private val SAFE_IMAGE_FILE_REGEX = Regex("^[a-f0-9]{16,64}[.]jpg$")
private val PENDING_CLEANUP_KEY = stringSetPreferencesKey("pending_cleanup_hashes")
private const val COLOR_COUNT = 6

class AccountAvatarStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val avatarsDir: File,
    private val decodeCheck: (File) -> Boolean = ::isDecodableImageFile
) {
    constructor(context: Context) : this(
        dataStore = PreferenceDataStoreFactory.create(
            produceFile = { File(context.applicationContext.noBackupFilesDir, "account_avatars.preferences_pb") }
        ),
        avatarsDir = File(context.applicationContext.noBackupFilesDir, "account_avatars")
    )

    private val writeMutex = Mutex()

    private fun modeKey(hash: String) = stringPreferencesKey("av_${hash}_mode")
    private fun presetKey(hash: String) = stringPreferencesKey("av_${hash}_preset")
    private fun textKey(hash: String) = stringPreferencesKey("av_${hash}_text")
    private fun colorKey(hash: String) = intPreferencesKey("av_${hash}_color")
    private fun imageKey(hash: String) = stringPreferencesKey("av_${hash}_img")

    val snapshot: Flow<AccountAvatarSnapshot> = dataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { prefs -> AccountAvatarSnapshot(loaded = true, configs = extractConfigs(prefs)) }

    private fun extractConfigs(prefs: Preferences): Map<String, AccountAvatarConfig> {
        val hashes = linkedSetOf<String>()
        for (key in prefs.asMap().keys) {
            val name = key.name
            if (name.startsWith("av_") && name.length > 68) {
                val hash = name.substring(3, 67)
                if (hash.all { it in '0'..'9' || it in 'a'..'f' }) hashes.add(hash)
            }
        }
        if (hashes.isEmpty()) return emptyMap()
        return buildMap(hashes.size) {
            for (hash in hashes) {
                val mode = AvatarMode.parse(prefs[modeKey(hash)])
                val preset = BuiltinAvatarPresets.normalizeId(prefs[presetKey(hash)])
                val text = sanitizeAvatarText(prefs[textKey(hash)].orEmpty())
                val color = (prefs[colorKey(hash)] ?: 0).coerceIn(0, COLOR_COUNT - 1)
                val img = prefs[imageKey(hash)]?.takeIf(::isSafeAvatarFileName)
                put(hash, AccountAvatarConfig(mode, preset, text, color, img))
            }
        }
    }

    fun resolveImageFile(accountId: String?, imageVersionFile: String?): File? {
        if (accountId.isNullOrBlank() || !isSafeAvatarFileName(imageVersionFile)) return null
        val file = File(File(avatarsDir, accountAvatarHash(accountId)), imageVersionFile!!)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    suspend fun saveDisplayConfig(
        accountId: String,
        mode: AvatarMode,
        presetId: String,
        customText: String,
        colorIndex: Int
    ): Boolean = writeMutex.withLock {
        val hash = accountAvatarHash(accountId)
        val safePreset = BuiltinAvatarPresets.normalizeId(presetId)
        val safeText = sanitizeAvatarText(customText)
        val safeColor = colorIndex.coerceIn(0, COLOR_COUNT - 1)
        try {
            if (mode == AvatarMode.CUSTOM_IMAGE) {
                val currentImg = dataStore.data.first()[imageKey(hash)]
                if (resolveImageFile(accountId, currentImg) == null) return@withLock false
            }
            dataStore.edit { prefs ->
                prefs[modeKey(hash)] = mode.name
                prefs[presetKey(hash)] = safePreset
                prefs[textKey(hash)] = safeText
                prefs[colorKey(hash)] = safeColor
                removeFromPending(prefs, hash)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun commitCroppedImage(
        accountId: String,
        jpegBytes: ByteArray,
        presetId: String,
        customText: String,
        colorIndex: Int
    ): Boolean = writeMutex.withLock {
        if (jpegBytes.isEmpty() || jpegBytes.size > MAX_AVATAR_BYTES) return@withLock false
        val hash = accountAvatarHash(accountId)
        val accountDir = File(avatarsDir, hash)
        val versionName = UUID.randomUUID().toString().replace("-", "") + ".jpg"
        val finalFile = File(accountDir, versionName)
        val tempFile = File(accountDir, "$versionName.tmp")

        val written = withContext(Dispatchers.IO) {
            try {
                accountDir.mkdirs()
                tempFile.outputStream().use {
                    it.write(jpegBytes)
                    it.fd.sync()
                }
                if (!decodeCheck(tempFile)) return@withContext false
                Files.move(tempFile.toPath(), finalFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                finalFile.isFile && finalFile.length() == jpegBytes.size.toLong()
            } catch (_: Exception) {
                false
            } finally {
                deleteQuietly(tempFile)
            }
        }
        if (!written) {
            withContext(Dispatchers.IO) { deleteQuietly(finalFile) }
            return@withLock false
        }

        val safePreset = BuiltinAvatarPresets.normalizeId(presetId)
        val safeText = sanitizeAvatarText(customText)
        val safeColor = colorIndex.coerceIn(0, COLOR_COUNT - 1)
        var oldFileName: String? = null
        return@withLock try {
            dataStore.edit { prefs ->
                oldFileName = prefs[imageKey(hash)]?.takeIf(::isSafeAvatarFileName)
                prefs[modeKey(hash)] = AvatarMode.CUSTOM_IMAGE.name
                prefs[presetKey(hash)] = safePreset
                prefs[textKey(hash)] = safeText
                prefs[colorKey(hash)] = safeColor
                prefs[imageKey(hash)] = versionName
                removeFromPending(prefs, hash)
            }
            if (oldFileName != null && oldFileName != versionName) {
                withContext(Dispatchers.IO) { deleteQuietly(File(accountDir, oldFileName!!)) }
            }
            true
        } catch (_: Exception) {
            withContext(Dispatchers.IO) { deleteQuietly(finalFile) }
            false
        }
    }

    suspend fun deleteCustomImage(accountId: String): Boolean = writeMutex.withLock {
        val hash = accountAvatarHash(accountId)
        var oldFileName: String? = null
        return@withLock try {
            dataStore.edit { prefs ->
                oldFileName = prefs[imageKey(hash)]?.takeIf(::isSafeAvatarFileName)
                prefs.remove(imageKey(hash))
                if (AvatarMode.parse(prefs[modeKey(hash)]) == AvatarMode.CUSTOM_IMAGE) {
                    prefs[modeKey(hash)] = AvatarMode.FOLLOW_QUARK.name
                }
            }
            val accountDir = File(avatarsDir, hash)
            oldFileName?.let { old ->
                withContext(Dispatchers.IO) { deleteQuietly(File(accountDir, old)) }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun clearAccountAvatar(accountId: String) = writeMutex.withLock {
        val hash = accountAvatarHash(accountId)
        try {
            dataStore.edit { prefs ->
                prefs.remove(modeKey(hash))
                prefs.remove(presetKey(hash))
                prefs.remove(textKey(hash))
                prefs.remove(colorKey(hash))
                prefs.remove(imageKey(hash))
                val pending = prefs[PENDING_CLEANUP_KEY].orEmpty() + hash
                prefs[PENDING_CLEANUP_KEY] = pending
            }
        } catch (_: Exception) {
            // Continue attempting disk cleanup even if DataStore edit failed.
        }
        val deleted = withContext(Dispatchers.IO) { deleteDirectory(File(avatarsDir, hash)) }
        if (deleted) {
            try {
                dataStore.edit { prefs -> removeFromPending(prefs, hash) }
            } catch (_: Exception) {
                // Retry removing marker on next startup maintenance.
            }
        }
    }

    suspend fun runStartupMaintenance() = writeMutex.withLock {
        val prefs = try {
            dataStore.data.first()
        } catch (_: Exception) {
            return@withLock
        }
        val pending = prefs[PENDING_CLEANUP_KEY].orEmpty()
        val cleared = mutableSetOf<String>()
        withContext(Dispatchers.IO) {
            for (hash in pending) {
                if (deleteDirectory(File(avatarsDir, hash))) {
                    cleared.add(hash)
                }
            }
            val configs = extractConfigs(prefs)
            for (dir in avatarsDir.listFiles().orEmpty()) {
                if (!dir.isDirectory) continue
                val hash = dir.name
                if (hash in pending) continue
                val keepName = configs[hash]?.imageVersionFile
                for (child in dir.listFiles().orEmpty()) {
                    if (child.name.endsWith(".tmp")) {
                        deleteQuietly(child)
                    } else if (hash in configs && child.name.endsWith(".jpg") && child.name != keepName) {
                        // Only clean stale version files belonging to an active config;
                        // never touch retained files of normally signed-out accounts.
                        deleteQuietly(child)
                    }
                }
            }
        }
        if (cleared.isNotEmpty()) {
            try {
                dataStore.edit { mutable ->
                    val remaining = mutable[PENDING_CLEANUP_KEY].orEmpty() - cleared
                    if (remaining.isEmpty()) mutable.remove(PENDING_CLEANUP_KEY)
                    else mutable[PENDING_CLEANUP_KEY] = remaining
                }
            } catch (_: Exception) {
                // Non-fatal cleanup retry.
            }
        }
    }

    private fun removeFromPending(prefs: androidx.datastore.preferences.core.MutablePreferences, hash: String) {
        val pending = prefs[PENDING_CLEANUP_KEY] ?: return
        if (hash !in pending) return
        val next = pending - hash
        if (next.isEmpty()) prefs.remove(PENDING_CLEANUP_KEY) else prefs[PENDING_CLEANUP_KEY] = next
    }

    private fun deleteDirectory(dir: File): Boolean {
        if (!dir.exists()) return true
        return try {
            dir.deleteRecursively() && !dir.exists()
        } catch (_: Exception) {
            false
        }
    }

    private fun deleteQuietly(file: File) {
        try {
            file.delete()
        } catch (_: Exception) {
            // Best-effort cleanup.
        }
    }

    companion object {
        private const val MAX_AVATAR_BYTES = 2 * 1024 * 1024
    }
}

private fun isDecodableImageFile(file: File): Boolean {
    if (!file.isFile || file.length() <= 0L) return false
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, opts)
    return opts.outWidth > 0 && opts.outHeight > 0
}

package com.quarkmedia.player

import com.quarkmedia.player.data.*
import com.quarkmedia.player.data.local.CookieLoadResult
import com.quarkmedia.player.data.local.SecretVault
import com.quarkmedia.player.domain.CloudError
import java.io.File
import java.io.IOException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MultiAccountStorageTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private var readError: Exception? = null

    private fun vault() = SecretVault(temp.root) { iv ->
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (iv == null) init(Cipher.ENCRYPT_MODE, key)
            else {
                readError?.let { throw it }
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            }
        }
    }

    private fun records(value: String) = listOf(
        StoredCookie("fixture", value, "pan.quark.cn", "/", 253402300799999L, true, true, true)
    )

    private fun value(result: CookieLoadResult) = (result as CookieLoadResult.Loaded).cookies.single().value

    @Test fun authenticatedNamesSeparateAccountsAndVersions() {
        val vault = vault()
        val dir = File(temp.root, "sessions")
        assertSame(CookieLoadResult.Missing, vault.loadAccountCookies("a", 1))
        assertTrue(vault.writeAccountCookies("a", 1, records("first")))
        val first = dir.listFiles()!!.single()
        assertTrue(first.name.matches(Regex("[a-f0-9]{64}_v1[.]bin")))
        assertTrue(vault.writeAccountCookies("a", 2, records("second")))
        assertTrue(vault.writeAccountCookies("b", 1, records("other")))
        assertEquals("second", value(vault().loadAccountCookies("a", 2)))
        for (file in dir.listFiles()!!.filter { it != first }) first.copyTo(file, overwrite = true)
        assertSame(CookieLoadResult.CorruptedSlot, vault.loadAccountCookies("a", 2))
        assertSame(CookieLoadResult.CorruptedSlot, vault.loadAccountCookies("b", 1))
        assertEquals(3, dir.listFiles()!!.size)
        vault.cleanupAccountSlots("a", keepVersion = 1)
        assertEquals("first", value(vault.loadAccountCookies("a", 1)))
        assertSame(CookieLoadResult.Missing, vault.loadAccountCookies("a", 2))
        assertSame(CookieLoadResult.CorruptedSlot, vault.loadAccountCookies("b", 1))
    }

    @Test fun failedVerificationPreservesBothCommittedVersionAndLiveRefresh() {
        val vault = vault()
        assertTrue(vault.writeAccountCookies("a", 1, records("old")))
        val slot = vault.cookieStoreFor("a", 1)
        readError = IOException()
        assertFalse(vault.writeAccountCookies("a", 2, records("new")))
        slot.save(records("refresh"))
        readError = UnrecoverableKeyException()
        assertSame(CookieLoadResult.KeystoreInvalidated, vault.loadAccountCookies("a", 1))
        readError = null
        assertEquals("old", slot.load().single().value)
        assertSame(CookieLoadResult.Missing, vault.loadAccountCookies("a", 2))
        slot.save(records("ok"))
        slot.revoke()
        slot.save(records("late"))
        slot.clear()
        assertEquals("ok", value(vault().loadAccountCookies("a", 1)))
    }

    @Test fun closeRevokesEvenDirectWritesAndLateResponses() {
        val vault = vault()
        val old = vault.cookieStoreFor("a", 1)
        val pan = "https://pan.quark.cn/".toHttpUrl()
        lateinit var jar: SessionCookies
        val drive = QuarkDrive(old) { jar = it; driveClient(it) }
        jar.saveFromResponse(pan, listOf(Cookie.parse(pan, "fixture=old")!!))
        assertEquals("old", jar.snapshot().single().value)
        drive.close()
        assertTrue(vault.writeAccountCookies("a", 1, records("new")))
        jar.saveFromResponse(pan, listOf(Cookie.parse(pan, "fixture=late")!!))
        old.save(records("direct"))
        assertTrue(jar.snapshot().isEmpty())
        assertEquals("new", value(vault.loadAccountCookies("a", 1)))
    }

    @Test fun markerOutlivesLastSlotEvenWhenLegacyFileRemains() {
        val vault = vault()
        vault.save(records("legacy"))
        assertTrue(vault.hasLegacySingleSlot())
        val sandbox = InMemoryCookieStore()
        sandbox.seed(vault.load())
        sandbox.clear()
        assertTrue(sandbox.snapshot().isEmpty())
        assertEquals("legacy", value(vault.loadLegacySingleSlot()))
        assertTrue(vault.writeAccountCookies("a", 1, vault.load()))
        assertTrue(vault.markLegacySingleSlotMigrated())
        vault.cleanupAccountSlots("a")
        assertTrue(File(temp.root, "session_cookies.bin").exists())
        val restarted = vault()
        assertTrue(restarted.isLegacySingleSlotMigrated())
        assertFalse(restarted.hasLegacySingleSlot())
        assertSame(CookieLoadResult.Missing, restarted.loadLegacySingleSlot())
        restarted.clearLegacySingleSlot()
        assertTrue(vault().isLegacySingleSlotMigrated())
    }

    @Test fun profileUsesStrictIdentityAndOnlyTrustedHttpsAvatars() {
        val data = JSONObject().put("uid", "42").put("nickname", "fixture").put("is_svip", true)
            .put("avatar_url", "https://img.alicdn.com/a")
        val json = JSONObject().put("data", data)
        val profile = Responses.profile(json)
        assertTrue(profile.account.sameAs(Responses.identity(json)))
        assertEquals("fixture", profile.displayName)
        assertEquals("SVIP", profile.vipLabel)
        assertEquals("https://img.alicdn.com/a", profile.avatarUrl)
        assertEquals("AccountProfile", profile.toString())
        data.remove("uid")
        assertThrows(CloudError::class.java) { Responses.profile(json) }
        data.put("puid", "42")
        assertFalse(profile.account.sameAs(Responses.profile(json).account))
        for (bad in listOf("http://quark.cn/a", "https://quark.cn.invalid/a", "https://evilquark.cn/",
            "https://evil.example@quark.cn/", "https://quark.cn@evil.example/")) {
            data.put("avatar_url", bad)
            assertNull(Responses.profile(json).avatarUrl)
        }
    }
}

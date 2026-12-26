package com.quarkmedia.player

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.ui.CropRectPx
import com.quarkmedia.player.ui.computeAvatarCropBounds
import com.quarkmedia.player.ui.computeCropRect
import com.quarkmedia.player.ui.computeInSampleSize
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AccountAvatarStoreTest {
    @get:Rule val temp = TemporaryFolder()

    private var allowDecode = true
    private var failNextEdit = false

    private inner class InMemoryPrefsStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                if (failNextEdit) {
                    failNextEdit = false
                    throw IOException("Simulated DataStore failure")
                }
                val next = transform(state.value)
                state.value = next
                next
            }
    }

    private fun createStore(name: String = "avatars"): AccountAvatarStore {
        return AccountAvatarStore(
            dataStore = InMemoryPrefsStore(),
            avatarsDir = File(temp.root, "account_avatars_$name"),
            decodeCheck = { allowDecode && it.isFile && it.length() > 0L }
        )
    }

    @Test fun presetsAndTextSanitizationEnforceBounds() {
        assertEquals(8, BuiltinAvatarPresets.all.size)
        assertEquals("preset_1", BuiltinAvatarPresets.normalizeId("nonexistent"))
        assertEquals("preset_8", BuiltinAvatarPresets.normalizeId("preset_8"))

        assertEquals("", sanitizeAvatarText("   \n\t "))
        assertEquals("主力", sanitizeAvatarText("  主力盘  "))
        assertEquals("影", sanitizeAvatarText("影"))
        // Emoji (surrogate pair) counts as 1 code point.
        assertEquals("🎬影", sanitizeAvatarText("🎬影院"))

        assertTrue(isSafeAvatarFileName("0123456789abcdef0123456789abcdef.jpg"))
        assertFalse(isSafeAvatarFileName("../escape.jpg"))
        assertFalse(isSafeAvatarFileName("short.jpg"))
        assertFalse(isSafeAvatarFileName("0123456789abcdef.png"))
    }

    @Test fun modeSwitchPreservesCroppedPhotoAndDeleteIsDecoupled() = runTest {
        val store = createStore("mode_switch")
        val id = "uid:1001"
        val initial = store.snapshot.first()
        assertTrue(initial.loaded)
        assertEquals(AvatarMode.FOLLOW_QUARK, initial.configFor(id).mode)

        // Cannot switch to CUSTOM_IMAGE before an image exists.
        assertFalse(store.saveDisplayConfig(id, AvatarMode.CUSTOM_IMAGE, "preset_1", "", 0))

        // Commit first cropped photo.
        assertTrue(store.commitCroppedImage(id, byteArrayOf(1, 2, 3, 4), "preset_2", "主", 2))
        val afterFirst = store.snapshot.first().configFor(id)
        assertEquals(AvatarMode.CUSTOM_IMAGE, afterFirst.mode)
        val firstFileName = afterFirst.imageVersionFile!!
        val firstFile = store.resolveImageFile(id, firstFileName)
        assertNotNull(firstFile)
        assertTrue(firstFile!!.isFile)

        // Switching to BUILTIN or FOLLOW_QUARK keeps the cropped file intact for reuse.
        assertTrue(store.saveDisplayConfig(id, AvatarMode.BUILTIN, "preset_5", "影", 4))
        val builtinCfg = store.snapshot.first().configFor(id)
        assertEquals(AvatarMode.BUILTIN, builtinCfg.mode)
        assertEquals("preset_5", builtinCfg.presetId)
        assertEquals("影", builtinCfg.customText)
        assertEquals(4, builtinCfg.colorIndex)
        assertEquals(firstFileName, builtinCfg.imageVersionFile)
        assertTrue(firstFile.isFile)

        // Switching back to CUSTOM_IMAGE reuses the saved file without re-cropping.
        assertTrue(store.saveDisplayConfig(id, AvatarMode.CUSTOM_IMAGE, "preset_5", "影", 4))
        assertEquals(AvatarMode.CUSTOM_IMAGE, store.snapshot.first().configFor(id).mode)

        // Replacing with a second cropped photo writes a new version and cleans up the old file.
        assertTrue(store.commitCroppedImage(id, byteArrayOf(5, 6, 7, 8, 9), "preset_5", "影", 4))
        val secondFileName = store.snapshot.first().configFor(id).imageVersionFile!!
        assertNotEquals(firstFileName, secondFileName)
        assertFalse(firstFile.exists())
        val secondFile = store.resolveImageFile(id, secondFileName)
        assertNotNull(secondFile)

        // Failed decode check preserves existing valid photo.
        allowDecode = false
        assertFalse(store.commitCroppedImage(id, byteArrayOf(9, 9, 9), "preset_5", "影", 4))
        allowDecode = true
        assertEquals(secondFileName, store.snapshot.first().configFor(id).imageVersionFile)
        assertTrue(secondFile!!.isFile)

        // Failed DataStore commit cleans newly staged file and preserves previous version.
        failNextEdit = true
        assertFalse(store.commitCroppedImage(id, byteArrayOf(10, 11, 12), "preset_5", "影", 4))
        assertEquals(secondFileName, store.snapshot.first().configFor(id).imageVersionFile)
        assertTrue(secondFile.isFile)
        assertEquals(listOf(secondFileName), secondFile.parentFile!!.list()!!.toList())

        // Deleting custom image while in TEXT mode removes file without changing TEXT mode.
        assertTrue(store.saveDisplayConfig(id, AvatarMode.TEXT, "preset_5", "家", 1))
        assertTrue(store.deleteCustomImage(id))
        val afterDeleteInText = store.snapshot.first().configFor(id)
        assertEquals(AvatarMode.TEXT, afterDeleteInText.mode)
        assertNull(afterDeleteInText.imageVersionFile)
        assertFalse(secondFile.exists())

        // Deleting custom image while in CUSTOM_IMAGE mode resets mode to FOLLOW_QUARK.
        assertTrue(store.commitCroppedImage(id, byteArrayOf(7, 7, 7), "preset_1", "", 0))
        assertTrue(store.deleteCustomImage(id))
        val afterDeleteActive = store.snapshot.first().configFor(id)
        assertEquals(AvatarMode.FOLLOW_QUARK, afterDeleteActive.mode)
        assertNull(afterDeleteActive.imageVersionFile)
    }

    @Test fun clearAccountAvatarOnlyDeletesTargetAndStartupMaintenancePreservesRetainedAvatars() = runTest {
        val store = createStore("cleanup")
        val accA = "uid:A"
        val accB = "uid:B"
        val accRetained = "uid:Retained"

        assertTrue(store.commitCroppedImage(accA, byteArrayOf(1, 2, 3), "preset_1", "甲", 0))
        assertTrue(store.commitCroppedImage(accB, byteArrayOf(4, 5, 6), "preset_3", "乙", 3))
        assertTrue(store.commitCroppedImage(accRetained, byteArrayOf(7, 8, 9), "preset_7", "留", 5))

        val fileA = store.resolveImageFile(accA, store.snapshot.first().configFor(accA).imageVersionFile)!!
        val fileB = store.resolveImageFile(accB, store.snapshot.first().configFor(accB).imageVersionFile)!!
        val fileRetained = store.resolveImageFile(accRetained, store.snapshot.first().configFor(accRetained).imageVersionFile)!!

        // Plant a leftover .tmp and stale old .jpg inside B's directory.
        val tmpInB = File(fileB.parentFile, "leftover.tmp").apply { writeBytes(byteArrayOf(0)) }
        val staleInB = File(fileB.parentFile, "00000000000000000000000000000000.jpg").apply { writeBytes(byteArrayOf(0)) }

        // Clear only account A (simulating removeAccount with clearLocalData = true).
        store.clearAccountAvatar(accA)
        assertFalse(fileA.exists())
        assertEquals(AvatarMode.FOLLOW_QUARK, store.snapshot.first().configFor(accA).mode)
        assertNull(store.snapshot.first().configFor(accA).imageVersionFile)

        // B and Retained are untouched.
        assertTrue(fileB.isFile)
        assertTrue(fileRetained.isFile)

        // Startup maintenance cleans .tmp and stale version in B, while preserving active B and Retained.
        store.runStartupMaintenance()
        assertFalse(tmpInB.exists())
        assertFalse(staleInB.exists())
        assertTrue(fileB.isFile)
        assertTrue(fileRetained.isFile)
    }

    @Test fun cropGeometryClampsBoundsAndComputesExactSquare() {
        // Wide 2000x1000 image in 240px viewport at 1x -> center 1000x1000 square at left=500, top=0.
        val center = computeCropRect(2000, 1000, viewportPx = 240f, scale = 1f, offsetX = 0f, offsetY = 0f)
        assertEquals(CropRectPx(left = 500, top = 0, size = 1000), center)

        // Panning far past left edge clamps cleanly to left=0.
        val farLeft = computeCropRect(2000, 1000, viewportPx = 240f, scale = 1f, offsetX = 9999f, offsetY = 0f)
        assertEquals(CropRectPx(left = 0, top = 0, size = 1000), farLeft)

        // 2x zoom cuts crop side in half (500x500) centered at (1000, 500) -> left=750, top=250.
        val zoomed = computeCropRect(2000, 1000, viewportPx = 240f, scale = 2f, offsetX = 0f, offsetY = 0f)
        assertEquals(CropRectPx(left = 750, top = 250, size = 500), zoomed)

        val bounds = computeAvatarCropBounds(2000, 1000, viewportPx = 240f, scale = 1f)
        assertEquals(0.24f, bounds.baseScale, 0.001f)
        assertEquals(120f, bounds.maxOffsetX, 0.5f)
        assertEquals(0f, bounds.maxOffsetY, 0.01f)

        assertEquals(1, computeInSampleSize(1200, 900, 1080))
        assertEquals(2, computeInSampleSize(3000, 2000, 1080))
        assertEquals(4, computeInSampleSize(6000, 4000, 1080))
    }
}

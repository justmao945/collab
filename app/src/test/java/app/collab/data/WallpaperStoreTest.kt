package app.collab.data

import app.collab.FakeSettingsDao
import app.collab.db.SettingEntity
import app.collab.model.WallpaperIds
import app.collab.storage.JvmAesGcmCipher
import app.collab.storage.SecretBox
import app.collab.storage.WallpaperFiles
import app.collab.storage.WallpaperImageMath
import app.collab.storage.wallpaperImportFailure
import java.io.IOException
import java.nio.file.Files
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WallpaperStoreTest {
    private fun store(dao: FakeSettingsDao) = SettingsStore(
        dao,
        SecretBox(JvmAesGcmCipher(KeyGenerator.getInstance("AES").apply { init(256) }.generateKey())),
    )

    @Test
    fun selectionNormalizesAndPersistsThroughSettingsTable() = runTest {
        val dao = FakeSettingsDao()
        val settings = store(dao)
        assertEquals(WallpaperIds.DEFAULT, settings.getWallpaper())
        assertEquals(WallpaperIds.DEFAULT, settings.observeWallpaper().first())

        settings.setWallpaper(WallpaperIds.SUNSET)
        assertEquals(WallpaperIds.SUNSET, settings.getWallpaper())
        assertEquals(WallpaperIds.SUNSET, settings.observeWallpaper().first())

        settings.setWallpaper("not-a-wallpaper")
        assertEquals(WallpaperIds.DEFAULT, settings.getWallpaper())
        assertTrue(dao.get(SettingsStore.KEY_CHAT_WALLPAPER) == WallpaperIds.DEFAULT)

        settings.setWallpaper(WallpaperIds.CUSTOM)
        assertEquals(WallpaperIds.CUSTOM, settings.getWallpaper())
        assertEquals(WallpaperIds.CUSTOM, settings.observeWallpaper().first())

        settings.setWallpaper(WallpaperIds.DEFAULT)
        assertEquals(WallpaperIds.DEFAULT, settings.getWallpaper())
        settings.setWallpaper(WallpaperIds.CUSTOM)
        assertEquals("default selection keeps the custom selector reusable", WallpaperIds.CUSTOM, settings.getWallpaper())
        assertEquals(WallpaperIds.CUSTOM, settings.observeWallpaper().first())
    }

    @Test
    fun invalidStoredValueFallsBackToDefaultWithoutSchemaChange() = runTest {
        val dao = FakeSettingsDao()
        dao.put(SettingEntity(SettingsStore.KEY_CHAT_WALLPAPER, "legacy-unknown"))
        val settings = store(dao)
        assertEquals(WallpaperIds.DEFAULT, settings.getWallpaper())
        assertEquals(WallpaperIds.DEFAULT, settings.observeWallpaper().first())
    }

    @Test
    fun imageSizingAndAtomicReplaceKeepAspectAndTargetIntegrity() {
        assertEquals(1, WallpaperImageMath.sampleSize(2560, 1440))
        assertEquals(2, WallpaperImageMath.sampleSize(2561, 100))
        assertEquals(2, WallpaperImageMath.sampleSize(5119, 100))
        assertEquals(2, WallpaperImageMath.sampleSize(5120, 100))
        assertEquals(2, WallpaperImageMath.sampleSize(5121, 100))
        assertEquals(1 shl 20, WallpaperImageMath.sampleSize(Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(2560, WallpaperImageMath.scaledDimensions(5120, 2880).first)
        assertEquals(1440, WallpaperImageMath.scaledDimensions(5120, 2880).second)
        assertEquals(100, WallpaperImageMath.scaledDimensions(100, 100).first)

        val dir = Files.createTempDirectory("wallpaper-test").toFile()
        try {
            val target = java.io.File(dir, "wallpaper.jpg")
            val temp = java.io.File(dir, "wallpaper.jpg.tmp")
            target.writeBytes(byteArrayOf(1, 2, 3))
            temp.writeBytes(byteArrayOf(9, 8, 7, 6))
            WallpaperFiles.atomicReplace(temp, target)
            assertFalse(temp.exists())
            assertTrue(target.readBytes().contentEquals(byteArrayOf(9, 8, 7, 6)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importFailureMappingBoundsOomAndPreservesCancellation() {
        val outOfMemory = OutOfMemoryError("alloc failed")
        val mapped = wallpaperImportFailure(outOfMemory)
        assertTrue(mapped != null && mapped.isFailure)
        val error = mapped!!.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("Image is too large to process.", error!!.message)
        assertTrue(error.message!!.length <= 200)
        assertEquals(outOfMemory, error.cause)

        val ioError = IOException("decoder failed")
        assertEquals(ioError, wallpaperImportFailure(ioError)!!.exceptionOrNull())

        val cancellation = CancellationException("cancelled")
        try {
            wallpaperImportFailure(cancellation)
            fail("cancellation must propagate")
        } catch (e: CancellationException) {
            assertEquals(cancellation, e)
        }

        assertNull(wallpaperImportFailure(AssertionError("not an import failure")))
    }
}

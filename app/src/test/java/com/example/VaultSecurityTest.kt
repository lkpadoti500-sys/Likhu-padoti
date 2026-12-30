package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.db.VaultDatabase
import com.example.data.local.entity.VaultMediaEntity
import com.example.data.security.CodecCapabilityInspector
import com.example.data.security.ExternalPlaybackManager
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.MediaFormatValidator
import com.example.data.security.PinSecurityManager
import com.example.domain.model.AutoLockTimeout
import com.example.domain.model.ImportItemStatus
import com.example.domain.model.MediaType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VaultSecurityTest {

    private lateinit var context: Context
    private lateinit var pinManager: PinSecurityManager
    private lateinit var db: VaultDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        pinManager = PinSecurityManager(context)
        pinManager.clearPin()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        pinManager.clearPin()
    }

    @Test
    fun pinSetupAndVerify_4And6Digits_noPlaintextStored() {
        assertFalse(pinManager.isPinConfigured())

        pinManager.setPin("4829")
        assertTrue(pinManager.isPinConfigured())
        assertEquals(4, pinManager.getPinLength())
        assertTrue(pinManager.verifyPin("4829") is PinSecurityManager.VerifyResult.Success)

        val prefs = context.getSharedPreferences("obsidian_pin_store", Context.MODE_PRIVATE)
        val storedValues = prefs.all.values.joinToString("|")
        assertFalse("PIN must never be stored in plaintext", storedValues.contains("4829"))

        pinManager.setPin("904215")
        assertEquals(6, pinManager.getPinLength())
        assertTrue(pinManager.verifyPin("904215") is PinSecurityManager.VerifyResult.Success)
    }

    @Test
    fun pinLockout_after5InvalidAttempts_andBiometricReset() {
        pinManager.setPin("1357")

        for (expectedRemaining in 4 downTo 1) {
            val result = pinManager.verifyPin("0000")
            assertTrue(result is PinSecurityManager.VerifyResult.Invalid)
            assertEquals(expectedRemaining, (result as PinSecurityManager.VerifyResult.Invalid).remainingAttempts)
        }

        val lockedResult = pinManager.verifyPin("0000")
        assertTrue(lockedResult is PinSecurityManager.VerifyResult.LockedOut)
        assertTrue(pinManager.getRemainingLockoutMs() > 0L)

        // Even the correct PIN is blocked while lockout is active
        assertTrue(pinManager.verifyPin("1357") is PinSecurityManager.VerifyResult.LockedOut)

        // Biometric success clears lockout & failure counter
        pinManager.resetFailuresOnBiometricSuccess()
        assertEquals(0L, pinManager.getRemainingLockoutMs())
        assertEquals(0, pinManager.getFailedAttempts())
        assertTrue(pinManager.verifyPin("1357") is PinSecurityManager.VerifyResult.Success)
    }

    @Test(expected = IllegalArgumentException::class)
    fun pinSetup_rejectsShortPin() {
        pinManager.setPin("123")
    }

    @Test(expected = IllegalArgumentException::class)
    fun pinSetup_rejectsLongPin() {
        pinManager.setPin("1234567")
    }

    @Test(expected = IllegalArgumentException::class)
    fun pinSetup_rejectsNonNumericPin() {
        pinManager.setPin("12ab")
    }

    @Test
    fun pinClear_removesConfiguredPin() {
        pinManager.setPin("2468")
        assertTrue(pinManager.isPinConfigured())
        pinManager.clearPin()
        assertFalse(pinManager.isPinConfigured())
    }

    @Test
    fun mediaFormatValidator_allowsOnlySupportedImagesAndVideos() {
        val allowedPhotos = listOf(
            "image/jpeg" to "a.jpg",
            "image/jpeg" to "b.jpeg",
            "image/png" to "c.png",
            "image/webp" to "d.webp",
            "image/heic" to "e.heic",
            "image/heif" to "f.heif",
            "image/gif" to "g.gif"
        )
        for ((mime, name) in allowedPhotos) {
            val res = MediaFormatValidator.validate(mime, name)
            assertNotNull("Expected $mime ($name) to be allowed", res)
            assertEquals(MediaType.PHOTO, res?.mediaType)
        }

        val allowedVideos = listOf(
            "video/mp4" to "v1.mp4",
            "video/x-matroska" to "v2.mkv",
            "video/x-msvideo" to "v3.avi",
            "video/quicktime" to "v4.mov",
            "video/webm" to "v5.webm",
            "video/3gpp" to "v6.3gp"
        )
        for ((mime, name) in allowedVideos) {
            val res = MediaFormatValidator.validate(mime, name)
            assertNotNull("Expected $mime ($name) to be allowed", res)
            assertEquals(MediaType.VIDEO, res?.mediaType)
        }

        val blocked = listOf(
            "audio/mpeg" to "song.mp3",
            "application/pdf" to "doc.pdf",
            "application/zip" to "archive.zip",
            "application/vnd.android.package-archive" to "app.apk",
            "text/plain" to "notes.txt",
            "application/octet-stream" to "unknown.bin"
        )
        for ((mime, name) in blocked) {
            assertNull("Expected $mime ($name) to be blocked", MediaFormatValidator.validate(mime, name))
        }
    }

    @Test
    fun codecCapabilityInspector_distinguishesContainersAndRejectsBlank() {
        val mkv = CodecCapabilityInspector.inspectVideoDecoder("video/x-matroska")
        assertTrue(mkv.isSupported)
        assertTrue(mkv.isContainerMime)

        val mov = CodecCapabilityInspector.inspectVideoDecoder("video/quicktime")
        assertTrue(mov.isSupported)
        assertTrue(mov.isContainerMime)

        val mp4 = CodecCapabilityInspector.inspectVideoDecoder("video/mp4")
        assertTrue(mp4.isSupported)
        assertTrue(mp4.isContainerMime)

        val blank = CodecCapabilityInspector.inspectVideoDecoder("")
        assertFalse(blank.isSupported)

        val nullMime = CodecCapabilityInspector.inspectVideoDecoder(null)
        assertFalse(nullMime.isSupported)
    }

    @Test
    fun adaptiveChunkSizing_scalesForSmallMediumAndLargeFiles() {
        assertEquals(
            KeystoreCryptoManager.CHUNK_SMALL,
            KeystoreCryptoManager.chooseAdaptiveChunkSize(512L * 1024L)
        )
        assertEquals(
            KeystoreCryptoManager.CHUNK_MEDIUM,
            KeystoreCryptoManager.chooseAdaptiveChunkSize(10L * 1024L * 1024L)
        )
        assertEquals(
            KeystoreCryptoManager.CHUNK_LARGE,
            KeystoreCryptoManager.chooseAdaptiveChunkSize(5_000_000_000L) // > 4 GB
        )
    }

    @Test
    fun roomVaultDao_crudAndDeleteAll() = runBlocking {
        val dao = db.vaultMediaDao()
        val id = dao.insertAndVerify(
            VaultMediaEntity(
                displayName = "secret_photo.jpg",
                mimeType = "image/jpeg",
                mediaType = MediaType.PHOTO.name,
                sizeBytes = 123_456L,
                durationMs = 0L,
                width = 1920,
                height = 1080,
                dateAddedMs = 1_700_000_000_000L,
                encryptedFilePath = "/private/test.ovault",
                encryptedThumbPath = "/private/test.othumb",
                integritySha256 = "abc123",
                isVerified = true,
                originalDeleted = false,
                importStatus = ImportItemStatus.WAITING_DELETION_APPROVAL.name
            )
        )
        assertTrue(id > 0L)

        val photos = dao.observeByTypeSortedDate(MediaType.PHOTO.name, "").first()
        assertEquals(1, photos.size)
        assertEquals("secret_photo.jpg", photos.first().displayName)

        dao.updateDeletionStatus(id, originalDeleted = true, importStatus = ImportItemStatus.COMPLETED.name)
        val updated = dao.getById(id)
        assertNotNull(updated)
        assertTrue(updated!!.originalDeleted)
        assertEquals(ImportItemStatus.COMPLETED.name, updated.importStatus)

        dao.deleteAll()
        assertTrue(dao.observeAllByDate().first().isEmpty())
    }

    @Test
    fun externalPlaybackManager_cleanupAllTempFilesRemovesArtifacts() {
        val manager = ExternalPlaybackManager(context, KeystoreCryptoManager())
        val tempDir = File(context.cacheDir, "external_playback").apply { mkdirs() }
        val dummyVideo = File(tempDir, "vault_play_test.mp4")
        dummyVideo.writeBytes(ByteArray(1024) { 0x42 })

        assertTrue(dummyVideo.exists())
        assertTrue(manager.hasActiveTempFiles())

        manager.cleanupAllTempFiles()

        assertFalse("Temp playback file must be deleted", dummyVideo.exists())
        assertFalse(manager.hasActiveTempFiles())
    }

    @Test
    fun autoLockTimeout_durationsMatchExpectedValues() {
        assertEquals(0L, AutoLockTimeout.IMMEDIATE.durationMs)
        assertEquals(30_000L, AutoLockTimeout.THIRTY_SECONDS.durationMs)
        assertEquals(60_000L, AutoLockTimeout.ONE_MINUTE.durationMs)
        assertEquals(300_000L, AutoLockTimeout.FIVE_MINUTES.durationMs)
    }

    @Test
    fun manifest_hasNoInternetPermission_andDisablesBackup() {
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val permissions = pkgInfo.requestedPermissions?.toList().orEmpty()
        assertFalse(
            "Offline vault must not request INTERNET permission",
            permissions.contains(android.Manifest.permission.INTERNET)
        )
        assertEquals(
            "allowBackup must be false to protect vault files",
            0,
            context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP
        )
    }
}

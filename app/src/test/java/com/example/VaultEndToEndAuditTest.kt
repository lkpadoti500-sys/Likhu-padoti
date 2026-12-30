package com.example

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.db.VaultDatabase
import com.example.data.local.entity.VaultMediaEntity
import com.example.data.security.EncryptedMediaDataSource
import com.example.data.security.ExternalPlaybackManager
import com.example.data.security.InMemoryThumbnailCache
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.MediaRestorer
import com.example.data.security.OriginalMediaDeleter
import com.example.domain.model.ImportItemStatus
import com.example.domain.model.MediaType
import com.example.domain.model.VaultMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(UnstableApi::class)
class VaultEndToEndAuditTest {

    private lateinit var context: Context
    private lateinit var cryptoManager: KeystoreCryptoManager
    private lateinit var testKey: SecretKey
    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cryptoManager = KeystoreCryptoManager()
        testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        tempRoot = File(context.cacheDir, "audit_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun generateDeterministicMedia(sizeBytes: Int): ByteArray {
        val data = ByteArray(sizeBytes)
        // Embed recognizable plaintext marker to prove ciphertext leaks zero plaintext
        val marker = "OBSIDIAN_PLAIN_MARKER_JPEG_HEADER_0123456789".toByteArray()
        System.arraycopy(marker, 0, data, 0, minOf(marker.size, sizeBytes))
        for (i in marker.size until sizeBytes) {
            data[i] = ((i * 31 + 17) and 0xFF).toByte()
        }
        return data
    }

    @Test
    fun encryption_multiChunkRoundTrip_uniqueIvs_andNoPlaintextLeak() {
        // 160 KB forces 3 chunks with CHUNK_SMALL (64 KB)
        val plaintext = generateDeterministicMedia(160 * 1024)
        val encryptedFile = File(tempRoot, "multi.ovault")

        val outcome = cryptoManager.encryptStreamWithKey(
            secretKey = testKey,
            inputStream = ByteArrayInputStream(plaintext),
            destFile = encryptedFile,
            expectedSizeBytes = plaintext.size.toLong()
        )

        assertEquals(plaintext.size.toLong(), outcome.plaintextBytes)
        assertEquals(KeystoreCryptoManager.CHUNK_SMALL, outcome.chunkSize)
        assertEquals(KeystoreCryptoManager.FORMAT_VERSION_V2, outcome.formatVersion)
        assertEquals(3, outcome.chunkCount)
        assertTrue(encryptedFile.exists())

        // Verify file starts with OVLT magic, version 2, and does NOT contain plaintext marker
        val header = cryptoManager.readHeader(encryptedFile)
        assertEquals(KeystoreCryptoManager.FORMAT_VERSION_V2, header.version)
        assertEquals(KeystoreCryptoManager.V2_HEADER_SIZE.toLong(), header.dataOffset)
        val rawEncrypted = encryptedFile.readBytes()
        assertEquals('O'.code.toByte(), rawEncrypted[0])
        assertEquals('V'.code.toByte(), rawEncrypted[1])
        assertEquals('L'.code.toByte(), rawEncrypted[2])
        assertEquals('T'.code.toByte(), rawEncrypted[3])
        val encryptedAsText = rawEncrypted.toString(Charsets.ISO_8859_1)
        assertFalse(
            "Ciphertext must not contain recognizable plaintext marker",
            encryptedAsText.contains("OBSIDIAN_PLAIN_MARKER")
        )

        // Verify every chunk uses a unique random 12-byte IV
        val ivs = mutableSetOf<String>()
        val stride = outcome.chunkSize + 12 + 16
        val dataStart = header.dataOffset.toInt()
        for (i in 0 until outcome.chunkCount) {
            val offset = dataStart + i * stride
            val ivHex = rawEncrypted.copyOfRange(offset, offset + 12).joinToString("") { "%02x".format(it) }
            assertTrue("Duplicate IV detected for chunk $i", ivs.add(ivHex))
        }
        assertEquals(outcome.chunkCount, ivs.size)

        // Verify full sequential streaming authentication + SHA-256
        val verified = cryptoManager.verifyEncryptedFileWithKey(
            secretKey = testKey,
            file = encryptedFile,
            expectedPlaintextBytes = outcome.plaintextBytes,
            expectedSha256Hex = outcome.plaintextSha256Hex
        )
        assertTrue(verified.verified)
        assertEquals(outcome.plaintextSha256Hex, verified.sha256Hex)

        // Verify chunk-by-chunk decrypted bytes via reusable DecryptSession match original bit-for-bit
        val reconstructed = ByteArray(plaintext.size)
        var cursor = 0
        cryptoManager.openDecryptSessionWithKey(testKey, encryptedFile).use { session ->
            for (i in 0 until session.header.chunkCount) {
                val chunk = session.decryptChunk(i)
                System.arraycopy(chunk, 0, reconstructed, cursor, chunk.size)
                cursor += chunk.size
            }
        }
        assertArrayEquals(plaintext, reconstructed)
    }

    @Test
    fun encryption_detectsCiphertextTamper_ivTamper_dekTamper_chunkSwap_wrongKey_andTruncation() {
        val plaintext = generateDeterministicMedia(140 * 1024) // 3 chunks
        val source = File(tempRoot, "valid.ovault")
        val outcome = cryptoManager.encryptStreamWithKey(
            secretKey = testKey,
            inputStream = ByteArrayInputStream(plaintext),
            destFile = source,
            expectedSizeBytes = plaintext.size.toLong()
        )
        val dataStart = cryptoManager.readHeader(source).dataOffset.toInt()

        // 1. Single-bit ciphertext tamper -> AEADBadTagException
        val bitFlip = File(tempRoot, "bitflip.ovault")
        val bitFlipBytes = source.readBytes()
        bitFlipBytes[dataStart + 20] =
            (bitFlipBytes[dataStart + 20].toInt() xor 0x01).toByte()
        bitFlip.writeBytes(bitFlipBytes)
        try {
            cryptoManager.verifyEncryptedFileWithKey(testKey, bitFlip, outcome.plaintextBytes, outcome.plaintextSha256Hex)
            fail("Expected AEADBadTagException on tampered ciphertext")
        } catch (_: AEADBadTagException) { /* expected */ }

        // 2. Single-bit IV tamper -> AEADBadTagException
        val ivFlip = File(tempRoot, "ivflip.ovault")
        val ivFlipBytes = source.readBytes()
        ivFlipBytes[dataStart + 3] =
            (ivFlipBytes[dataStart + 3].toInt() xor 0x80).toByte()
        ivFlip.writeBytes(ivFlipBytes)
        try {
            cryptoManager.verifyEncryptedFileWithKey(testKey, ivFlip, outcome.plaintextBytes, outcome.plaintextSha256Hex)
            fail("Expected AEADBadTagException on tampered IV")
        } catch (_: AEADBadTagException) { /* expected */ }

        // 3. Wrapped DEK header tamper -> AEADBadTagException
        val dekFlip = File(tempRoot, "dekflip.ovault")
        val dekFlipBytes = source.readBytes()
        dekFlipBytes[KeystoreCryptoManager.HEADER_SIZE + 20] =
            (dekFlipBytes[KeystoreCryptoManager.HEADER_SIZE + 20].toInt() xor 0x40).toByte()
        dekFlip.writeBytes(dekFlipBytes)
        try {
            cryptoManager.verifyEncryptedFileWithKey(testKey, dekFlip, outcome.plaintextBytes, outcome.plaintextSha256Hex)
            fail("Expected AEADBadTagException on tampered wrapped DEK")
        } catch (_: AEADBadTagException) { /* expected */ }

        // 4. Chunk-swap (AAD chunk index protection) -> AEADBadTagException
        val swapped = File(tempRoot, "swapped.ovault")
        val swappedBytes = source.readBytes()
        val frameLen = outcome.chunkSize + 12 + 16
        val f0Start = dataStart
        val f1Start = f0Start + frameLen
        val frame0 = swappedBytes.copyOfRange(f0Start, f0Start + frameLen)
        val frame1 = swappedBytes.copyOfRange(f1Start, f1Start + frameLen)
        System.arraycopy(frame1, 0, swappedBytes, f0Start, frameLen)
        System.arraycopy(frame0, 0, swappedBytes, f1Start, frameLen)
        swapped.writeBytes(swappedBytes)
        try {
            cryptoManager.verifyEncryptedFileWithKey(testKey, swapped, outcome.plaintextBytes, outcome.plaintextSha256Hex)
            fail("Expected AEADBadTagException on swapped chunks (AAD protection)")
        } catch (_: AEADBadTagException) { /* expected */ }

        // 5. Wrong key -> AEADBadTagException
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        try {
            cryptoManager.verifyEncryptedFileWithKey(otherKey, source, outcome.plaintextBytes, outcome.plaintextSha256Hex)
            fail("Expected AEADBadTagException with wrong key")
        } catch (_: AEADBadTagException) { /* expected */ }

        // 6. Truncated file -> IllegalArgumentException
        val truncated = File(tempRoot, "truncated.ovault")
        truncated.writeBytes(source.readBytes().copyOf(source.length().toInt() - 10))
        try {
            cryptoManager.verifyEncryptedFileWithKey(testKey, truncated, outcome.plaintextBytes, outcome.plaintextSha256Hex)
            fail("Expected IllegalArgumentException on truncated container")
        } catch (_: IllegalArgumentException) { /* expected */ }
    }

    @Test
    fun encryption_v2Envelope_largeVideoStreamAndSessionReuse() {
        // 32 MB synthetic video exercises the bounded multi-core parallel encrypt & verify pipelines
        val plaintext = generateDeterministicMedia(32 * 1024 * 1024)
        val encryptedFile = File(tempRoot, "large_video.ovault")

        val encStartNs = System.nanoTime()
        val outcome = cryptoManager.encryptStreamWithKey(
            secretKey = testKey,
            inputStream = ByteArrayInputStream(plaintext),
            destFile = encryptedFile,
            expectedSizeBytes = plaintext.size.toLong(),
            syncToDisk = false
        )
        val encMs = (System.nanoTime() - encStartNs) / 1_000_000.0
        val encMbPerSec = (plaintext.size / (1024.0 * 1024.0)) / (encMs / 1000.0)
        assertEquals(KeystoreCryptoManager.FORMAT_VERSION_V2, outcome.formatVersion)
        assertEquals(KeystoreCryptoManager.CHUNK_MEDIUM, outcome.chunkSize)

        val verStartNs = System.nanoTime()
        val verified = cryptoManager.verifyEncryptedFileWithKey(
            secretKey = testKey,
            file = encryptedFile,
            expectedPlaintextBytes = plaintext.size.toLong(),
            expectedSha256Hex = outcome.plaintextSha256Hex
        )
        val verMs = (System.nanoTime() - verStartNs) / 1_000_000.0
        val verMbPerSec = (plaintext.size / (1024.0 * 1024.0)) / (verMs / 1000.0)
        assertTrue(verified.verified)
        println(String.format("PARALLEL_BENCH: encrypt=%.1f MB/s (%.1f ms) verify=%.1f MB/s (%.1f ms)", encMbPerSec, encMs, verMbPerSec, verMs))

        val scratch = ByteArray(outcome.chunkSize)
        var offset = 0
        cryptoManager.openDecryptSessionWithKey(testKey, encryptedFile).use { session ->
            for (i in 0 until session.header.chunkCount) {
                val n = session.decryptChunkInto(i, scratch)
                for (j in 0 until n) {
                    if (scratch[j] != plaintext[offset + j]) {
                        fail("Mismatch at byte ${offset + j}")
                    }
                }
                offset += n
            }
        }
        assertEquals(plaintext.size, offset)
    }

    @Test
    fun encryption_v1LegacyContainer_remainsReadableAndVerifiable() {
        val plaintext = generateDeterministicMedia(100 * 1024) // 2 chunks of 64 KB
        val chunkSize = KeystoreCryptoManager.CHUNK_SMALL
        val chunkCount = 2
        val legacyFile = File(tempRoot, "legacy_v1.ovault")

        val dos = java.io.DataOutputStream(legacyFile.outputStream().buffered())
        dos.use {
            it.write("OVLT".toByteArray(Charsets.US_ASCII))
            it.writeInt(KeystoreCryptoManager.FORMAT_VERSION_V1)
            it.writeInt(chunkSize)
            it.writeLong(plaintext.size.toLong())
            it.writeInt(chunkCount)

            var pos = 0
            for (i in 0 until chunkCount) {
                val len = minOf(chunkSize, plaintext.size - pos)
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                val iv = ByteArray(12) { (i * 13 + it + 1).toByte() }
                cipher.init(
                    javax.crypto.Cipher.ENCRYPT_MODE,
                    testKey,
                    javax.crypto.spec.GCMParameterSpec(128, iv)
                )
                val aad = java.nio.ByteBuffer.allocate(4).putInt(i).array()
                cipher.updateAAD(aad)
                val ct = cipher.doFinal(plaintext, pos, len)
                it.write(iv)
                it.write(ct)
                pos += len
            }
        }

        val header = cryptoManager.readHeader(legacyFile)
        assertEquals(KeystoreCryptoManager.FORMAT_VERSION_V1, header.version)
        assertEquals(KeystoreCryptoManager.HEADER_SIZE.toLong(), header.dataOffset)

        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(plaintext)
            .joinToString("") { "%02x".format(it) }
        val verified = cryptoManager.verifyEncryptedFileWithKey(
            secretKey = testKey,
            file = legacyFile,
            expectedPlaintextBytes = plaintext.size.toLong(),
            expectedSha256Hex = expectedSha
        )
        assertTrue(verified.verified)

        val reconstructed = ByteArray(plaintext.size)
        var cursor = 0
        cryptoManager.openDecryptSessionWithKey(testKey, legacyFile).use { session ->
            for (i in 0 until session.header.chunkCount) {
                val chunk = session.decryptChunk(i)
                System.arraycopy(chunk, 0, reconstructed, cursor, chunk.size)
                cursor += chunk.size
            }
        }
        assertArrayEquals(plaintext, reconstructed)
    }

    @Test
    fun encryption_cancelledMidStream_cleansPartialOutputAndTmp() {
        val plaintext = generateDeterministicMedia(200 * 1024)
        val destFile = File(tempRoot, "cancelled.ovault")
        var calls = 0

        try {
            cryptoManager.encryptStreamWithKey(
                secretKey = testKey,
                inputStream = ByteArrayInputStream(plaintext),
                destFile = destFile,
                expectedSizeBytes = plaintext.size.toLong(),
                isCancelled = {
                    calls++
                    calls >= 2
                }
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) { /* expected */ }

        assertFalse("Cancelled destination file must be removed", destFile.exists())
        assertFalse("Cancelled .tmp file must be removed", File(tempRoot, "${destFile.name}.tmp").exists())
    }

    @Test
    fun encryptedMediaDataSource_blocksAccessOutsideAllowedVaultDir() {
        val vaultDir = File(tempRoot, "vault_media").apply { mkdirs() }
        val outsideFile = File(tempRoot, "outside_secret.ovault").apply { writeBytes(ByteArray(64)) }
        val dataSource = EncryptedMediaDataSource(cryptoManager, allowedBaseDir = vaultDir)

        try {
            dataSource.open(DataSpec(Uri.fromFile(outsideFile)))
            fail("Expected IOException blocking access outside vault directory")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("outside private vault") == true)
        } finally {
            dataSource.close()
        }
    }

    @Test
    fun roomDatabase_migration1To2_andDuplicateSha256Query() = runBlocking {
        val dbFile = File(tempRoot, "migration_test.db")
        val callback = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `vault_media` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `display_name` TEXT NOT NULL,
                        `mime_type` TEXT NOT NULL,
                        `media_type` TEXT NOT NULL,
                        `size_bytes` INTEGER NOT NULL,
                        `duration_ms` INTEGER NOT NULL,
                        `width` INTEGER NOT NULL,
                        `height` INTEGER NOT NULL,
                        `date_added_ms` INTEGER NOT NULL,
                        `encrypted_file_path` TEXT NOT NULL,
                        `encrypted_thumb_path` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_vault_media_media_type_date_added_ms` ON `vault_media` (`media_type`, `date_added_ms`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_vault_media_display_name` ON `vault_media` (`display_name`)")
                db.insert("vault_media", SQLiteDatabase.CONFLICT_ABORT, ContentValues().apply {
                    put("display_name", "legacy_photo.jpg")
                    put("mime_type", "image/jpeg")
                    put("media_type", MediaType.PHOTO.name)
                    put("size_bytes", 50_000L)
                    put("duration_ms", 0L)
                    put("width", 1280)
                    put("height", 720)
                    put("date_added_ms", 1_650_000_000_000L)
                    put("encrypted_file_path", "/files/vault_media/legacy.ovault")
                    put("encrypted_thumb_path", "/files/vault_thumbs/legacy.othumb")
                })
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(callback)
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

        // Re-open with Room v3 + real MIGRATION_1_2 + MIGRATION_2_3
        val migratedDb = Room.databaseBuilder(context, VaultDatabase::class.java, dbFile.absolutePath)
            .addMigrations(VaultDatabase.MIGRATION_1_2, VaultDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = migratedDb.vaultMediaDao()
            val legacyItem = dao.getById(1L)
            assertEquals("legacy_photo.jpg", legacyItem?.displayName)
            assertEquals("AES-256-GCM", legacyItem?.encryptionAlgo)
            assertEquals(false, legacyItem?.isVerified)
            assertEquals(false, legacyItem?.originalDeleted)
            assertEquals(ImportItemStatus.COMPLETED.name, legacyItem?.importStatus)
            assertEquals("", legacyItem?.originalRelativePath)
            assertEquals("", legacyItem?.originalVolumeName)

            // Cross-session duplicate detection by SHA-256 + original folder path persistence
            assertEquals(0, dao.countBySha256("deadbeef"))
            val insertedId = dao.insertAndVerify(
                VaultMediaEntity(
                    displayName = "dup.jpg",
                    mimeType = "image/jpeg",
                    mediaType = MediaType.PHOTO.name,
                    sizeBytes = 100L,
                    durationMs = 0L,
                    width = 10,
                    height = 10,
                    dateAddedMs = 1_700_000_000_000L,
                    encryptedFilePath = "/files/vault_media/dup.ovault",
                    encryptedThumbPath = "",
                    integritySha256 = "deadbeef",
                    isVerified = true,
                    originalRelativePath = "DCIM/Camera/",
                    originalVolumeName = "external_primary"
                )
            )
            val saved = dao.getById(insertedId)
            assertEquals("DCIM/Camera/", saved?.originalRelativePath)
            assertEquals("external_primary", saved?.originalVolumeName)
            assertEquals(1, dao.countBySha256("deadbeef"))
            assertEquals(0, dao.countBySha256(""))
        } finally {
            migratedDb.close()
        }
    }

    @Test
    fun thumbnailCache_zerosBuffersOnRemoveAndClear() {
        val cache = InMemoryThumbnailCache()
        val buf1 = ByteArray(16) { 0x5A }
        val buf2 = ByteArray(16) { 0x3C }

        cache.put(1L, buf1)
        cache.put(2L, buf2)

        cache.remove(1L)
        assertTrue("Removed buffer must be zeroed", buf1.all { it == 0.toByte() })
        assertEquals(0x3C.toByte(), buf2[0])

        cache.clear()
        assertTrue("Cleared buffer must be zeroed", buf2.all { it == 0.toByte() })
    }

    @Test
    fun externalPlaybackManager_reportsMissingExternalPlayerSafely() = runBlocking<Unit> {
        val vaultDir = File(context.filesDir, "vault_media").apply { mkdirs() }
        val fakeEncrypted = File(vaultDir, "sample.ovault").apply { writeBytes(ByteArray(128)) }
        val manager = ExternalPlaybackManager(context, cryptoManager)
        val item = VaultMediaItem(
            id = 99L,
            displayName = "clip.mp4",
            mimeType = "video/mp4",
            mediaType = MediaType.VIDEO,
            sizeBytes = 1024L,
            durationMs = 5_000L,
            width = 1280,
            height = 720,
            dateAddedMs = System.currentTimeMillis(),
            encryptedFilePath = fakeEncrypted.absolutePath,
            encryptedThumbPath = ""
        )

        val result = manager.prepareExternalPlayback(
            item = item,
            isCancelled = { false },
            onProgress = { _, _, _ -> }
        )
        assertTrue(result is ExternalPlaybackManager.PreparationResult.Error)
        val err = result as ExternalPlaybackManager.PreparationResult.Error
        assertEquals("No External Player Found", err.title)
        assertTrue(err.canUseInternalPlayer)
        assertFalse("Temp dir must remain empty when no external player exists", manager.hasActiveTempFiles())
        fakeEncrypted.delete()
    }

    @Test
    fun originalMediaDeleter_rejectsNonMediaStoreAndPreservesUnknown() {
        val deleter = OriginalMediaDeleter(context)
        val target = OriginalMediaDeleter.DeleteTarget(
            originalUri = Uri.parse("content://com.other.provider/file/1"),
            mediaType = MediaType.PHOTO,
            vaultMediaId = 1L
        )
        val result = deleter.prepareDeletion(listOf(target))
        assertTrue(result is OriginalMediaDeleter.DeletePreparationResult.Unavailable)
    }

    @Test
    fun originalMediaDeleter_resolvesPickerAndDocumentsUrisWithoutReadPermission() {
        val deleter = OriginalMediaDeleter(context)

        val videoPickerUri = Uri.parse(
            "content://media/picker/0/com.android.providers.media.photopicker/media/1000012345"
        )
        assertEquals(
            "content://media/external/video/media/1000012345",
            deleter.resolveMediaStoreUri(videoPickerUri, MediaType.VIDEO)?.toString()
        )

        val imageGetContentPickerUri = Uri.parse(
            "content://media/picker_get_content/0/com.android.providers.media.photopicker/media/1000067890"
        )
        assertEquals(
            "content://media/external/images/media/1000067890",
            deleter.resolveMediaStoreUri(imageGetContentPickerUri, MediaType.PHOTO)?.toString()
        )

        val docVideoUri = Uri.parse(
            "content://com.android.providers.media.documents/document/video%3A42"
        )
        assertEquals(
            "content://media/external/video/media/42",
            deleter.resolveMediaStoreUri(docVideoUri, MediaType.VIDEO)?.toString()
        )

        val docImageUri = Uri.parse(
            "content://com.android.providers.media.documents/document/image%3A99"
        )
        assertEquals(
            "content://media/external/images/media/99",
            deleter.resolveMediaStoreUri(docImageUri, MediaType.PHOTO)?.toString()
        )
    }

    @Test
    fun originalMediaDeleter_rejectsCloudPickerUrisAndNeverFalselyVerifiesDeletion() {
        val deleter = OriginalMediaDeleter(context)

        val cloudUri = Uri.parse(
            "content://media/picker/0/com.google.android.apps.photos.cloudpicker/media/AF1QipAbc123"
        )
        assertEquals(null, deleter.resolveMediaStoreUri(cloudUri, MediaType.VIDEO))

        val cloudNumericUri = Uri.parse(
            "content://media/picker/0/com.google.android.apps.photos.cloudpicker/media/123456"
        )
        assertEquals(null, deleter.resolveMediaStoreUri(cloudNumericUri, MediaType.PHOTO))

        val target = OriginalMediaDeleter.DeleteTarget(
            originalUri = cloudUri,
            mediaType = MediaType.VIDEO,
            vaultMediaId = 7L
        )
        val (deleted, stillPresent) = deleter.verifyDeleted(listOf(target), userApproved = true)
        assertTrue("Unresolvable cloud URI must never be marked deleted", deleted.isEmpty())
        assertTrue(cloudUri in stillPresent)
    }

    @Test
    fun fileProvider_isPrivateNotExported() {
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PROVIDERS
        )
        val provider = pkgInfo.providers?.find {
            it.authority == "${context.packageName}.external_playback_provider"
        }
        assertTrue("Expected external playback FileProvider", provider != null)
        assertFalse("FileProvider must never be exported", provider!!.exported)
        assertTrue("FileProvider must grant temporary URI permissions", provider.grantUriPermissions)
        assertNotEquals(0, context.applicationInfo.minSdkVersion)
    }

    @Test
    fun mediaRestorer_normalizesPathsSanitizesNamesAndExtractsRelativeFolder() {
        // Traversal segments and backslashes are stripped safely
        assertEquals("DCIM/Camera/", MediaRestorer.normalizeRelativePath("/DCIM\\../Camera/"))
        assertEquals("Movies/Telegram/", MediaRestorer.normalizeRelativePath("Movies/Telegram"))
        assertEquals("", MediaRestorer.normalizeRelativePath("   /../../  "))

        // Full storage paths map cleanly to MediaStore RELATIVE_PATH values
        assertEquals(
            "DCIM/Camera/",
            MediaRestorer.relativePathFromAbsolutePath("/storage/emulated/0/DCIM/Camera/IMG_2026.jpg")
        )
        assertEquals(
            "Movies/",
            MediaRestorer.relativePathFromAbsolutePath("/storage/ABCD-1234/Movies/Clip.mp4")
        )
        assertEquals(
            "Pictures/Screenshots/",
            MediaRestorer.relativePathFromAbsolutePath("/sdcard/Pictures/Screenshots/shot.png")
        )

        // Illegal filename characters replaced while preserving real original names and extensions
        assertEquals(
            "Holiday_2026_01.mp4",
            MediaRestorer.sanitizeRestoreFileName("Holiday:2026/01.mp4", "video/mp4", MediaType.VIDEO)
        )
        assertEquals(
            "VID_20261230_120000.mkv",
            MediaRestorer.sanitizeRestoreFileName("VID_20261230_120000.mkv", "video/x-matroska", MediaType.VIDEO)
        )
        val fallbackPhoto = MediaRestorer.sanitizeRestoreFileName("   ", "image/jpeg", MediaType.PHOTO)
        assertTrue(fallbackPhoto.startsWith("restored_") && fallbackPhoto.endsWith(".jpg"))
    }
}

package com.example.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.example.data.local.dao.VaultMediaDao
import com.example.data.local.entity.VaultMediaEntity
import com.example.data.security.InMemoryThumbnailCache
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.MediaFormatValidator
import com.example.data.security.MediaRestorer
import com.example.data.security.OriginalMediaDeleter
import com.example.domain.model.ImportItemStatus
import com.example.domain.model.MediaType
import com.example.domain.model.PendingImportItem
import com.example.domain.model.SortOption
import com.example.domain.model.VaultMediaItem
import com.example.domain.model.VaultStats
import com.example.domain.repository.VaultRepository
import com.example.domain.repository.VerifiedImportRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.max

class VaultRepositoryImpl(
    private val context: Context,
    private val dao: VaultMediaDao,
    private val cryptoManager: KeystoreCryptoManager,
    private val thumbnailCache: InMemoryThumbnailCache
) : VaultRepository {

    private val mediaRestorer = MediaRestorer(context, cryptoManager)

    private val mediaDir: File = File(context.filesDir, "vault_media").apply {
        mkdirs()
        File(this, ".nomedia").apply { if (!exists()) createNewFile() }
    }

    private val thumbsDir: File = File(context.filesDir, "vault_thumbs").apply {
        mkdirs()
        File(this, ".nomedia").apply { if (!exists()) createNewFile() }
    }

    override fun observeMedia(
        mediaType: MediaType,
        query: String,
        sortOption: SortOption
    ): Flow<List<VaultMediaItem>> {
        val cleanQuery = query.trim()
        val flow = when (sortOption) {
            SortOption.DATE -> dao.observeByTypeSortedDate(mediaType.name, cleanQuery)
            SortOption.NAME -> dao.observeByTypeSortedName(mediaType.name, cleanQuery)
            SortOption.SIZE -> dao.observeByTypeSortedSize(mediaType.name, cleanQuery)
        }
        return flow.map { list -> list.map { it.toDomain() } }
    }

    override fun observeAllMedia(sortOption: SortOption): Flow<List<VaultMediaItem>> {
        val flow = when (sortOption) {
            SortOption.DATE -> dao.observeAllByDate()
            SortOption.NAME -> dao.observeAllByName()
            SortOption.SIZE -> dao.observeAllBySize()
        }
        return flow.map { list -> list.map { it.toDomain() } }
    }

    override fun observeStats(): Flow<VaultStats> {
        return dao.observeAllByDate().map { entities ->
            var photos = 0
            var videos = 0
            var totalBytes = 0L
            for (entity in entities) {
                if (entity.mediaType == MediaType.PHOTO.name) photos++ else videos++
                totalBytes += entity.sizeBytes
            }
            VaultStats(
                photoCount = photos,
                videoCount = videos,
                totalSizeBytes = totalBytes
            )
        }
    }

    override suspend fun getMediaById(id: Long): VaultMediaItem? = withContext(Dispatchers.IO) {
        dao.getById(id)?.toDomain()
    }

    override suspend fun inspectSelectedUris(uris: List<Uri>): List<PendingImportItem> =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            coroutineScope {
                uris.map { uri ->
                    async {
                    val (resolvedName, resolvedSize) = queryDisplayNameAndSize(resolver, uri)
                    var displayName = resolvedName
                    var sizeBytes = resolvedSize

                    val rawMime = runCatching { resolver.getType(uri) }.getOrNull()
                    val validated = MediaFormatValidator.validate(rawMime, displayName)
                        ?: return@async null

                    // On Android 13–16, Photo Picker may mask DISPLAY_NAME to a numeric ID (e.g. 1000012345.mp4)
                    // or leave it blank. Resolve canonical MediaStore / document metadata without extra permissions.
                    if (displayName.isBlank() || isMaskedPickerDisplayName(displayName)) {
                        val (canonicalName, canonicalSize) = queryCanonicalMediaStoreName(
                            resolver = resolver,
                            originalUri = uri,
                            mediaType = validated.mediaType,
                            mimeType = validated.normalizedMimeType
                        )
                        if (canonicalName.isNotBlank() && !isMaskedPickerDisplayName(canonicalName)) {
                            displayName = canonicalName
                        }
                        if (sizeBytes <= 0L && canonicalSize > 0L) {
                            sizeBytes = canonicalSize
                        }
                    }

                    if (displayName.isBlank() || isMaskedPickerDisplayName(displayName)) {
                        val fromSegment = extractFilenameFromUri(uri)
                        if (fromSegment.isNotBlank() && !isMaskedPickerDisplayName(fromSegment)) {
                            displayName = fromSegment
                        }
                    }

                    var durationMs = 0L
                    var width = 0
                    var height = 0

                    if (validated.mediaType == MediaType.VIDEO) {
                        val retriever = MediaMetadataRetriever()
                        try {
                            retriever.setDataSource(context, uri)
                            durationMs = retriever
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                ?.toLongOrNull() ?: 0L
                            width = retriever
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                                ?.toIntOrNull() ?: 0
                            height = retriever
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                                ?.toIntOrNull() ?: 0
                            if (displayName.isBlank() || isMaskedPickerDisplayName(displayName)) {
                                val metaTitle = retriever
                                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                                    ?.trim()
                                if (!metaTitle.isNullOrBlank() && !isMaskedPickerDisplayName(metaTitle)) {
                                    val ext = extensionForMime(validated.normalizedMimeType)
                                    displayName = if (metaTitle.contains('.')) metaTitle else "$metaTitle.$ext"
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { retriever.release() }
                        }
                    } else {
                        try {
                            resolver.openInputStream(uri)?.use { stream ->
                                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeStream(stream, null, opts)
                                width = opts.outWidth.coerceAtLeast(0)
                                height = opts.outHeight.coerceAtLeast(0)
                            }
                        } catch (_: Throwable) {
                        }
                    }

                    if (displayName.isBlank()) {
                        val ext = extensionForMime(validated.normalizedMimeType)
                        val prefix = if (validated.mediaType == MediaType.PHOTO) "IMG" else "VID"
                        displayName = "${prefix}_${System.currentTimeMillis() % 100000}.$ext"
                    }

                    val (originRelPath, originVolume) = queryOriginalStoragePath(
                        resolver = resolver,
                        originalUri = uri,
                        mediaType = validated.mediaType
                    )

                    PendingImportItem(
                        uri = uri,
                        displayName = sanitizeDisplayName(displayName),
                        mimeType = validated.normalizedMimeType,
                        mediaType = validated.mediaType,
                        sizeBytes = sizeBytes,
                        durationMs = durationMs,
                        width = width,
                        height = height,
                        selected = true,
                        status = ImportItemStatus.WAITING,
                        progress = 0f,
                        originalRelativePath = originRelPath,
                        originalVolumeName = originVolume
                    )
                    }
                }.awaitAll().filterNotNull()
            }
        }

    /**
     * Full verified streaming pipeline for a single photo/video:
     *   1. Re-validate MIME/format strictly (blocks audio/docs).
     *   2. Create unique isolated encrypted output paths.
     *   3. Stream source bytes -> adaptive AES-256-GCM encryption -> fsync & close.
     *   4. Authenticate EVERY encrypted chunk + verify recomputed SHA-256 digest.
     *   5. Encrypt private thumbnail in memory (zero plaintext temp files).
     *   6. Transactionally persist verified metadata into Room database.
     *   7. On any error or cancel, purge incomplete outputs and leave original untouched.
     */
    override suspend fun importAndVerifySingleItem(
        item: PendingImportItem,
        isCancelled: () -> Boolean,
        onProgress: (status: ImportItemStatus, progress: Float, bytesProcessed: Long) -> Unit
    ): Result<VerifiedImportRecord> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val uuid = UUID.randomUUID().toString()
        val encryptedMediaFile = File(mediaDir, "$uuid.ovault")
        val encryptedThumbFile = File(thumbsDir, "$uuid.othumb")

        try {
            if (isCancelled()) throw CancellationException("Import cancelled")

            // Step 1: Validate MIME type & format strictly
            onProgress(ImportItemStatus.IMPORTING, 0.02f, 0L)
            val rawMime = resolver.getType(item.uri) ?: item.mimeType
            val validated = MediaFormatValidator.validate(rawMime, item.displayName)
                ?: throw IllegalArgumentException("Unsupported format. Only photos and videos are allowed.")

            // Step 2: Fast envelope stream encryption with adaptive chunk size (0.05 -> 0.72)
            onProgress(ImportItemStatus.ENCRYPTING, 0.05f, 0L)
            var lastEncryptUiMs = 0L
            val outcome = resolver.openInputStream(item.uri)?.use { input ->
                cryptoManager.encryptStreamToFile(
                    inputStream = input,
                    destFile = encryptedMediaFile,
                    expectedSizeBytes = item.sizeBytes,
                    syncToDisk = true,
                    isCancelled = isCancelled,
                    onBytesProcessed = { written, expected ->
                        val now = System.currentTimeMillis()
                        val isFinal = expected > 0L && written >= expected
                        if (isFinal || now - lastEncryptUiMs >= 50L) {
                            lastEncryptUiMs = now
                            val fraction = if (expected > 0L) {
                                (written.toFloat() / expected.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0.5f
                            }
                            onProgress(
                                ImportItemStatus.ENCRYPTING,
                                0.05f + fraction * 0.67f,
                                written
                            )
                        }
                    }
                )
            } ?: throw IllegalStateException("Cannot open source media stream")

            // Step 3: Full sequential cryptographic integrity verification (0.72 -> 0.94)
            if (isCancelled()) throw CancellationException("Import cancelled")
            onProgress(ImportItemStatus.VERIFYING, 0.72f, outcome.plaintextBytes)

            var lastVerifyUiMs = 0L
            val verification = cryptoManager.verifyEncryptedFile(
                file = encryptedMediaFile,
                expectedPlaintextBytes = outcome.plaintextBytes,
                expectedSha256Hex = outcome.plaintextSha256Hex,
                isCancelled = isCancelled,
                onBytesVerified = { verifiedBytes, total ->
                    val now = System.currentTimeMillis()
                    val isFinal = total > 0L && verifiedBytes >= total
                    if (isFinal || now - lastVerifyUiMs >= 50L) {
                        lastVerifyUiMs = now
                        val fraction = if (total > 0L) {
                            (verifiedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        } else {
                            1f
                        }
                        onProgress(
                            ImportItemStatus.VERIFYING,
                            0.72f + fraction * 0.22f,
                            verifiedBytes
                        )
                    }
                }
            )
            require(verification.verified) { "Encrypted file failed integrity verification" }

            // Duplicate check: avoid storing redundant encrypted copies or deleting originals for duplicates
            if (dao.countBySha256(verification.sha256Hex) > 0) {
                throw IllegalStateException("Already encrypted in vault (duplicate skipped). Original preserved.")
            }

            // Step 4: Generate & encrypt private thumbnail strictly in RAM (never plaintext on disk)
            // Replaceable cache artifact skips redundant fsync/read-back (auto-regenerates if missing).
            if (isCancelled()) throw CancellationException("Import cancelled")
            val thumbBytes = generateThumbnailBytes(item.uri, validated.mediaType)
            var thumbPath = ""
            if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                val thumbWritten = runCatching {
                    cryptoManager.encryptBytesToFile(
                        plaintext = thumbBytes,
                        destFile = encryptedThumbFile,
                        syncToDisk = false
                    )
                }.isSuccess
                if (thumbWritten && encryptedThumbFile.exists() && encryptedThumbFile.length() > 0L) {
                    thumbPath = encryptedThumbFile.absolutePath
                } else {
                    encryptedThumbFile.delete()
                }
            }

            // Step 5: Persist verified record transactionally in Room
            val entity = VaultMediaEntity(
                displayName = item.displayName,
                mimeType = validated.normalizedMimeType,
                mediaType = validated.mediaType.name,
                sizeBytes = outcome.plaintextBytes,
                durationMs = item.durationMs,
                width = item.width,
                height = item.height,
                dateAddedMs = System.currentTimeMillis(),
                encryptedFilePath = encryptedMediaFile.absolutePath,
                encryptedThumbPath = thumbPath,
                encryptionAlgo = outcome.algorithm,
                keyAlias = outcome.keyAlias,
                chunkSizeBytes = outcome.chunkSize,
                integritySha256 = verification.sha256Hex,
                isVerified = true,
                originalDeleted = false,
                importStatus = ImportItemStatus.WAITING_DELETION_APPROVAL.name,
                originalRelativePath = item.originalRelativePath,
                originalVolumeName = item.originalVolumeName
            )
            val newId = dao.insertAndVerify(entity)
            if (thumbBytes != null && thumbBytes.isNotEmpty() && thumbPath.isNotEmpty()) {
                thumbnailCache.put(newId, thumbBytes)
            }

            onProgress(
                ImportItemStatus.WAITING_DELETION_APPROVAL,
                0.96f,
                outcome.plaintextBytes
            )

            Result.success(
                VerifiedImportRecord(
                    vaultMediaId = newId,
                    encryptedBytes = outcome.encryptedFileBytes,
                    plaintextBytes = outcome.plaintextBytes,
                    sha256Hex = verification.sha256Hex
                )
            )
        } catch (ce: CancellationException) {
            cleanupIncompleteFiles(encryptedMediaFile, encryptedThumbFile)
            throw ce
        } catch (t: Throwable) {
            cleanupIncompleteFiles(encryptedMediaFile, encryptedThumbFile)
            Result.failure(t)
        }
    }

    override suspend fun markOriginalDeletionStatus(
        vaultMediaIds: List<Long>,
        originalDeleted: Boolean,
        finalStatus: ImportItemStatus
    ) = withContext(Dispatchers.IO) {
        if (vaultMediaIds.isEmpty()) return@withContext
        dao.updateDeletionBatch(
            ids = vaultMediaIds,
            originalDeleted = originalDeleted,
            importStatus = finalStatus.name
        )
    }

    override suspend fun verifyStoredItemIntegrity(item: VaultMediaItem): Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatching {
                val file = safeChildFile(mediaDir, item.encryptedFilePath)
                    ?: throw IllegalStateException("Encrypted file outside vault boundary")
                val verification = cryptoManager.verifyEncryptedFile(
                    file = file,
                    expectedPlaintextBytes = item.sizeBytes,
                    expectedSha256Hex = item.integritySha256
                )
                dao.updateVerificationStatus(
                    id = item.id,
                    isVerified = verification.verified,
                    sha256Hex = verification.sha256Hex,
                    importStatus = item.importStatus
                )
                verification.verified
            }
        }

    override suspend fun deleteMedia(item: VaultMediaItem): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                thumbnailCache.remove(item.id)
                safeChildFile(mediaDir, item.encryptedFilePath)?.takeIf { it.exists() }?.delete()
                if (item.encryptedThumbPath.isNotEmpty()) {
                    safeChildFile(thumbsDir, item.encryptedThumbPath)?.takeIf { it.exists() }?.delete()
                }
                dao.deleteById(item.id)
            }
        }

    override suspend fun restoreMedia(
        item: VaultMediaItem,
        removeFromVault: Boolean
    ): MediaRestorer.RestoreResult {
        val result = mediaRestorer.restoreToOriginalLocation(item, mediaDir)
        if (result is MediaRestorer.RestoreResult.Success && removeFromVault) {
            deleteMedia(item)
        }
        return result
    }

    override suspend fun getDecryptedThumbnail(item: VaultMediaItem): ByteArray? =
        withContext(Dispatchers.IO) {
            // 1. Check fast volatile RAM cache first (never regenerates unchanged thumbnails)
            thumbnailCache.get(item.id)?.let { return@withContext it }

            // 2. Check encrypted private disk cache (.othumb)
            if (item.encryptedThumbPath.isNotBlank()) {
                val thumbFile = safeChildFile(thumbsDir, item.encryptedThumbPath)
                if (thumbFile != null && thumbFile.exists()) {
                    val decrypted = runCatching { cryptoManager.decryptFileToBytes(thumbFile) }.getOrNull()
                    if (decrypted != null && decrypted.isNotEmpty()) {
                        thumbnailCache.put(item.id, decrypted)
                        return@withContext decrypted
                    }
                }
            }

            // 3. Fallback: regenerate from encrypted media by decrypting only minimal needed data
            val mediaFile = safeChildFile(mediaDir, item.encryptedFilePath) ?: return@withContext null
            if (!mediaFile.exists()) return@withContext null
            val regenerated = regenerateEncryptedThumbnail(item, mediaFile) ?: return@withContext null
            thumbnailCache.put(item.id, regenerated)
            regenerated
        }

    private suspend fun regenerateEncryptedThumbnail(
        item: VaultMediaItem,
        encryptedMediaFile: File
    ): ByteArray? {
        val bitmap: Bitmap = when (item.mediaType) {
            MediaType.VIDEO -> {
                val retriever = MediaMetadataRetriever()
                try {
                    val dataSource = com.example.data.security.EncryptedRandomAccessMediaDataSource(
                        encryptedMediaFile,
                        cryptoManager
                    )
                    dataSource.use { ds ->
                        retriever.setDataSource(ds)
                        val frame = retriever.getFrameAtTime(
                            1_000_000L,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                        ) ?: retriever.frameAtTime
                        frame?.let { scaleDown(it, 480) }
                    }
                } catch (_: Throwable) {
                    null
                } finally {
                    runCatching { retriever.release() }
                }
            }

            MediaType.PHOTO -> {
                val plain = runCatching { cryptoManager.decryptFileToBytes(encryptedMediaFile) }.getOrNull()
                    ?: return null
                try {
                    com.example.data.security.VaultImageDecoder.decodeSampledBitmap(plain, 480)
                } finally {
                    plain.fill(0)
                }
            }
        } ?: return null

        val jpegBytes = try {
            ByteArrayOutputStream().use { baos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                baos.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }

        val thumbFile = if (item.encryptedThumbPath.isNotBlank()) {
            safeChildFile(thumbsDir, item.encryptedThumbPath)
                ?: File(thumbsDir, "${UUID.randomUUID()}.othumb")
        } else {
            File(thumbsDir, "${UUID.randomUUID()}.othumb")
        }
        runCatching {
            cryptoManager.encryptBytesToFile(jpegBytes, thumbFile, syncToDisk = false)
            dao.updateThumbPath(item.id, thumbFile.absolutePath)
        }
        return jpegBytes
    }

    override suspend fun getDecryptedMediaBytes(item: VaultMediaItem): ByteArray? =
        withContext(Dispatchers.IO) {
            val mediaFile = safeChildFile(mediaDir, item.encryptedFilePath) ?: return@withContext null
            if (!mediaFile.exists()) return@withContext null
            runCatching {
                cryptoManager.decryptFileToBytes(mediaFile)
            }.getOrNull()
        }

    override fun clearMemoryCaches() {
        thumbnailCache.clear()
    }

    override suspend fun eraseAllVaultData() = withContext(Dispatchers.IO) {
        thumbnailCache.clear()
        runCatching {
            mediaDir.listFiles()?.forEach { file ->
                if (file.name != ".nomedia") {
                    file.delete()
                }
            }
        }
        runCatching {
            thumbsDir.listFiles()?.forEach { file ->
                if (file.name != ".nomedia") {
                    file.delete()
                }
            }
        }
        runCatching { dao.deleteAll() }
        cryptoManager.destroyMasterKey()
        // Keep .nomedia markers present so vault directories remain excluded from MediaStore.
        runCatching { File(mediaDir, ".nomedia").apply { if (!exists()) createNewFile() } }
        runCatching { File(thumbsDir, ".nomedia").apply { if (!exists()) createNewFile() } }
        Unit
    }

    private fun cleanupIncompleteFiles(vararg files: File) {
        files.forEach { file ->
            runCatching {
                if (file.exists()) file.delete()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun safeChildFile(baseDir: File, path: String): File? {
        if (path.isBlank()) return null
        val canonicalBase = baseDir.canonicalPath + File.separator
        val candidate = File(path)
        val canonicalCandidate = candidate.canonicalPath
        return if (canonicalCandidate.startsWith(canonicalBase)) candidate else null
    }

    private fun sanitizeDisplayName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").trim()
        return cleaned.ifBlank { "media_${System.currentTimeMillis()}" }.take(120)
    }

    private fun queryDisplayNameAndSize(
        resolver: android.content.ContentResolver,
        uri: Uri
    ): Pair<String, Long> {
        var displayName = ""
        var sizeBytes = 0L
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx).orEmpty().trim()
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    }
                }
            }
        }
        return displayName to sizeBytes
    }

    private fun queryCanonicalMediaStoreName(
        resolver: android.content.ContentResolver,
        originalUri: Uri,
        mediaType: MediaType,
        mimeType: String
    ): Pair<String, Long> {
        val canonicalUri = OriginalMediaDeleter(context).resolveMediaStoreUri(originalUri, mediaType)
            ?: return "" to 0L
        if (canonicalUri == originalUri) return "" to 0L
        var bestName = ""
        var sizeBytes = 0L
        runCatching {
            resolver.query(
                canonicalUri,
                arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.TITLE,
                    MediaStore.MediaColumns.SIZE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val displayIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val titleIdx = cursor.getColumnIndex(MediaStore.MediaColumns.TITLE)
                    val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val rawDisplay = if (displayIdx >= 0 && !cursor.isNull(displayIdx)) {
                        cursor.getString(displayIdx).orEmpty().trim()
                    } else ""
                    val rawTitle = if (titleIdx >= 0 && !cursor.isNull(titleIdx)) {
                        cursor.getString(titleIdx).orEmpty().trim()
                    } else ""
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    }
                    bestName = when {
                        rawDisplay.isNotBlank() && !isMaskedPickerDisplayName(rawDisplay) -> rawDisplay
                        rawTitle.isNotBlank() && !isMaskedPickerDisplayName(rawTitle) -> {
                            val ext = extensionForMime(mimeType)
                            if (rawTitle.contains('.')) rawTitle else "$rawTitle.$ext"
                        }
                        else -> ""
                    }
                }
            }
        }
        return bestName to sizeBytes
    }

    private fun queryOriginalStoragePath(
        resolver: android.content.ContentResolver,
        originalUri: Uri,
        mediaType: MediaType
    ): Pair<String, String> {
        var relPath = ""
        var volumeName = ""

        // 1. Parse DocumentsContract externalstorage URI:
        //    content://com.android.providers.externalstorage.documents/document/primary%3AMovies%2FMyFolder%2Fclip.mp4
        if (originalUri.authority == "com.android.providers.externalstorage.documents") {
            val docId = runCatching { DocumentsContract.getDocumentId(originalUri) }.getOrNull()
            if (!docId.isNullOrBlank() && docId.contains(':')) {
                val vol = docId.substringBefore(':').lowercase()
                val docPath = docId.substringAfter(':').replace('\\', '/')
                val folder = docPath.substringBeforeLast('/', missingDelimiterValue = "")
                if (folder.isNotBlank()) {
                    relPath = MediaRestorer.normalizeRelativePath(folder)
                    volumeName = if (vol == "primary") "external_primary" else vol
                }
            }
        }

        // 2. Query MediaStore metadata on canonical URI (and original URI fallback).
        if (relPath.isBlank()) {
            val canonicalUri = OriginalMediaDeleter(context).resolveMediaStoreUri(originalUri, mediaType)
            val urisToCheck = listOfNotNull(canonicalUri, originalUri).distinct()
            val projection = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(MediaStore.MediaColumns.RELATIVE_PATH)
                    add(MediaStore.MediaColumns.VOLUME_NAME)
                }
                @Suppress("DEPRECATION")
                add(MediaStore.MediaColumns.DATA)
            }.toTypedArray()

            for (candidate in urisToCheck) {
                runCatching {
                    resolver.query(candidate, projection, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                                if (relIdx >= 0 && !cursor.isNull(relIdx)) {
                                    relPath = MediaRestorer.normalizeRelativePath(
                                        cursor.getString(relIdx).orEmpty()
                                    )
                                }
                                val volIdx = cursor.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
                                if (volIdx >= 0 && !cursor.isNull(volIdx)) {
                                    volumeName = cursor.getString(volIdx).orEmpty().trim()
                                }
                            }
                            if (relPath.isBlank()) {
                                @Suppress("DEPRECATION")
                                val dataIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                                if (dataIdx >= 0 && !cursor.isNull(dataIdx)) {
                                    relPath = MediaRestorer.relativePathFromAbsolutePath(
                                        cursor.getString(dataIdx).orEmpty()
                                    )
                                }
                            }
                        }
                    }
                }
                if (relPath.isNotBlank()) break
            }
        }

        return relPath to volumeName
    }

    private fun extractFilenameFromUri(uri: Uri): String {
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
        if (!docId.isNullOrBlank()) {
            val candidate = docId.substringAfterLast('/').substringAfterLast(':').trim()
            if (candidate.contains('.') && !isMaskedPickerDisplayName(candidate)) return candidate
        }
        val segment = uri.lastPathSegment?.substringAfterLast('/')?.trim().orEmpty()
        return if (segment.contains('.')) segment else ""
    }

    private fun isMaskedPickerDisplayName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return true
        val stem = trimmed.substringBeforeLast('.', missingDelimiterValue = trimmed).trim()
        if (stem.isBlank()) return true
        // Android 13–16 Photo Picker replaces real filenames with numeric MediaStore row IDs.
        if (stem.all { it.isDigit() }) return true
        return false
    }

    private fun extensionForMime(mimeType: String): String = when (mimeType.lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "image/gif" -> "gif"
        "video/mp4" -> "mp4"
        "video/x-matroska" -> "mkv"
        "video/x-msvideo" -> "avi"
        "video/quicktime" -> "mov"
        "video/webm" -> "webm"
        "video/3gpp" -> "3gp"
        "video/mp2t" -> "ts"
        "video/x-ms-wmv" -> "wmv"
        else -> mimeType.substringAfter('/', "bin").removePrefix("x-").take(8)
    }

    private fun generateThumbnailBytes(uri: Uri, mediaType: MediaType): ByteArray? {
        val bitmap: Bitmap = when (mediaType) {
            MediaType.PHOTO -> decodeScaledPhotoBitmap(uri, maxDimension = 480)
            MediaType.VIDEO -> extractVideoThumbnail(uri, maxDimension = 480)
        } ?: return null

        return try {
            ByteArrayOutputStream().use { baos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                baos.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeScaledPhotoBitmap(uri: Uri, maxDimension: Int): Bitmap? {
        val resolver = context.contentResolver
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (max(bounds.outWidth, bounds.outHeight) / sampleSize > maxDimension * 2) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val rawBitmap = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            val rotation = readExifRotation(uri)
            val rotated = if (rotation != 0f) {
                val matrix = Matrix().apply { postRotate(rotation) }
                Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
                    .also { if (it !== rawBitmap) rawBitmap.recycle() }
            } else {
                rawBitmap
            }
            scaleDown(rotated, maxDimension)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readExifRotation(uri: Uri): Float {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (_: Throwable) {
            0f
        }
    }

    private fun extractVideoThumbnail(uri: Uri, maxDimension: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val frame = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
                ?: return null
            scaleDown(frame, maxDimension)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scaleDown(source: Bitmap, maxDimension: Int): Bitmap {
        val largest = max(source.width, source.height)
        if (largest <= maxDimension) return source
        val ratio = maxDimension.toFloat() / largest.toFloat()
        val targetW = (source.width * ratio).toInt().coerceAtLeast(1)
        val targetH = (source.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, targetW, targetH, true).also {
            if (it !== source) source.recycle()
        }
    }
}

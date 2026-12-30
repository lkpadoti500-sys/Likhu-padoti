package com.example.data.security

import android.Manifest
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.activity.result.IntentSenderRequest
import androidx.core.content.ContextCompat
import com.example.domain.model.MediaType
import java.io.FileNotFoundException

/**
 * Handles Android version-aware permanent deletion of original media strictly AFTER encryption
 * and cryptographic integrity verification succeed:
 *  - Android 11+ (API 30+): Uses [MediaStore.createDeleteRequest] system approval dialog.
 *    Resolves local Photo Picker URIs (`content://media/picker/...`) and DocumentsContract media
 *    URIs directly without requiring `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` permissions.
 *  - Android 10 (API 29): Uses direct ContentResolver delete or [RecoverableSecurityException] approval.
 *  - Android 7–9 (API 24–28): Uses legacy WRITE_EXTERNAL_STORAGE runtime permission flow.
 *
 * Always checks actual resolution / result status before marking an original as deleted.
 */
class OriginalMediaDeleter(private val context: Context) {

    companion object {
        private const val MEDIA_DOCUMENTS_AUTHORITY = "com.android.providers.media.documents"
        private const val LOCAL_PHOTO_PICKER_SEGMENT = "com.android.providers.media.photopicker"
    }

    data class DeleteTarget(
        val originalUri: Uri,
        val mediaType: MediaType,
        val vaultMediaId: Long
    )

    sealed class DeletePreparationResult {
        /** Ready to display a system confirmation sheet (API 30+ or API 29 RecoverableSecurityException). */
        data class RequiresUserApproval(
            val intentSenderRequest: IntentSenderRequest,
            val targets: List<DeleteTarget>
        ) : DeletePreparationResult()

        /** Legacy Android 9 and below requires runtime WRITE_EXTERNAL_STORAGE permission. */
        data class RequiresLegacyPermission(
            val targets: List<DeleteTarget>
        ) : DeletePreparationResult()

        /** Deletion executed directly (e.g., already owned or API <= 28 with granted permission). */
        data class Executed(
            val deletedUris: Set<Uri>,
            val failedUris: Set<Uri>,
            val reason: String? = null
        ) : DeletePreparationResult()

        /** Cannot request deletion (e.g., cloud-only Photo Picker URI or non-MediaStore provider). */
        data class Unavailable(
            val targets: List<DeleteTarget>,
            val reason: String
        ) : DeletePreparationResult()
    }

    private fun collectionFor(mediaType: MediaType): Uri =
        if (mediaType == MediaType.VIDEO) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

    /**
     * Resolves a Photo Picker, DocumentsContract, or MediaStore URI into a deletable canonical
     * MediaStore content URI without relying on `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO` queries
     * (which return 0 rows under Scoped Storage on Android 11–16 even when the file exists).
     */
    fun resolveMediaStoreUri(uri: Uri, mediaType: MediaType): Uri? {
        val authority = uri.authority ?: return null
        val path = uri.path.orEmpty()

        // 1. Already a canonical MediaStore media URI (not a Photo Picker virtual URI).
        if (authority == MediaStore.AUTHORITY && !path.startsWith("/picker")) {
            return uri
        }

        // 2. Android Photo Picker URI:
        //    content://media/picker/<userId>/com.android.providers.media.photopicker/media/<id>
        //    content://media/picker_get_content/<userId>/com.android.providers.media.photopicker/media/<id>
        //    content://media/picker/<id>
        if (authority == MediaStore.AUTHORITY && path.startsWith("/picker")) {
            // Try official platform mapping first (works when caller has access / on supported OS builds).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fromSystem = runCatching {
                    MediaStore.getMediaUri(context, uri)
                }.getOrNull()
                if (fromSystem != null && fromSystem.path?.startsWith("/picker") == false) {
                    return fromSystem
                }
            }

            // Never guess local MediaStore IDs for cloud picker providers (e.g. Google Photos cloud).
            val segments = uri.pathSegments
            val isCloudPicker = segments.any { it.contains("cloudpicker", ignoreCase = true) }
            val isLocalMediaProviderPicker = !isCloudPicker && (
                segments.any { it.equals(LOCAL_PHOTO_PICKER_SEGMENT, ignoreCase = true) } ||
                    segments.size <= 3
                )
            if (isLocalMediaProviderPicker) {
                val numericId = uri.lastPathSegment
                    ?.substringAfterLast(':')
                    ?.toLongOrNull()
                if (numericId != null && numericId > 0L) {
                    // Return canonical MediaStore URI directly WITHOUT gating on uriExists(candidate):
                    // without READ_MEDIA_* permission, Scoped Storage hides other apps' rows from query(),
                    // yet MediaStore.createDeleteRequest() still resolves the ID inside the OS and deletes it.
                    return ContentUris.withAppendedId(collectionFor(mediaType), numericId)
                }
            }
            return null
        }

        // 3. DocumentsContract media provider (fallback used by PickMultipleVisualMedia on API 24–32 / OEMs):
        //    content://com.android.providers.media.documents/document/video%3A12345
        //    content://com.android.providers.media.documents/document/image%3A12345
        if (authority == MEDIA_DOCUMENTS_AUTHORITY) {
            val docId = runCatching {
                DocumentsContract.getDocumentId(uri)
            }.getOrNull() ?: uri.lastPathSegment
            if (!docId.isNullOrBlank()) {
                val typePrefix = docId.substringBefore(':', missingDelimiterValue = "").lowercase()
                val numericId = docId.substringAfterLast(':').toLongOrNull()
                if (numericId != null && numericId > 0L) {
                    val collection = when (typePrefix) {
                        "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        else -> collectionFor(mediaType)
                    }
                    return ContentUris.withAppendedId(collection, numericId)
                }
            }
        }

        // 4. Generic document provider fallback (API 29+).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fromSystem = runCatching { MediaStore.getMediaUri(context, uri) }.getOrNull()
            if (fromSystem != null && fromSystem.path?.startsWith("/picker") == false) {
                return fromSystem
            }
        }
        return null
    }

    fun prepareDeletion(targets: List<DeleteTarget>): DeletePreparationResult {
        if (targets.isEmpty()) {
            return DeletePreparationResult.Executed(emptySet(), emptySet())
        }

        val resolvedPairs = targets.mapNotNull { target ->
            val resolved = resolveMediaStoreUri(target.originalUri, target.mediaType)
            if (resolved != null) target to resolved else null
        }

        if (resolvedPairs.isEmpty()) {
            return DeletePreparationResult.Unavailable(
                targets = targets,
                reason = "Encrypted safely. Original could not be deleted automatically (cloud-only or restricted URI)."
            )
        }

        val resolver = context.contentResolver

        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                val batchRequest = runCatching {
                    val pendingIntent = MediaStore.createDeleteRequest(
                        resolver,
                        resolvedPairs.map { it.second }
                    )
                    DeletePreparationResult.RequiresUserApproval(
                        intentSenderRequest = IntentSenderRequest.Builder(pendingIntent.intentSender).build(),
                        targets = resolvedPairs.map { it.first }
                    )
                }.getOrNull()

                if (batchRequest != null) {
                    return batchRequest
                }

                // If the batch failed (e.g., 1 item was cloud-only, already deleted, or stored under
                // MediaStore.Files), isolate valid local MediaStore URIs individually so the rest still delete.
                val validPairs = mutableListOf<Pair<DeleteTarget, Uri>>()
                var lastError: String? = null
                for ((target, primaryUri) in resolvedPairs) {
                    val acceptedUri = findAcceptedDeleteUriApi30(resolver, primaryUri) { err ->
                        lastError = err
                    }
                    if (acceptedUri != null) {
                        validPairs.add(target to acceptedUri)
                    }
                }

                if (validPairs.isEmpty()) {
                    return DeletePreparationResult.Unavailable(
                        targets = targets,
                        reason = lastError ?: "Original media could not be requested for deletion from system storage."
                    )
                }

                try {
                    val pendingIntent = MediaStore.createDeleteRequest(
                        resolver,
                        validPairs.map { it.second }
                    )
                    DeletePreparationResult.RequiresUserApproval(
                        intentSenderRequest = IntentSenderRequest.Builder(pendingIntent.intentSender).build(),
                        targets = validPairs.map { it.first }
                    )
                } catch (t: Throwable) {
                    DeletePreparationResult.Unavailable(
                        targets = targets,
                        reason = t.message ?: "Unable to launch system delete request."
                    )
                }
            }

            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                val deleted = mutableSetOf<Uri>()
                val failed = mutableSetOf<Uri>()
                for ((target, mediaUri) in resolvedPairs) {
                    try {
                        val rows = resolver.delete(mediaUri, null, null)
                        if (rows > 0 && uriExists(mediaUri) != true) {
                            deleted.add(target.originalUri)
                        } else {
                            failed.add(target.originalUri)
                        }
                    } catch (recoverable: RecoverableSecurityException) {
                        val request = IntentSenderRequest.Builder(
                            recoverable.userAction.actionIntent.intentSender
                        ).build()
                        return DeletePreparationResult.RequiresUserApproval(
                            intentSenderRequest = request,
                            targets = listOf(target)
                        )
                    } catch (_: Throwable) {
                        failed.add(target.originalUri)
                    }
                }
                DeletePreparationResult.Executed(deleted, failed)
            }

            else -> {
                val hasPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasPermission) {
                    return DeletePreparationResult.RequiresLegacyPermission(targets = resolvedPairs.map { it.first })
                }
                val deleted = mutableSetOf<Uri>()
                val failed = mutableSetOf<Uri>()
                for ((target, mediaUri) in resolvedPairs) {
                    val success = runCatching {
                        resolver.delete(mediaUri, null, null) > 0
                    }.getOrDefault(false)
                    if (success && uriExists(mediaUri) != true) {
                        deleted.add(target.originalUri)
                    } else {
                        failed.add(target.originalUri)
                    }
                }
                DeletePreparationResult.Executed(deleted, failed)
            }
        }
    }

    private fun findAcceptedDeleteUriApi30(
        resolver: android.content.ContentResolver,
        primaryUri: Uri,
        onError: (String?) -> Unit
    ): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val candidates = buildList {
            add(primaryUri)
            val id = runCatching { ContentUris.parseId(primaryUri) }.getOrNull()
            if (id != null && id > 0L) {
                val filesUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL, id)
                if (filesUri != primaryUri) add(filesUri)
            }
        }
        for (candidate in candidates) {
            try {
                MediaStore.createDeleteRequest(resolver, listOf(candidate))
                return candidate
            } catch (t: Throwable) {
                onError(t.message)
            }
        }
        return null
    }

    /**
     * Checks each target URI after the OS delete confirmation dialog completes.
     *
     * On Android 11+ without `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO`, Scoped Storage may hide
     * MediaStore rows from `query()` even before deletion. Therefore:
     *  - If `uriExists(mediaUri) == true`: the original is definitively still present.
     *  - If `mediaUri == null`: deletion cannot be verified (never falsely claim deleted).
     *  - If `userApproved == true` (`Activity.RESULT_OK` from `MediaStore.createDeleteRequest`)
     *    and `uriExists(mediaUri) != true`: confirmed deleted unless `originalUri` still opens
     *    with a readable file descriptor AND `uriExists` returned `null`.
     */
    fun verifyDeleted(
        targets: List<DeleteTarget>,
        userApproved: Boolean = false
    ): Pair<Set<Uri>, Set<Uri>> {
        val deleted = mutableSetOf<Uri>()
        val stillPresent = mutableSetOf<Uri>()
        for (target in targets) {
            val mediaUri = resolveMediaStoreUri(target.originalUri, target.mediaType)
            if (mediaUri == null) {
                stillPresent.add(target.originalUri)
                continue
            }
            when (uriExists(mediaUri)) {
                true -> stillPresent.add(target.originalUri)
                false -> {
                    if (userApproved || !canOpenOriginalUri(target.originalUri)) {
                        deleted.add(target.originalUri)
                    } else {
                        stillPresent.add(target.originalUri)
                    }
                }
                null -> {
                    if (userApproved && !canOpenOriginalUri(target.originalUri)) {
                        deleted.add(target.originalUri)
                    } else {
                        stillPresent.add(target.originalUri)
                    }
                }
            }
        }
        return deleted to stillPresent
    }

    /**
     * Attempts a single delete on Android 10 after a RecoverableSecurityException was approved.
     */
    fun executePostApprovalDeleteOnApi29(targets: List<DeleteTarget>): Pair<Set<Uri>, Set<Uri>> {
        val deleted = mutableSetOf<Uri>()
        val failed = mutableSetOf<Uri>()
        for (target in targets) {
            val mediaUri = resolveMediaStoreUri(target.originalUri, target.mediaType)
            if (mediaUri == null) {
                failed.add(target.originalUri)
                continue
            }
            val removed = runCatching {
                context.contentResolver.delete(mediaUri, null, null) > 0
            }.getOrDefault(false)
            if (removed && uriExists(mediaUri) != true) {
                deleted.add(target.originalUri)
            } else {
                failed.add(target.originalUri)
            }
        }
        return deleted to failed
    }

    private fun canOpenOriginalUri(uri: Uri): Boolean {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: FileNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Checks whether a MediaStore URI still resolves.
     * Returns `true` if present, `false` if 0 rows returned, or `null` if unverifiable
     * (e.g., SecurityException or transient provider failure).
     */
    private fun uriExists(uri: Uri): Boolean? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns._ID),
                null,
                null,
                null
            )?.use { cursor ->
                cursor.count > 0
            } ?: false
        } catch (_: Throwable) {
            null
        }
    }
}

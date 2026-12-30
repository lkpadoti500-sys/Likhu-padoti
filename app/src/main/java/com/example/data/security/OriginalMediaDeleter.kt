package com.example.data.security

import android.Manifest
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.result.IntentSenderRequest
import androidx.core.content.ContextCompat
import com.example.domain.model.MediaType

/**
 * Handles Android version-aware permanent deletion of original media strictly AFTER encryption
 * and cryptographic integrity verification succeed:
 *  - Android 11+ (API 30+): Uses [MediaStore.createDeleteRequest] system approval dialog.
 *  - Android 10 (API 29): Uses direct ContentResolver delete or [RecoverableSecurityException] approval.
 *  - Android 7–9 (API 24–28): Uses legacy WRITE_EXTERNAL_STORAGE runtime permission flow.
 *
 * Always verifies deletion status afterward rather than assuming a delete call succeeded.
 */
class OriginalMediaDeleter(private val context: Context) {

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

        /** Cannot request deletion (e.g., Photo Picker URI not resolvable to a deletable MediaStore URI). */
        data class Unavailable(
            val targets: List<DeleteTarget>,
            val reason: String
        ) : DeletePreparationResult()
    }

    /**
     * Resolves a Photo Picker or document URI into a deletable MediaStore content URI when possible.
     */
    fun resolveMediaStoreUri(uri: Uri, mediaType: MediaType): Uri? {
        // Already a standard MediaStore media URI (not a picker virtual URI)
        if (uri.authority == MediaStore.AUTHORITY &&
            uri.path?.startsWith("/picker") == false
        ) {
            return uri
        }

        // Photo Picker URI format: content://media/picker/.../<media_id> or content://media/picker_get_content/...
        if (uri.authority == MediaStore.AUTHORITY && uri.path?.startsWith("/picker") == true) {
            val numericId = uri.lastPathSegment?.toLongOrNull()
            if (numericId != null) {
                val collection = if (mediaType == MediaType.VIDEO) {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                }
                val candidate = ContentUris.withAppendedId(collection, numericId)
                if (uriExists(candidate) == true) return candidate
            }
            // Fallback: try MediaStore.getMediaUri on API 33+ if available
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fromSystem = runCatching {
                    MediaStore.getMediaUri(context, uri)
                }.getOrNull()
                if (fromSystem != null && fromSystem.path?.startsWith("/picker") == false) {
                    return fromSystem
                }
            }
            return null
        }

        // Generic document provider fallback (API 29+)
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
                reason = "Original media URI cannot be deleted directly by system MediaStore"
            )
        }

        val resolver = context.contentResolver

        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                try {
                    val uris = resolvedPairs.map { it.second }
                    val pendingIntent = MediaStore.createDeleteRequest(resolver, uris)
                    val request = IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                    DeletePreparationResult.RequiresUserApproval(
                        intentSenderRequest = request,
                        targets = resolvedPairs.map { it.first }
                    )
                } catch (t: Throwable) {
                    DeletePreparationResult.Unavailable(
                        targets = targets,
                        reason = t.message ?: "Unable to launch system delete request"
                    )
                }
            }

            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                val deleted = mutableSetOf<Uri>()
                val failed = mutableSetOf<Uri>()
                for ((target, mediaUri) in resolvedPairs) {
                    try {
                        val rows = resolver.delete(mediaUri, null, null)
                        if (rows > 0 && uriExists(mediaUri) == false) {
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
                    if (success && uriExists(mediaUri) == false) {
                        deleted.add(target.originalUri)
                    } else {
                        failed.add(target.originalUri)
                    }
                }
                DeletePreparationResult.Executed(deleted, failed)
            }
        }
    }

    /**
     * Actively probes each target URI after user approval to verify permanent removal.
     * Never trusts Activity result codes alone.
     */
    fun verifyDeleted(targets: List<DeleteTarget>): Pair<Set<Uri>, Set<Uri>> {
        val deleted = mutableSetOf<Uri>()
        val stillPresent = mutableSetOf<Uri>()
        for (target in targets) {
            val mediaUri = resolveMediaStoreUri(target.originalUri, target.mediaType)
            if (mediaUri == null || uriExists(mediaUri) == false) {
                deleted.add(target.originalUri)
            } else {
                stillPresent.add(target.originalUri)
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
            if (removed && uriExists(mediaUri) == false) {
                deleted.add(target.originalUri)
            } else {
                failed.add(target.originalUri)
            }
        }
        return deleted to failed
    }

    /**
     * Checks whether a MediaStore URI still resolves.
     * Returns `true` if present, `false` if definitively absent, or `null` if unverifiable
     * (e.g., SecurityException or transient provider failure) so callers never falsely claim
     * an original file was deleted.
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

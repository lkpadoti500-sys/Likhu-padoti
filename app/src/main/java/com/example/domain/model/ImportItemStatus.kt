package com.example.domain.model

/**
 * Real-time lifecycle states for each photo/video item in the import & encryption pipeline.
 */
enum class ImportItemStatus(val label: String) {
    WAITING("Waiting"),
    IMPORTING("Importing"),
    ENCRYPTING("Encrypting"),
    VERIFYING("Verifying"),
    WAITING_DELETION_APPROVAL("Waiting for deletion approval"),
    ORIGINAL_DELETED("Original deleted"),
    ENCRYPTED_ORIGINAL_KEPT("Encrypted Successfully - Original Not Deleted"),
    COMPLETED("Completed"),
    FAILED("Failed");

    val isTerminalSuccess: Boolean
        get() = this == ORIGINAL_DELETED || this == COMPLETED || this == ENCRYPTED_ORIGINAL_KEPT

    val isInProgress: Boolean
        get() = this == IMPORTING || this == ENCRYPTING || this == VERIFYING || this == WAITING_DELETION_APPROVAL
}

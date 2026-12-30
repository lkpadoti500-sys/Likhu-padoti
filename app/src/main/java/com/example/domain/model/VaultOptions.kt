package com.example.domain.model

enum class SortOption {
    DATE,
    NAME,
    SIZE
}

enum class ViewMode {
    GRID,
    LIST
}

enum class ThemeMode {
    AMOLED_DARK,
    LIGHT,
    SYSTEM
}

enum class AutoLockTimeout(val label: String, val durationMs: Long) {
    IMMEDIATE("Instant", 0L),
    THIRTY_SECONDS("30s", 30_000L),
    ONE_MINUTE("1m", 60_000L),
    FIVE_MINUTES("5m", 300_000L)
}

data class VaultStats(
    val photoCount: Int = 0,
    val videoCount: Int = 0,
    val totalSizeBytes: Long = 0L
)

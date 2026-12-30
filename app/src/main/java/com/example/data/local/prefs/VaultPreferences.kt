package com.example.data.local.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.model.AutoLockTimeout
import com.example.domain.model.SortOption
import com.example.domain.model.ThemeMode
import com.example.domain.model.ViewMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.vaultDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "obsidian_vault_prefs"
)

data class VaultSettingsState(
    val biometricEnabled: Boolean = true,
    val autoLockOnBackground: Boolean = true,
    val autoLockTimeout: AutoLockTimeout = AutoLockTimeout.IMMEDIATE,
    val sortOption: SortOption = SortOption.DATE,
    val viewMode: ViewMode = ViewMode.GRID,
    val themeMode: ThemeMode = ThemeMode.AMOLED_DARK
)

class VaultPreferences(private val context: Context) {

    private object Keys {
        val BIOMETRIC_ENABLED = booleanPreferencesKey("biometric_enabled")
        val AUTO_LOCK_BACKGROUND = booleanPreferencesKey("auto_lock_background")
        val AUTO_LOCK_TIMEOUT = stringPreferencesKey("auto_lock_timeout")
        val SORT_OPTION = stringPreferencesKey("sort_option")
        val VIEW_MODE = stringPreferencesKey("view_mode")
        val THEME_MODE = stringPreferencesKey("theme_mode")
    }

    val settingsFlow: Flow<VaultSettingsState> = context.vaultDataStore.data.map { prefs ->
        VaultSettingsState(
            biometricEnabled = prefs[Keys.BIOMETRIC_ENABLED] ?: true,
            autoLockOnBackground = prefs[Keys.AUTO_LOCK_BACKGROUND] ?: true,
            autoLockTimeout = prefs[Keys.AUTO_LOCK_TIMEOUT]?.let {
                runCatching { AutoLockTimeout.valueOf(it) }.getOrNull()
            } ?: AutoLockTimeout.IMMEDIATE,
            sortOption = prefs[Keys.SORT_OPTION]?.let {
                runCatching { SortOption.valueOf(it) }.getOrNull()
            } ?: SortOption.DATE,
            viewMode = prefs[Keys.VIEW_MODE]?.let {
                runCatching { ViewMode.valueOf(it) }.getOrNull()
            } ?: ViewMode.GRID,
            themeMode = prefs[Keys.THEME_MODE]?.let {
                runCatching { ThemeMode.valueOf(it) }.getOrNull()
            } ?: ThemeMode.AMOLED_DARK
        )
    }

    suspend fun setBiometricEnabled(enabled: Boolean) {
        context.vaultDataStore.edit { it[Keys.BIOMETRIC_ENABLED] = enabled }
    }

    suspend fun setAutoLockOnBackground(enabled: Boolean) {
        context.vaultDataStore.edit { it[Keys.AUTO_LOCK_BACKGROUND] = enabled }
    }

    suspend fun setAutoLockTimeout(timeout: AutoLockTimeout) {
        context.vaultDataStore.edit { it[Keys.AUTO_LOCK_TIMEOUT] = timeout.name }
    }

    suspend fun setSortOption(sortOption: SortOption) {
        context.vaultDataStore.edit { it[Keys.SORT_OPTION] = sortOption.name }
    }

    suspend fun setViewMode(viewMode: ViewMode) {
        context.vaultDataStore.edit { it[Keys.VIEW_MODE] = viewMode.name }
    }

    suspend fun setThemeMode(themeMode: ThemeMode) {
        context.vaultDataStore.edit { it[Keys.THEME_MODE] = themeMode.name }
    }
}

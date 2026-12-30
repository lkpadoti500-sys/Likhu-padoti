package com.example.di

import android.content.Context
import com.example.data.local.db.VaultDatabase
import com.example.data.local.prefs.VaultPreferences
import com.example.data.repository.VaultRepositoryImpl
import com.example.data.security.ExternalPlaybackManager
import com.example.data.security.InMemoryThumbnailCache
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.OriginalMediaDeleter
import com.example.data.security.PinSecurityManager
import com.example.domain.repository.VaultRepository

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val cryptoManager: KeystoreCryptoManager = KeystoreCryptoManager()
    val externalPlaybackManager: ExternalPlaybackManager =
        ExternalPlaybackManager(appContext, cryptoManager)
    val originalMediaDeleter: OriginalMediaDeleter = OriginalMediaDeleter(appContext)
    val pinSecurityManager: PinSecurityManager = PinSecurityManager(appContext)
    val preferences: VaultPreferences = VaultPreferences(appContext)
    val thumbnailCache: InMemoryThumbnailCache = InMemoryThumbnailCache()
    val database: VaultDatabase = VaultDatabase.getInstance(appContext)

    val vaultRepository: VaultRepository = VaultRepositoryImpl(
        context = appContext,
        dao = database.vaultMediaDao(),
        cryptoManager = cryptoManager,
        thumbnailCache = thumbnailCache
    )

    /**
     * One-shot guard so launching system Android Photo Picker, MediaStore delete approval
     * sheets, or an external video player chooser does not trigger background auto-lock mid-handoff.
     */
    @Volatile
    var suppressNextBackgroundLock: Boolean = false
}

package com.example

import android.app.Application
import android.content.ComponentCallbacks2
import com.example.di.AppContainer

class ObsidianVaultApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // Crash/process-kill recovery: purge any leftover temporary decrypted playback files on launch.
        container.externalPlaybackManager.cleanupAllTempFiles()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::container.isInitialized) return
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            // Release volatile decrypted thumbnail bytes under memory pressure or backgrounding.
            container.vaultRepository.clearMemoryCaches()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        if (::container.isInitialized) {
            container.vaultRepository.clearMemoryCaches()
        }
    }
}

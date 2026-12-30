package com.example

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.lock.LockViewModel
import com.example.ui.lock.SecurityLockScreen
import com.example.ui.navigation.VaultNavHost
import com.example.ui.settings.SecuritySettingsSheet
import com.example.ui.theme.ObsidianVaultTheme

class MainActivity : FragmentActivity() {

    private lateinit var lockViewModel: LockViewModel

    private val backgroundLockObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            val container = (application as ObsidianVaultApp).container
            val suppress = container.suppressNextBackgroundLock
            // Reset one-shot flag immediately after consuming it when returning or moving onward.
            lockViewModel.onAppBackgrounded(suppressAutoLock = suppress)
        }

        override fun onStart(owner: LifecycleOwner) {
            val container = (application as ObsidianVaultApp).container
            container.suppressNextBackgroundLock = false
            container.externalPlaybackManager.cleanupExpiredTempFiles()
            lockViewModel.onAppForegrounded()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Prevent screenshots, screen recording, and sensitive previews in the Recents switcher.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )

        val container = (application as ObsidianVaultApp).container
        lockViewModel = ViewModelProvider(
            this,
            LockViewModel.Factory(
                context = applicationContext,
                pinSecurityManager = container.pinSecurityManager,
                preferences = container.preferences,
                vaultRepository = container.vaultRepository,
                externalPlaybackManager = container.externalPlaybackManager,
                cryptoManager = container.cryptoManager
            )
        )[LockViewModel::class.java]

        ProcessLifecycleOwner.get().lifecycle.addObserver(backgroundLockObserver)

        enableEdgeToEdge()
        setContent {
            val lockState by lockViewModel.uiState.collectAsStateWithLifecycle()
            val settings by lockViewModel.settings.collectAsStateWithLifecycle()
            var showSettingsSheet by remember { mutableStateOf(false) }

            ObsidianVaultTheme(themeMode = settings.themeMode) {
                LaunchedEffect(lockState.isLocked) {
                    if (lockState.isLocked) {
                        showSettingsSheet = false
                        // Immediately revoke external URIs and wipe temporary decrypted files when vault locks.
                        container.externalPlaybackManager.cleanupAllTempFiles()
                    }
                }

                Crossfade(
                    targetState = lockState.isLocked,
                    animationSpec = tween(260),
                    label = "vault_lock_gate"
                ) { isLocked ->
                    if (isLocked) {
                        SecurityLockScreen(
                            uiState = lockState,
                            biometricEnabled = settings.biometricEnabled,
                            onDigitPressed = lockViewModel::onDigitPressed,
                            onBackspace = lockViewModel::onBackspace,
                            onSelectPinLength = lockViewModel::selectPinLength,
                            onRequestBiometric = { showBiometricPrompt() },
                            onCancelChangePin = lockViewModel::cancelChangePinFlow,
                            onResetVault = lockViewModel::resetVaultAndEraseData
                        )
                    } else {
                        VaultNavHost(
                            container = container,
                            onLockVault = lockViewModel::lockVault,
                            onOpenSettings = {
                                lockViewModel.refreshSecurityIndicators()
                                showSettingsSheet = true
                            }
                        )
                    }
                }

                if (showSettingsSheet && !lockState.isLocked) {
                    SecuritySettingsSheet(
                        settings = settings,
                        biometricAvailable = lockState.isBiometricAvailable,
                        hasActiveTempFiles = lockState.hasActiveTempFiles,
                        hasMasterKey = lockState.hasMasterKey,
                        statusNotice = lockState.statusNotice,
                        onDismiss = {
                            lockViewModel.clearStatusNotice()
                            showSettingsSheet = false
                        },
                        onToggleBiometric = lockViewModel::setBiometricEnabled,
                        onToggleAutoLock = lockViewModel::setAutoLockOnBackground,
                        onSelectAutoLockTimeout = lockViewModel::setAutoLockTimeout,
                        onSelectTheme = lockViewModel::setThemeMode,
                        onChangePin = lockViewModel::startChangePinFlow,
                        onClearTempCache = lockViewModel::clearTempPlaybackCache,
                        onResetVault = {
                            showSettingsSheet = false
                            lockViewModel.resetVaultAndEraseData()
                        },
                        onLockNow = lockViewModel::lockVault
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(backgroundLockObserver)
        if (!isChangingConfigurations) {
            (application as ObsidianVaultApp).container.externalPlaybackManager.cleanupAllTempFiles()
        }
        super.onDestroy()
    }

    private fun showBiometricPrompt() {
        val biometricManager = BiometricManager.from(this)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.BIOMETRIC_WEAK
        if (biometricManager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            return
        }

        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    lockViewModel.onBiometricAuthenticated()
                }
            }
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.biometric_prompt_title))
            .setSubtitle(getString(R.string.biometric_prompt_subtitle))
            .setNegativeButtonText(getString(R.string.biometric_prompt_negative))
            .setAllowedAuthenticators(authenticators)
            .build()

        prompt.authenticate(promptInfo)
    }
}

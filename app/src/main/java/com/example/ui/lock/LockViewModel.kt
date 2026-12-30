package com.example.ui.lock

import android.content.Context
import android.os.SystemClock
import androidx.biometric.BiometricManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.prefs.VaultPreferences
import com.example.data.local.prefs.VaultSettingsState
import com.example.data.security.ExternalPlaybackManager
import com.example.data.security.KeystoreCryptoManager
import com.example.data.security.PinSecurityManager
import com.example.domain.model.AutoLockTimeout
import com.example.domain.model.ThemeMode
import com.example.domain.repository.VaultRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class LockMode {
    CREATE_PIN,
    CONFIRM_PIN,
    UNLOCK
}

data class LockUiState(
    val isLocked: Boolean = true,
    val mode: LockMode = LockMode.CREATE_PIN,
    val pinLength: Int = 4,
    val enteredPin: String = "",
    val firstPinForConfirm: String = "",
    val errorMessage: String? = null,
    val errorTrigger: Int = 0,
    val lockoutRemainingSeconds: Int = 0,
    val isBiometricAvailable: Boolean = false,
    val isVerifying: Boolean = false,
    val isChangingPin: Boolean = false,
    val statusNotice: String? = null,
    val hasActiveTempFiles: Boolean = false,
    val hasMasterKey: Boolean = false
)

class LockViewModel(
    private val appContext: Context,
    private val pinSecurityManager: PinSecurityManager,
    private val preferences: VaultPreferences,
    private val vaultRepository: VaultRepository,
    private val externalPlaybackManager: ExternalPlaybackManager,
    private val cryptoManager: KeystoreCryptoManager
) : ViewModel() {

    val settings: StateFlow<VaultSettingsState> = preferences.settingsFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = VaultSettingsState()
        )

    private val _uiState = MutableStateFlow(buildInitialState())
    val uiState: StateFlow<LockUiState> = _uiState.asStateFlow()

    private var lockoutJob: Job? = null
    private var lastBackgroundedElapsedMs: Long? = null

    init {
        val remainingMs = pinSecurityManager.getRemainingLockoutMs()
        if (remainingMs > 0L) {
            startLockoutCountdown(remainingMs)
        }
    }

    private fun buildInitialState(): LockUiState {
        val hasPin = pinSecurityManager.isPinConfigured()
        val bioAvailable = checkBiometricHardwareAvailable(appContext)
        return LockUiState(
            isLocked = true,
            mode = if (hasPin) LockMode.UNLOCK else LockMode.CREATE_PIN,
            pinLength = if (hasPin) pinSecurityManager.getPinLength() else 4,
            isBiometricAvailable = bioAvailable,
            hasActiveTempFiles = externalPlaybackManager.hasActiveTempFiles(),
            hasMasterKey = cryptoManager.hasMasterKey()
        )
    }

    fun refreshBiometricAvailability() {
        val available = checkBiometricHardwareAvailable(appContext)
        _uiState.update {
            it.copy(
                isBiometricAvailable = available,
                hasActiveTempFiles = externalPlaybackManager.hasActiveTempFiles(),
                hasMasterKey = cryptoManager.hasMasterKey()
            )
        }
    }

    fun refreshSecurityIndicators() {
        _uiState.update {
            it.copy(
                hasActiveTempFiles = externalPlaybackManager.hasActiveTempFiles(),
                hasMasterKey = cryptoManager.hasMasterKey()
            )
        }
    }

    fun clearStatusNotice() {
        _uiState.update { it.copy(statusNotice = null) }
    }

    fun selectPinLength(length: Int) {
        val state = _uiState.value
        if (state.mode != LockMode.CREATE_PIN) return
        val valid = if (length == 6) 6 else 4
        _uiState.update { it.copy(pinLength = valid, enteredPin = "", errorMessage = null) }
    }

    fun onDigitPressed(digit: Int) {
        val state = _uiState.value
        if (state.isVerifying || state.lockoutRemainingSeconds > 0) return
        if (state.enteredPin.length >= state.pinLength) return

        val nextPin = state.enteredPin + digit.toString()
        _uiState.update { it.copy(enteredPin = nextPin, errorMessage = null, statusNotice = null) }

        if (nextPin.length == state.pinLength) {
            handleCompletedPin(nextPin)
        }
    }

    fun onBackspace() {
        val state = _uiState.value
        if (state.isVerifying || state.enteredPin.isEmpty()) return
        _uiState.update { it.copy(enteredPin = it.enteredPin.dropLast(1), errorMessage = null) }
    }

    fun onClearPin() {
        _uiState.update { it.copy(enteredPin = "", errorMessage = null) }
    }

    fun startChangePinFlow() {
        _uiState.update {
            it.copy(
                isLocked = true,
                isChangingPin = true,
                mode = LockMode.CREATE_PIN,
                pinLength = pinSecurityManager.getPinLength(),
                enteredPin = "",
                firstPinForConfirm = "",
                errorMessage = null,
                statusNotice = null
            )
        }
    }

    fun cancelChangePinFlow() {
        if (!_uiState.value.isChangingPin) return
        _uiState.update {
            it.copy(
                isLocked = false,
                isChangingPin = false,
                enteredPin = "",
                firstPinForConfirm = "",
                errorMessage = null,
                mode = LockMode.UNLOCK
            )
        }
    }

    fun lockVault() {
        lastBackgroundedElapsedMs = null
        vaultRepository.clearMemoryCaches()
        externalPlaybackManager.cleanupAllTempFiles()
        val hasPin = pinSecurityManager.isPinConfigured()
        _uiState.update {
            it.copy(
                isLocked = true,
                isChangingPin = false,
                mode = if (hasPin) LockMode.UNLOCK else LockMode.CREATE_PIN,
                pinLength = if (hasPin) pinSecurityManager.getPinLength() else it.pinLength,
                enteredPin = "",
                firstPinForConfirm = "",
                errorMessage = null,
                isBiometricAvailable = checkBiometricHardwareAvailable(appContext),
                hasActiveTempFiles = false,
                hasMasterKey = cryptoManager.hasMasterKey()
            )
        }
    }

    fun onAppBackgrounded(suppressAutoLock: Boolean) {
        if (suppressAutoLock) return
        val currentSettings = settings.value
        if (!currentSettings.autoLockOnBackground) return
        if (!_uiState.value.isLocked) {
            if (currentSettings.autoLockTimeout == AutoLockTimeout.IMMEDIATE) {
                lockVault()
            } else {
                // Record monotonic timestamp so wall-clock changes cannot bypass auto-lock.
                lastBackgroundedElapsedMs = SystemClock.elapsedRealtime()
            }
        } else {
            vaultRepository.clearMemoryCaches()
            externalPlaybackManager.cleanupAllTempFiles()
        }
    }

    fun onAppForegrounded() {
        val recordedElapsed = lastBackgroundedElapsedMs
        lastBackgroundedElapsedMs = null
        val currentSettings = settings.value
        if (recordedElapsed != null &&
            currentSettings.autoLockOnBackground &&
            !_uiState.value.isLocked
        ) {
            val elapsed = SystemClock.elapsedRealtime() - recordedElapsed
            if (elapsed >= currentSettings.autoLockTimeout.durationMs) {
                lockVault()
                return
            }
        }
        refreshBiometricAvailability()
    }

    fun onBiometricAuthenticated() {
        if (_uiState.value.mode != LockMode.UNLOCK) return
        lastBackgroundedElapsedMs = null
        pinSecurityManager.resetFailuresOnBiometricSuccess()
        lockoutJob?.cancel()
        _uiState.update {
            it.copy(
                isLocked = false,
                enteredPin = "",
                errorMessage = null,
                lockoutRemainingSeconds = 0,
                isVerifying = false,
                hasActiveTempFiles = externalPlaybackManager.hasActiveTempFiles(),
                hasMasterKey = cryptoManager.hasMasterKey()
            )
        }
    }

    fun setBiometricEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setBiometricEnabled(enabled) }
    }

    fun setAutoLockOnBackground(enabled: Boolean) {
        if (!enabled) {
            lastBackgroundedElapsedMs = null
        }
        viewModelScope.launch { preferences.setAutoLockOnBackground(enabled) }
    }

    fun setAutoLockTimeout(timeout: AutoLockTimeout) {
        viewModelScope.launch { preferences.setAutoLockTimeout(timeout) }
    }

    fun setThemeMode(themeMode: ThemeMode) {
        viewModelScope.launch { preferences.setThemeMode(themeMode) }
    }

    fun clearTempPlaybackCache() {
        externalPlaybackManager.cleanupAllTempFiles()
        _uiState.update {
            it.copy(
                hasActiveTempFiles = false,
                statusNotice = "Temporary decrypted playback cache cleared."
            )
        }
    }

    /**
     * Permanently performs cryptographic erasure of all vault media, encrypted thumbnails,
     * database records, temporary playback files, Keystore master key, and PIN hash.
     */
    fun resetVaultAndEraseData() {
        lockoutJob?.cancel()
        lastBackgroundedElapsedMs = null
        _uiState.update { it.copy(isVerifying = true, errorMessage = null) }
        viewModelScope.launch {
            vaultRepository.eraseAllVaultData()
            externalPlaybackManager.cleanupAllTempFiles()
            pinSecurityManager.clearPin()
            _uiState.update {
                LockUiState(
                    isLocked = true,
                    mode = LockMode.CREATE_PIN,
                    pinLength = 4,
                    isBiometricAvailable = checkBiometricHardwareAvailable(appContext),
                    hasActiveTempFiles = false,
                    hasMasterKey = cryptoManager.hasMasterKey(),
                    statusNotice = "Vault reset complete. Set a new PIN to start fresh."
                )
            }
        }
    }

    private fun handleCompletedPin(pin: String) {
        val state = _uiState.value
        when (state.mode) {
            LockMode.CREATE_PIN -> {
                viewModelScope.launch {
                    delay(120)
                    _uiState.update {
                        it.copy(
                            mode = LockMode.CONFIRM_PIN,
                            firstPinForConfirm = pin,
                            enteredPin = "",
                            errorMessage = null
                        )
                    }
                }
            }

            LockMode.CONFIRM_PIN -> {
                if (pin == state.firstPinForConfirm) {
                    _uiState.update { it.copy(isVerifying = true) }
                    viewModelScope.launch {
                        withContext(Dispatchers.Default) {
                            pinSecurityManager.setPin(pin)
                        }
                        _uiState.update {
                            it.copy(
                                isLocked = false,
                                isChangingPin = false,
                                isVerifying = false,
                                mode = LockMode.UNLOCK,
                                enteredPin = "",
                                firstPinForConfirm = "",
                                errorMessage = null,
                                isBiometricAvailable = checkBiometricHardwareAvailable(appContext)
                            )
                        }
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            mode = LockMode.CREATE_PIN,
                            enteredPin = "",
                            firstPinForConfirm = "",
                            errorMessage = "PINs do not match. Try again.",
                            errorTrigger = it.errorTrigger + 1
                        )
                    }
                }
            }

            LockMode.UNLOCK -> {
                _uiState.update { it.copy(isVerifying = true) }
                viewModelScope.launch {
                    val result = withContext(Dispatchers.Default) {
                        pinSecurityManager.verifyPin(pin)
                    }
                    when (result) {
                        is PinSecurityManager.VerifyResult.Success -> {
                            _uiState.update {
                                it.copy(
                                    isLocked = false,
                                    isVerifying = false,
                                    enteredPin = "",
                                    errorMessage = null,
                                    lockoutRemainingSeconds = 0
                                )
                            }
                        }

                        is PinSecurityManager.VerifyResult.Invalid -> {
                            _uiState.update {
                                it.copy(
                                    isVerifying = false,
                                    enteredPin = "",
                                    errorMessage = "Incorrect PIN (${result.remainingAttempts} left)",
                                    errorTrigger = it.errorTrigger + 1
                                )
                            }
                        }

                        is PinSecurityManager.VerifyResult.LockedOut -> {
                            _uiState.update {
                                it.copy(
                                    isVerifying = false,
                                    enteredPin = "",
                                    errorMessage = "Too many attempts. Please wait.",
                                    errorTrigger = it.errorTrigger + 1
                                )
                            }
                            startLockoutCountdown(result.remainingMs)
                        }
                    }
                }
            }
        }
    }

    private fun startLockoutCountdown(durationMs: Long) {
        lockoutJob?.cancel()
        lockoutJob = viewModelScope.launch {
            var remaining = ((durationMs + 999L) / 1000L).toInt()
            while (remaining > 0) {
                _uiState.update { it.copy(lockoutRemainingSeconds = remaining) }
                delay(1_000L)
                remaining--
            }
            _uiState.update { it.copy(lockoutRemainingSeconds = 0, errorMessage = null) }
        }
    }

    private fun checkBiometricHardwareAvailable(context: Context): Boolean {
        val manager = BiometricManager.from(context)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.BIOMETRIC_WEAK
        return manager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS
    }

    class Factory(
        private val context: Context,
        private val pinSecurityManager: PinSecurityManager,
        private val preferences: VaultPreferences,
        private val vaultRepository: VaultRepository,
        private val externalPlaybackManager: ExternalPlaybackManager,
        private val cryptoManager: KeystoreCryptoManager
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return LockViewModel(
                context.applicationContext,
                pinSecurityManager,
                preferences,
                vaultRepository,
                externalPlaybackManager,
                cryptoManager
            ) as T
        }
    }
}

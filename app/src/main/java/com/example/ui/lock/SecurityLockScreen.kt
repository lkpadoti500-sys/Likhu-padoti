package com.example.ui.lock

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.components.RecoveryPolicyDialog
import com.example.ui.components.VaultLogoMark
import com.example.ui.theme.JetBrainsMonoFontFamily
import kotlin.math.roundToInt

@Composable
fun SecurityLockScreen(
    uiState: LockUiState,
    biometricEnabled: Boolean,
    onDigitPressed: (Int) -> Unit,
    onBackspace: () -> Unit,
    onSelectPinLength: (Int) -> Unit,
    onRequestBiometric: () -> Unit,
    onCancelChangePin: () -> Unit,
    onResetVault: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val shakeOffset = remember { Animatable(0f) }
    var showRecoveryDialog by remember { mutableStateOf(false) }

    val showBiometric = uiState.mode == LockMode.UNLOCK &&
        uiState.isBiometricAvailable &&
        biometricEnabled &&
        uiState.lockoutRemainingSeconds == 0

    // Auto-trigger biometric prompt once when entering UNLOCK mode.
    LaunchedEffect(uiState.mode, uiState.isLocked, uiState.isBiometricAvailable, biometricEnabled) {
        if (uiState.isLocked &&
            uiState.mode == LockMode.UNLOCK &&
            uiState.isBiometricAvailable &&
            biometricEnabled &&
            uiState.lockoutRemainingSeconds == 0
        ) {
            onRequestBiometric()
        }
    }

    // Shake PIN indicator row and buzz on wrong PIN / mismatch.
    LaunchedEffect(uiState.errorTrigger) {
        if (uiState.errorTrigger > 0) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            val amplitudes = listOf(-18f, 18f, -12f, 12f, -6f, 6f, 0f)
            for (target in amplitudes) {
                shakeOffset.animateTo(target, animationSpec = tween(durationMillis = 42))
            }
        }
    }

    val primaryGlow = MaterialTheme.colorScheme.primary
    val bgColor = MaterialTheme.colorScheme.background

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            primaryGlow.copy(alpha = 0.14f),
                            Color.Transparent
                        ),
                        center = Offset(size.width / 2f, size.height * 0.18f),
                        radius = size.minDimension * 0.65f
                    )
                )
            }
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        if (uiState.isChangingPin) {
            IconButton(
                onClick = onCancelChangePin,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .testTag("cancel_change_pin_button")
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.cd_close),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 460.dp)
                .align(Alignment.Center)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Spacer(modifier = Modifier.height(12.dp))

            // Header identity + prompt
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                VaultLogoMark(
                    size = 68.dp,
                    contentDesc = stringResource(R.string.cd_app_logo)
                )
                Spacer(modifier = Modifier.height(16.dp))

                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "AES-256-GCM KEYSTORE",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                AnimatedContent(
                    targetState = uiState.mode,
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                    label = "lock_title"
                ) { mode ->
                    val title = when {
                        uiState.isChangingPin && mode == LockMode.CREATE_PIN -> "Set New PIN"
                        mode == LockMode.CREATE_PIN -> stringResource(R.string.pin_create_title)
                        mode == LockMode.CONFIRM_PIN -> stringResource(R.string.pin_confirm_title)
                        else -> stringResource(R.string.pin_enter_title)
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.headlineLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                val subtitle = when {
                    uiState.lockoutRemainingSeconds > 0 ->
                        "Vault locked for ${uiState.lockoutRemainingSeconds}s"
                    uiState.errorMessage != null -> uiState.errorMessage
                    uiState.statusNotice != null -> uiState.statusNotice
                    uiState.mode == LockMode.CREATE_PIN ->
                        stringResource(R.string.pin_create_subtitle)
                    uiState.mode == LockMode.CONFIRM_PIN ->
                        stringResource(R.string.pin_confirm_subtitle)
                    else -> "Enter your ${uiState.pinLength}-digit passcode"
                }

                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = when {
                        uiState.errorMessage != null || uiState.lockoutRemainingSeconds > 0 ->
                            MaterialTheme.colorScheme.error
                        uiState.statusNotice != null ->
                            MaterialTheme.colorScheme.primary
                        else ->
                            MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )

                // Length selector during PIN creation
                if (uiState.mode == LockMode.CREATE_PIN) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PinLengthChip(
                            label = "4 Digits",
                            selected = uiState.pinLength == 4,
                            onClick = { onSelectPinLength(4) },
                            tag = "pin_length_4"
                        )
                        PinLengthChip(
                            label = "6 Digits",
                            selected = uiState.pinLength == 6,
                            onClick = { onSelectPinLength(6) },
                            tag = "pin_length_6"
                        )
                    }
                }

                Spacer(modifier = Modifier.height(26.dp))

                // Animated PIN dot indicators
                if (uiState.isVerifying) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.5.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .offset { IntOffset(shakeOffset.value.roundToInt(), 0) }
                            .testTag("pin_indicator_row"),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        repeat(uiState.pinLength) { index ->
                            val filled = index < uiState.enteredPin.length
                            val dotColor by animateColorAsState(
                                targetValue = when {
                                    uiState.errorMessage != null -> MaterialTheme.colorScheme.error
                                    filled -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.outline
                                },
                                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                                label = "dot_color"
                            )
                            Box(
                                modifier = Modifier
                                    .size(if (filled) 16.dp else 14.dp)
                                    .clip(CircleShape)
                                    .background(if (filled) dotColor else Color.Transparent)
                                    .border(2.dp, dotColor, CircleShape)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            // Numeric PIN Pad
            val enabled = uiState.lockoutRemainingSeconds == 0 && !uiState.isVerifying
            Column(
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                listOf(
                    listOf(1, 2, 3),
                    listOf(4, 5, 6),
                    listOf(7, 8, 9)
                ).forEach { row ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        row.forEach { digit ->
                            PinDigitButton(
                                digit = digit,
                                enabled = enabled,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onDigitPressed(digit)
                                }
                            )
                        }
                    }
                }

                // Bottom row: Biometric | 0 | Backspace
                Row(
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier.size(72.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (showBiometric) {
                            IconButton(
                                onClick = onRequestBiometric,
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f))
                                    .testTag("biometric_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Fingerprint,
                                    contentDescription = stringResource(R.string.cd_biometric),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(30.dp)
                                )
                            }
                        }
                    }

                    PinDigitButton(
                        digit = 0,
                        enabled = enabled,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onDigitPressed(0)
                        }
                    )

                    Box(
                        modifier = Modifier.size(72.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onBackspace()
                            },
                            enabled = enabled && uiState.enteredPin.isNotEmpty(),
                            modifier = Modifier
                                .size(64.dp)
                                .testTag("pin_backspace_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Backspace,
                                contentDescription = stringResource(R.string.cd_backspace),
                                tint = if (enabled && uiState.enteredPin.isNotEmpty()) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                                },
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }

            if (uiState.mode == LockMode.UNLOCK && !uiState.isChangingPin) {
                TextButton(
                    onClick = { showRecoveryDialog = true },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("forgot_pin_button")
                ) {
                    Text(
                        text = "Forgot PIN?",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }

        if (showRecoveryDialog) {
            RecoveryPolicyDialog(
                onDismiss = { showRecoveryDialog = false },
                onConfirmResetVault = onResetVault
            )
        }
    }
}

@Composable
private fun PinLengthChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        modifier = Modifier
            .height(48.dp)
            .border(
                width = 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                shape = RoundedCornerShape(50)
            )
            .testTag(tag)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 16.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

@Composable
private fun PinDigitButton(
    digit: Int,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier
            .size(72.dp)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
                shape = CircleShape
            )
            .clip(CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = ripple(bounded = true, color = MaterialTheme.colorScheme.primary),
                onClick = onClick
            )
            .testTag("pin_digit_$digit")
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = digit.toString(),
                fontFamily = JetBrainsMonoFontFamily,
                fontSize = 26.sp,
                fontWeight = FontWeight.Medium,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                }
            )
        }
    }
}

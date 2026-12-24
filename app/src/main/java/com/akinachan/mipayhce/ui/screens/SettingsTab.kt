package com.akinachan.mipayhce.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Payments
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.akinachan.mipayhce.R
import com.akinachan.mipayhce.data.bridge.XposedStatus
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.data.model.WalletHushConfig
import com.akinachan.mipayhce.enhance.EnhanceProtocol
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import com.akinachan.mipayhce.ui.sheets.ForcedFpServicesBottomSheet

@Composable
fun SettingsTab(
    modifier: Modifier = Modifier,
    xposedStatus: XposedStatus,
    requireFpWhenLocked: Boolean,
    onRequireFpWhenLockedChange: (Boolean) -> Unit,
    cards: List<InjectedHceCard>,
    enhancedServices: List<EnhancedHceServiceConfig>,
    forcedFpServices: Set<String>,
    onToggleForcedFpService: (String, Boolean) -> Unit,
    walletHushConfig: WalletHushConfig,
    onWalletHushConfigChange: (WalletHushConfig) -> Unit
) {
    var showForcedFpSheet by remember { mutableStateOf(false) }
    val addedServiceKeys = remember(cards, enhancedServices) {
        cards.map { it.serviceKey }.toSet() + enhancedServices.map { it.serviceKey }.toSet()
    }
    val forcedAddedCount = remember(addedServiceKeys, forcedFpServices) {
        addedServiceKeys.count { it in forcedFpServices }
    }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = stringResource(R.string.settings_section_security),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        ElevatedCard(
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onRequireFpWhenLockedChange(!requireFpWhenLocked) }
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = CircleShape,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Fingerprint,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_require_fp_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.settings_require_fp_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = requireFpWhenLocked,
                        onCheckedChange = onRequireFpWhenLockedChange
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showForcedFpSheet = true }
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = CircleShape,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_forced_fp_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.settings_forced_fp_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = if (forcedAddedCount == 0) {
                                stringResource(R.string.settings_forced_fp_count_none)
                            } else {
                                stringResource(R.string.settings_forced_fp_count, forcedAddedCount)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.settings_section_wallet_hush),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        ElevatedCard(
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                WalletHushToggleRow(
                    icon = Icons.Rounded.AccountBalanceWallet,
                    title = stringResource(R.string.settings_wallet_hush_master_title),
                    description = stringResource(R.string.settings_wallet_hush_master_desc),
                    checked = walletHushConfig.enabled,
                    enabled = true,
                    onCheckedChange = { onWalletHushConfigChange(walletHushConfig.copy(enabled = it)) }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                WalletHushToggleRow(
                    icon = Icons.Rounded.VisibilityOff,
                    title = stringResource(R.string.settings_wallet_hush_hide_ui_title),
                    description = stringResource(R.string.settings_wallet_hush_hide_ui_desc),
                    checked = walletHushConfig.hideWalletUi,
                    enabled = walletHushConfig.enabled,
                    onCheckedChange = { onWalletHushConfigChange(walletHushConfig.copy(hideWalletUi = it)) }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                WalletHushToggleRow(
                    icon = Icons.AutoMirrored.Rounded.VolumeOff,
                    title = stringResource(R.string.settings_wallet_hush_mute_audio_title),
                    description = stringResource(R.string.settings_wallet_hush_mute_audio_desc),
                    checked = walletHushConfig.muteWalletAudio,
                    enabled = walletHushConfig.enabled,
                    onCheckedChange = { onWalletHushConfigChange(walletHushConfig.copy(muteWalletAudio = it)) }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                WalletHushToggleRow(
                    icon = Icons.AutoMirrored.Rounded.OpenInNew,
                    title = stringResource(R.string.settings_wallet_hush_auto_open_title),
                    description = stringResource(R.string.settings_wallet_hush_auto_open_desc),
                    checked = walletHushConfig.autoOpenPicker,
                    enabled = walletHushConfig.enabled,
                    onCheckedChange = { onWalletHushConfigChange(walletHushConfig.copy(autoOpenPicker = it)) }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                WalletHushToggleRow(
                    icon = Icons.Rounded.Payments,
                    title = stringResource(R.string.settings_wallet_hush_sounds_title),
                    description = stringResource(R.string.settings_wallet_hush_sounds_desc),
                    checked = walletHushConfig.tapSounds,
                    enabled = walletHushConfig.enabled,
                    onCheckedChange = { onWalletHushConfigChange(walletHushConfig.copy(tapSounds = it)) }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                WalletHushToggleRow(
                    icon = Icons.Rounded.AutoAwesome,
                    title = stringResource(R.string.settings_wallet_hush_animation_title),
                    description = stringResource(R.string.settings_wallet_hush_animation_desc),
                    checked = walletHushConfig.tapAnimation,
                    enabled = walletHushConfig.enabled,
                    onCheckedChange = { onWalletHushConfigChange(walletHushConfig.copy(tapAnimation = it)) }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                WalletHushToggleRow(
                    icon = Icons.Rounded.NotificationsActive,
                    title = stringResource(R.string.settings_wallet_hush_island_title),
                    description = stringResource(R.string.settings_wallet_hush_island_desc),
                    checked = walletHushConfig.islandNotification,
                    enabled = walletHushConfig.enabled,
                    onCheckedChange = { onWalletHushConfigChange(walletHushConfig.copy(islandNotification = it)) }
                )
            }
        }

        Text(
            text = stringResource(R.string.settings_section_module),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        ElevatedCard(
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    Text(
                        text = stringResource(R.string.settings_framework_label),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (xposedStatus.connected) {
                            "${xposedStatus.frameworkName} ${xposedStatus.frameworkVersion} (API ${xposedStatus.apiVersion})"
                        } else {
                            stringResource(R.string.settings_framework_disconnected)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    Text(
                        text = stringResource(R.string.settings_extend_version_label),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.settings_extend_version_value,
                            EnhanceProtocol.supportedVersionRangeLabel(),
                            EnhanceProtocol.MIN_SUPPORTED_VERSION,
                            EnhanceProtocol.MAX_SUPPORTED_VERSION
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    Text(
                        text = stringResource(R.string.settings_scope_label),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "${SharedConstants.PKG_TSM_CLIENT}\n${SharedConstants.PKG_ANDROID_NFC}\n${SharedConstants.PKG_GOOGLE_WALLET}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }

    if (showForcedFpSheet) {
        ForcedFpServicesBottomSheet(
            cards = cards,
            enhancedServices = enhancedServices,
            forcedFpServices = forcedFpServices,
            onToggleService = onToggleForcedFpService,
            onDismiss = { showForcedFpSheet = false }
        )
    }
}

@Composable
private fun WalletHushToggleRow(
    icon: ImageVector,
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            color = if (enabled) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            shape = CircleShape,
            modifier = Modifier.size(40.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (enabled) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                }
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}

package com.puhboo.mipayhce.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.puhboo.mipayhce.R
import com.puhboo.mipayhce.data.model.InjectedHceCard
import com.puhboo.mipayhce.enhance.EnhanceCard
import com.puhboo.mipayhce.enhance.EnhancedHceServiceConfig

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EnhancedServiceGroupCard(
    service: EnhancedHceServiceConfig,
    discoveredCards: List<EnhanceCard>,
    coverBitmaps: Map<String, Bitmap>,
    isForcedFp: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onRemove: () -> Unit
) {
    ElevatedCard(
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (service.enabled) 1f else 0.65f)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = service.serviceLabel.ifBlank { service.appName },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = service.serviceKey,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        ExtendedTagBadge()
                        if (isForcedFp) {
                            ForcedFingerprintBadge()
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (service.enabled) {
                            stringResource(R.string.enhanced_service_enabled, discoveredCards.size)
                        } else {
                            stringResource(R.string.enhanced_service_disabled)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onRefresh) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = stringResource(R.string.action_refresh_cards)
                    )
                }
                IconButton(onClick = onRemove) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = stringResource(R.string.action_remove_enhanced_service),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
                Switch(
                    checked = service.enabled,
                    onCheckedChange = onToggleEnabled
                )
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))

            if (discoveredCards.isEmpty()) {
                Text(
                    text = stringResource(R.string.enhanced_no_cards),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (card in discoveredCards) {
                        EnhancedCardPreviewRow(
                            card = card,
                            accentColor = card.accentColor ?: service.accentColor,
                            coverBitmap = card.coverUri?.let { coverBitmaps[it] }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EnhancedCardPreviewRow(
    card: EnhanceCard,
    accentColor: Int,
    coverBitmap: Bitmap?
) {
    val baseColor = Color(accentColor)
    val darker = lerp(baseColor, Color.Black, 0.35f)
    val lighter = lerp(baseColor, Color.White, 0.14f)

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(72.dp)
                .aspectRatio(1.586f)
                .clip(RoundedCornerShape(8.dp))
                .background(Brush.linearGradient(colors = listOf(lighter, baseColor, darker)))
        ) {
            if (coverBitmap != null) {
                val imageBitmap = remember(coverBitmap) { coverBitmap.asImageBitmap() }
                Image(
                    bitmap = imageBitmap,
                    contentDescription = card.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.Nfc,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.45f),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(20.dp)
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = card.displayName,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val uidLabel = card.formattedUidHex?.let {
                    stringResource(R.string.enhanced_uid_fixed, it)
                } ?: stringResource(R.string.enhanced_uid_random)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = uidLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                card.formattedAtsHex?.let { atsHex ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.enhanced_ats_custom, atsHex),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                if (card.requiresBiometric) {
                    BiometricRequiredBadge()
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InjectedCardItem(
    card: InjectedHceCard,
    coverBitmap: Bitmap?,
    isForcedFp: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onManageUid: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    ElevatedCard(
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (card.enabled) 1f else 0.65f)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            CardCoverPreview(
                cardName = card.cardName,
                subtitle = card.packageName,
                accentColor = card.accentColor,
                coverBitmap = coverBitmap,
                aidCount = card.aids.size
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = card.serviceClassName.substringAfterLast('.'),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (card.enabled) {
                            stringResource(R.string.card_status_enabled)
                        } else {
                            stringResource(R.string.card_status_disabled)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val activeUid = card.activeUidProfile
                    if (isForcedFp || card.requireDeviceUnlock || activeUid != null) {
                        Spacer(Modifier.height(4.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (isForcedFp) {
                                ForcedFingerprintBadge()
                            } else if (card.requireDeviceUnlock) {
                                UnlockRequiredBadge()
                            }
                            if (activeUid != null) {
                                CustomUidBadge(profile = activeUid)
                            }
                        }
                    }
                }
                IconButton(onClick = onManageUid) {
                    Icon(
                        Icons.Rounded.Memory,
                        contentDescription = stringResource(R.string.action_manage_uid),
                        tint = if (card.activeUidProfile != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.action_edit_card))
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = stringResource(R.string.action_delete_card),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
                Switch(
                    checked = card.enabled,
                    onCheckedChange = onToggleEnabled
                )
            }
        }
    }
}

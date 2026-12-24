package com.puhboo.mipayhce.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.puhboo.mipayhce.R
import com.puhboo.mipayhce.data.model.InjectedHceCard
import com.puhboo.mipayhce.enhance.EnhanceCard
import com.puhboo.mipayhce.enhance.EnhancedHceServiceConfig
import com.puhboo.mipayhce.ui.components.EnhancedServiceGroupCard
import com.puhboo.mipayhce.ui.components.InjectedCardItem
import com.puhboo.mipayhce.ui.sheets.UidProfilesBottomSheet

@Composable
fun CardsTab(
    modifier: Modifier = Modifier,
    cards: List<InjectedHceCard>,
    coverBitmaps: Map<String, Bitmap>,
    enhancedServices: List<EnhancedHceServiceConfig>,
    enhancedCardsByService: Map<String, List<EnhanceCard>>,
    enhancedCoverBitmaps: Map<String, Bitmap>,
    forcedFpServices: Set<String>,
    onToggleEnabled: (InjectedHceCard, Boolean) -> Unit,
    onEdit: (InjectedHceCard) -> Unit,
    onDelete: (InjectedHceCard) -> Unit,
    onToggleEnhancedEnabled: (String, Boolean) -> Unit,
    onRefreshEnhanced: (String) -> Unit,
    onRemoveEnhanced: (String) -> Unit,
    onSelectUidProfile: (String, String?) -> Unit,
    onSaveUidProfile: (String, String?, String, String) -> Boolean,
    onDeleteUidProfile: (String, String) -> Unit,
    onGoToScanner: () -> Unit
) {
    var uidSheetCardId by remember { mutableStateOf<String?>(null) }

    if (cards.isEmpty() && enhancedServices.isEmpty()) {
        Box(
            modifier = modifier.padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            ElevatedCard(
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 36.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = CircleShape,
                        modifier = Modifier.size(64.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Style,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                    Text(
                        text = stringResource(R.string.empty_cards_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.empty_cards_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = onGoToScanner) {
                        Icon(Icons.Rounded.Nfc, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.action_go_to_scanner))
                    }
                }
            }
        }
        return
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (enhancedServices.isNotEmpty()) {
            item(key = "header_enhanced") {
                Text(
                    text = stringResource(R.string.enhanced_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
            items(enhancedServices, key = { "enh_${it.serviceKey}" }) { svc ->
                EnhancedServiceGroupCard(
                    service = svc,
                    discoveredCards = enhancedCardsByService[svc.serviceKey].orEmpty(),
                    coverBitmaps = enhancedCoverBitmaps,
                    isForcedFp = svc.serviceKey in forcedFpServices,
                    onToggleEnabled = { onToggleEnhancedEnabled(svc.serviceKey, it) },
                    onRefresh = { onRefreshEnhanced(svc.serviceKey) },
                    onRemove = { onRemoveEnhanced(svc.serviceKey) }
                )
            }
        }
        items(cards, key = { it.id }) { card ->
            InjectedCardItem(
                card = card,
                coverBitmap = card.coverFileName?.let { coverBitmaps[it] },
                isForcedFp = card.serviceKey in forcedFpServices,
                onToggleEnabled = { onToggleEnabled(card, it) },
                onManageUid = { uidSheetCardId = card.id },
                onEdit = { onEdit(card) },
                onDelete = { onDelete(card) }
            )
        }
        item { Spacer(Modifier.height(12.dp)) }
    }

    val sheetCard = uidSheetCardId?.let { id -> cards.firstOrNull { it.id == id } }
    if (sheetCard != null) {
        UidProfilesBottomSheet(
            card = sheetCard,
            onSelectProfile = { profileId -> onSelectUidProfile(sheetCard.id, profileId) },
            onSaveProfile = { profileId, name, hex -> onSaveUidProfile(sheetCard.id, profileId, name, hex) },
            onDeleteProfile = { profileId -> onDeleteUidProfile(sheetCard.id, profileId) },
            onDismiss = { uidSheetCardId = null }
        )
    }
}

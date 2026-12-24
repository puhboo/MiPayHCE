package com.puhboo.mipayhce.ui.viewmodel

import com.puhboo.mipayhce.data.model.InjectedHceCard
import com.puhboo.mipayhce.data.model.UidProfile
import java.util.UUID

internal object UidProfileManager {

    fun applySave(
        cards: List<InjectedHceCard>,
        cardId: String,
        profileId: String?,
        name: String,
        normalizedHex: String
    ): List<InjectedHceCard>? {
        val targetCard = cards.firstOrNull { it.id == cardId } ?: return null
        val serviceKey = targetCard.serviceKey
        val finalProfileId = profileId ?: UUID.randomUUID().toString().replace("-", "").take(12)
        val newProfile = UidProfile(
            id = finalProfileId,
            name = name,
            uidHex = normalizedHex
        )

        return cards.map { card ->
            if (card.serviceKey != serviceKey) {
                card
            } else {
                val updatedProfiles = if (profileId != null) {
                    card.uidProfiles.map { if (it.id == profileId) newProfile else it }
                } else {
                    card.uidProfiles + newProfile
                }
                val newActiveId = if (card.id == cardId && profileId == null) {
                    finalProfileId
                } else {
                    card.activeUidProfileId
                }
                card.copy(uidProfiles = updatedProfiles, activeUidProfileId = newActiveId)
            }
        }
    }

    fun applyDelete(
        cards: List<InjectedHceCard>,
        cardId: String,
        profileId: String
    ): List<InjectedHceCard>? {
        val targetCard = cards.firstOrNull { it.id == cardId } ?: return null
        val serviceKey = targetCard.serviceKey
        return cards.map { card ->
            if (card.serviceKey != serviceKey) {
                card
            } else {
                val remaining = card.uidProfiles.filterNot { it.id == profileId }
                val activeId = if (card.activeUidProfileId == profileId) null else card.activeUidProfileId
                card.copy(uidProfiles = remaining, activeUidProfileId = activeId)
            }
        }
    }
}

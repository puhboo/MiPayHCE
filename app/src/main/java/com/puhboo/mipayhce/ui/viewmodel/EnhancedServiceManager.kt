package com.puhboo.mipayhce.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.data.model.HceServiceInfo
import com.puhboo.mipayhce.enhance.EnhanceCard
import com.puhboo.mipayhce.enhance.EnhanceProtocol
import com.puhboo.mipayhce.enhance.EnhanceServiceClient
import com.puhboo.mipayhce.enhance.EnhancedHceServiceConfig

internal object EnhancedServiceManager {

    fun createConfig(service: HceServiceInfo): EnhancedHceServiceConfig {
        val authority = service.enhanceAuthority
            ?: EnhanceProtocol.resolveAuthority(service.packageName, null)
        val colorIndex = (service.uniqueKey.hashCode() and 0x7FFFFFFF) % SharedConstants.PRESET_ACCENT_COLORS.size
        return EnhancedHceServiceConfig(
            packageName = service.packageName,
            serviceClassName = service.serviceClassName,
            appName = service.appName,
            serviceLabel = service.serviceLabel,
            enhanceAuthority = authority,
            aids = service.aids,
            enabled = true,
            accentColor = SharedConstants.PRESET_ACCENT_COLORS[colorIndex]
        )
    }

    fun backfillMetadata(
        current: List<EnhancedHceServiceConfig>,
        scannedServices: List<HceServiceInfo>
    ): List<EnhancedHceServiceConfig>? {
        if (current.isEmpty()) return null
        val byKey = scannedServices.associateBy { it.uniqueKey }
        var changed = false
        val updated = current.map { svc ->
            val info = byKey[svc.serviceKey] ?: return@map svc
            val newAuthority = info.enhanceAuthority ?: svc.enhanceAuthority
            if (svc.aids != info.aids ||
                svc.enhanceAuthority != newAuthority ||
                svc.appName != info.appName ||
                svc.serviceLabel != info.serviceLabel
            ) {
                changed = true
                svc.copy(
                    aids = info.aids,
                    enhanceAuthority = newAuthority,
                    appName = info.appName,
                    serviceLabel = info.serviceLabel
                )
            } else {
                svc
            }
        }
        return if (changed) updated else null
    }

    fun fetchCardsAndCovers(
        context: Context,
        targets: List<EnhancedHceServiceConfig>
    ): Pair<Map<String, List<EnhanceCard>>, Map<String, Bitmap>> {
        val cardsMap = HashMap<String, List<EnhanceCard>>()
        val bitmapsMap = HashMap<String, Bitmap>()
        for (svc in targets) {
            val version = EnhanceServiceClient.queryProtocolVersion(
                context = context,
                authority = svc.enhanceAuthority,
                serviceName = svc.serviceClassName
            )
            if (!EnhanceProtocol.isVersionCompatible(version)) continue
            val cards = EnhanceServiceClient.queryCards(
                context = context,
                authority = svc.enhanceAuthority,
                serviceName = svc.serviceClassName
            ) ?: continue
            cardsMap[svc.serviceKey] = cards
            for (card in cards) {
                val uri = card.coverUri ?: continue
                if (uri !in bitmapsMap) {
                    EnhanceServiceClient.decodeCoverFromUri(context, uri)?.let { bmp ->
                        bitmapsMap[uri] = bmp
                    }
                }
            }
        }
        return cardsMap to bitmapsMap
    }
}

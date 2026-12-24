package com.puhboo.mipayhce.enhance

import android.os.Bundle
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.data.model.NfcHexUtils
import org.json.JSONArray
import org.json.JSONObject

data class EnhanceCard(
    val cardId: String,
    val cardName: String = "",
    val cardUid: String? = null,
    val cardAts: String? = null,
    val coverUri: String? = null,
    val authRequirement: Int = EnhanceProtocol.AUTH_NONE,
    val accentColor: Int? = null
) {
    val displayName: String
        get() = cardName.ifBlank { cardId }

    val normalizedUidHex: String?
        get() = cardUid
            ?.let(NfcHexUtils::normalizeHex)
            ?.takeIf(NfcHexUtils::isValidUidHex)

    val formattedUidHex: String?
        get() = normalizedUidHex?.let(NfcHexUtils::formatHex)

    val normalizedAtsHex: String?
        get() = cardAts
            ?.let(NfcHexUtils::normalizeHex)
            ?.takeIf(NfcHexUtils::isValidAtsHex)

    val formattedAtsHex: String?
        get() = normalizedAtsHex?.let(NfcHexUtils::formatHex)

    val requiresBiometric: Boolean
        get() = authRequirement == EnhanceProtocol.AUTH_BIOMETRIC

    companion object {
        fun fromBundle(bundle: Bundle): EnhanceCard? {
            val cardId = bundle.getString(EnhanceProtocol.KEY_CARD_ID)?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
            val cardName = bundle.getString(EnhanceProtocol.KEY_CARD_NAME)?.trim().orEmpty()
            val cardUid = bundle.getString(EnhanceProtocol.KEY_CARD_UID)?.trim()
                ?.takeIf { it.isNotEmpty() }
            val cardAts = bundle.getString(EnhanceProtocol.KEY_CARD_ATS)?.trim()
                ?.takeIf { it.isNotEmpty() }
            val coverUri = bundle.getString(EnhanceProtocol.KEY_COVER_URI)?.trim()
                ?.takeIf { it.isNotEmpty() }
            val authRequirement = bundle.getInt(
                EnhanceProtocol.KEY_AUTH_REQUIREMENT,
                EnhanceProtocol.AUTH_NONE
            )
            val accentColor = if (bundle.containsKey(EnhanceProtocol.KEY_ACCENT_COLOR)) {
                bundle.getInt(EnhanceProtocol.KEY_ACCENT_COLOR)
            } else {
                null
            }
            return EnhanceCard(
                cardId = cardId,
                cardName = cardName,
                cardUid = cardUid,
                cardAts = cardAts,
                coverUri = coverUri,
                authRequirement = authRequirement,
                accentColor = accentColor
            )
        }
    }
}

data class EnhancedHceServiceConfig(
    val packageName: String,
    val serviceClassName: String,
    val appName: String,
    val serviceLabel: String,
    val enhanceAuthority: String,
    val aids: List<String>,
    val enabled: Boolean = true,
    val accentColor: Int = SharedConstants.PRESET_ACCENT_COLORS.first()
) {
    val serviceKey: String
        get() = "$packageName/$serviceClassName"

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("serviceClassName", serviceClassName)
        put("appName", appName)
        put("serviceLabel", serviceLabel)
        put("enhanceAuthority", enhanceAuthority)
        put("aids", JSONArray(aids))
        put("enabled", enabled)
        put("accentColor", accentColor)
    }

    companion object {
        fun fromJsonObject(obj: JSONObject): EnhancedHceServiceConfig? {
            val packageName = obj.optString("packageName", "").takeIf { it.isNotEmpty() } ?: return null
            val serviceClassName = obj.optString("serviceClassName", "").takeIf { it.isNotEmpty() } ?: return null
            val enhanceAuthority = obj.optString("enhanceAuthority", "").takeIf { it.isNotEmpty() }
                ?: EnhanceProtocol.resolveAuthority(packageName, null)
            val aidsArray = obj.optJSONArray("aids")
            val aids = buildList {
                if (aidsArray != null) {
                    for (i in 0 until aidsArray.length()) {
                        val aid = aidsArray.optString(i, "").trim()
                        if (aid.isNotEmpty()) add(aid)
                    }
                }
            }
            return EnhancedHceServiceConfig(
                packageName = packageName,
                serviceClassName = serviceClassName,
                appName = obj.optString("appName", packageName),
                serviceLabel = obj.optString("serviceLabel", serviceClassName.substringAfterLast('.')),
                enhanceAuthority = enhanceAuthority,
                aids = aids,
                enabled = obj.optBoolean("enabled", true),
                accentColor = obj.optInt("accentColor", SharedConstants.PRESET_ACCENT_COLORS.first())
            )
        }

        fun listToJson(services: List<EnhancedHceServiceConfig>): String {
            val arr = JSONArray()
            services.forEach { arr.put(it.toJsonObject()) }
            return arr.toString()
        }

        fun listFromJson(json: String?): List<EnhancedHceServiceConfig> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        fromJsonObject(item)?.let(::add)
                    }
                }
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }
}

data class ResolvedEnhancedCard(
    val service: EnhancedHceServiceConfig,
    val card: EnhanceCard
) {
    val syntheticAid: String
        get() = "${SharedConstants.ENHANCED_AID_PREFIX}${service.serviceKey}:${card.cardId}"

    val effectiveAccentColor: Int
        get() = card.accentColor ?: service.accentColor
}

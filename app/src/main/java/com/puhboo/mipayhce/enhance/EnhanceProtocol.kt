package com.puhboo.mipayhce.enhance

import com.puhboo.mipayhce.BuildConfig

object EnhanceProtocol {
    const val META_DATA_ENHANCE = "com.puhboo.mipayhce.enhance_host_apdu_service"

    val MIN_SUPPORTED_VERSION: Int = BuildConfig.EXTEND_PROTOCOL_MIN_VERSION
    val MAX_SUPPORTED_VERSION: Int = BuildConfig.EXTEND_PROTOCOL_MAX_VERSION
    val CURRENT_PROTOCOL_VERSION: Int = MAX_SUPPORTED_VERSION

    const val METHOD_GET_PROTOCOL_VERSION = "get_protocol_version"
    const val METHOD_GET_CARDS = "get_cards"
    const val METHOD_ON_CARD_SELECTED = "on_card_selected"
    const val METHOD_ON_CARD_DESELECTED = "on_card_deselected"

    const val KEY_PROTOCOL_VERSION = "protocol_version"
    const val KEY_CARDS = "cards"
    const val KEY_SERVICE_NAME = "service_name"
    const val KEY_TIMESTAMP = "timestamp"

    const val KEY_CARD_ID = "card_id"
    const val KEY_CARD_NAME = "card_name"
    const val KEY_CARD_UID = "card_uid"
    const val KEY_CARD_ATS = "card_ats"
    const val KEY_COVER_URI = "cover_uri"
    const val KEY_AUTH_REQUIREMENT = "auth_requirement"
    const val KEY_ACCENT_COLOR = "accent_color"

    const val AUTH_NONE = 0
    const val AUTH_BIOMETRIC = 1

    fun isVersionCompatible(version: Int?): Boolean {
        return version != null && version in MIN_SUPPORTED_VERSION..MAX_SUPPORTED_VERSION
    }

    fun supportedVersionRangeLabel(): String {
        return if (MIN_SUPPORTED_VERSION == MAX_SUPPORTED_VERSION) {
            "v$MIN_SUPPORTED_VERSION"
        } else {
            "v$MIN_SUPPORTED_VERSION–v$MAX_SUPPORTED_VERSION"
        }
    }

    fun resolveAuthority(packageName: String, rawMetaValue: String?): String {
        val trimmed = rawMetaValue?.trim()
        return if (trimmed.isNullOrEmpty() || trimmed.equals("true", ignoreCase = true)) {
            "$packageName.mipayhce.enhance"
        } else {
            trimmed
        }
    }
}

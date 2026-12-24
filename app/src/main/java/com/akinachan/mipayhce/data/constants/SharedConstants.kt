package com.akinachan.mipayhce.data.constants

object SharedConstants {
    const val PREFS_GROUP = "mipay_hce_config"
    const val KEY_CARDS_JSON = "injected_cards_json"
    const val KEY_ENHANCED_SERVICES_JSON = "enhanced_hce_services_json"
    const val KEY_REQUIRE_FP_WHEN_LOCKED = "require_fp_for_unlock_hce"
    const val KEY_FORCED_FP_SERVICES = "forced_fp_hce_services"
    const val KEY_WALLET_HUSH_PREFIX = "wallet_hush_"
    const val KEY_WALLET_HUSH_ENABLED = "wallet_hush_enabled"
    const val KEY_WALLET_HUSH_HIDE_UI = "wallet_hush_hide_wallet_ui"
    const val KEY_WALLET_HUSH_MUTE_AUDIO = "wallet_hush_mute_wallet_audio"
    const val KEY_WALLET_HUSH_AUTO_OPEN_PICKER = "wallet_hush_auto_open_picker"
    const val KEY_WALLET_HUSH_SOUNDS = "wallet_hush_sounds"
    const val KEY_WALLET_HUSH_ANIMATION = "wallet_hush_animation"
    const val KEY_WALLET_HUSH_ISLAND = "wallet_hush_island_notification"
    const val LOCAL_COVERS_DIR = "covers"

    const val AID_PREFIX = "MIPAY_HCE:"
    const val ENHANCED_AID_PREFIX = "MIPAY_HCE:ENH:"

    const val COVER_WIDTH = 1012
    const val COVER_HEIGHT = 638

    const val ACTION_SET_ACTIVE_HCE = "com.akinachan.mipayhce.ACTION_SET_ACTIVE_HCE"
    const val EXTRA_ACTIVE = "active"
    const val EXTRA_PACKAGE_NAME = "package_name"
    const val EXTRA_SERVICE_NAME = "service_name"
    const val EXTRA_CARD_ID = "card_id"
    const val EXTRA_CARD_NAME = "card_name"
    const val EXTRA_AIDS = "aids"
    const val EXTRA_CUSTOM_UID = "custom_uid"
    const val EXTRA_CUSTOM_ATS = "custom_ats"
    const val EXTRA_PERSISTENT = "persistent"

    const val PKG_TSM_CLIENT = "com.miui.tsmclient"
    const val PKG_ANDROID_NFC = "com.android.nfc"
    const val PKG_GOOGLE_NFC = "com.google.android.nfc"
    const val PKG_GOOGLE_WALLET = "com.google.android.apps.walletnfcrel"

    const val ACTIVE_TARGET_TTL_MS = 65_000L

    fun isSyntheticAid(aid: String?): Boolean =
        aid != null && aid.startsWith(AID_PREFIX)

    val PRESET_ACCENT_COLORS = listOf(
        0xFF1A73E8.toInt(), // Material Blue
        0xFF0B57D0.toInt(), // Deep Blue
        0xFF006A6A.toInt(), // Teal
        0xFF146C2E.toInt(), // Emerald
        0xFF6750A4.toInt(), // M3 Violet
        0xFFB3261E.toInt(), // Crimson
        0xFFC25E00.toInt(), // Amber Orange
        0xFF2B2D42.toInt()  // Slate Dark
    )
}

package com.puhboo.mipayhce.data.model

import org.json.JSONObject

data class UidProfile(
    val id: String,
    val name: String,
    val uidHex: String
) {
    val byteLength: Int
        get() = uidHex.length / 2

    fun formattedHex(): String {
        return NfcHexUtils.formatHex(uidHex)
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("uidHex", uidHex)
    }

    companion object {
        fun normalizeHex(raw: String): String = NfcHexUtils.normalizeHex(raw)

        fun isValidHex(hex: String): Boolean = NfcHexUtils.isValidUidHex(hex)

        fun fromJsonObject(obj: JSONObject): UidProfile? {
            val id = obj.optString("id", "").takeIf { it.isNotEmpty() } ?: return null
            val hex = normalizeHex(obj.optString("uidHex", ""))
            if (!isValidHex(hex)) return null
            val name = obj.optString("name", "").ifBlank { NfcHexUtils.formatHex(hex) }
            return UidProfile(id = id, name = name, uidHex = hex)
        }
    }
}

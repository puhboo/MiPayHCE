package com.puhboo.mipayhce.xposed.common.nfc.state

import com.puhboo.mipayhce.data.constants.SharedConstants

data class ActiveHceTarget(
    val packageName: String,
    val serviceName: String,
    val cardId: String,
    val cardName: String,
    val aids: List<String>,
    val customUidHex: String?,
    val customAtsHex: String? = null,
    val activatedAtMs: Long,
    val persistent: Boolean = false
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (persistent) return false
        return nowMs - activatedAtMs > SharedConstants.ACTIVE_TARGET_TTL_MS
    }
}

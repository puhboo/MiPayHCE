package com.puhboo.mipayhce.data.model

data class HceServiceInfo(
    val packageName: String,
    val serviceClassName: String,
    val appName: String,
    val serviceLabel: String,
    val description: String,
    val aids: List<String>,
    val category: String,
    val requireDeviceUnlock: Boolean,
    val isEnhanced: Boolean = false,
    val enhanceAuthority: String? = null,
    val enhanceVersion: Int? = null,
    val isEnhanceCompatible: Boolean = false
) {
    val uniqueKey: String
        get() = "$packageName/$serviceClassName"
}

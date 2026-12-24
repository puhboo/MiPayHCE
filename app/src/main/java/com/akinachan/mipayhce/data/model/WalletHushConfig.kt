package com.akinachan.mipayhce.data.model

data class WalletHushConfig(
    val enabled: Boolean = true,
    val hideWalletUi: Boolean = true,
    val muteWalletAudio: Boolean = true,
    val autoOpenPicker: Boolean = true,
    val tapSounds: Boolean = true,
    val tapAnimation: Boolean = true,
    val islandNotification: Boolean = true
)

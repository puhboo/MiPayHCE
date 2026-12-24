package com.akinachan.mipayhce.xposed.wallethush

import android.content.SharedPreferences
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.WalletHushConfig
import com.akinachan.mipayhce.xposed.MiPayHceModule
import io.github.libxposed.api.XposedModule

internal class WalletHushSettings(private val module: XposedModule) {

    @Volatile
    var config: WalletHushConfig = WalletHushConfig()
        private set

    private var prefs: SharedPreferences? = null

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key.startsWith(SharedConstants.KEY_WALLET_HUSH_PREFIX)) {
            reload()
            module.log(Log.INFO, MiPayHceModule.TAG, "Wallet Hush settings updated: $config")
        }
    }

    fun init() {
        try {
            val remote = module.getRemotePreferences(SharedConstants.PREFS_GROUP)
            prefs = remote
            remote.registerOnSharedPreferenceChangeListener(listener)
            reload()
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to init Wallet Hush settings", t)
        }
    }

    private fun reload() {
        val p = prefs ?: return
        config = try {
            WalletHushConfig(
                enabled = p.getBoolean(SharedConstants.KEY_WALLET_HUSH_ENABLED, true),
                hideWalletUi = p.getBoolean(SharedConstants.KEY_WALLET_HUSH_HIDE_UI, true),
                muteWalletAudio = p.getBoolean(SharedConstants.KEY_WALLET_HUSH_MUTE_AUDIO, true),
                autoOpenPicker = p.getBoolean(SharedConstants.KEY_WALLET_HUSH_AUTO_OPEN_PICKER, true),
                tapSounds = p.getBoolean(SharedConstants.KEY_WALLET_HUSH_SOUNDS, true),
                tapAnimation = p.getBoolean(SharedConstants.KEY_WALLET_HUSH_ANIMATION, true),
                islandNotification = p.getBoolean(SharedConstants.KEY_WALLET_HUSH_ISLAND, true)
            )
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to read Wallet Hush settings", t)
            config
        }
    }
}

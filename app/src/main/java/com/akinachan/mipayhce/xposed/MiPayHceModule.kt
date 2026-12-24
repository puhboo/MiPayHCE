package com.akinachan.mipayhce.xposed

import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.xposed.common.HyperOsVersion
import com.akinachan.mipayhce.xposed.hyperos3.nfc.NfcServiceHook as HyperOs3NfcServiceHook
import com.akinachan.mipayhce.xposed.hyperos3.tsm.TsmClientHook as HyperOs3TsmClientHook
import com.akinachan.mipayhce.xposed.hyperos4.nfc.NfcServiceHook as HyperOs4NfcServiceHook
import com.akinachan.mipayhce.xposed.hyperos4.tsm.TsmClientHook as HyperOs4TsmClientHook
import com.akinachan.mipayhce.xposed.wallethush.WalletHushController
import com.akinachan.mipayhce.xposed.wallethush.WalletHushSettings
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

class MiPayHceModule : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        val process = param.processName
        if (process != SharedConstants.PKG_TSM_CLIENT &&
            process != SharedConstants.PKG_ANDROID_NFC &&
            process != SharedConstants.PKG_GOOGLE_NFC &&
            process != SharedConstants.PKG_GOOGLE_WALLET
        ) {
            detach()
            return
        }
        log(Log.INFO, TAG, "Loaded in process: $process")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val isHyperOs4 = HyperOsVersion.isHyperOs4OrHigher()
        val branch = if (isHyperOs4) "hyperos4" else "hyperos3"
        val osDesc = HyperOsVersion.describe()
        val walletHushSettings = WalletHushSettings(this).also { it.init() }
        val walletHush = WalletHushController(this, walletHushSettings)

        when (param.packageName) {
            SharedConstants.PKG_TSM_CLIENT -> {
                log(Log.INFO, TAG, "Installing TSM client hooks (branch=$branch, os=$osDesc)")
                if (isHyperOs4) {
                    HyperOs4TsmClientHook(this).install(param.classLoader)
                } else {
                    HyperOs3TsmClientHook(this).install(param.classLoader)
                }
                walletHush.installTsmHooks(param.classLoader)
            }

            SharedConstants.PKG_ANDROID_NFC,
            SharedConstants.PKG_GOOGLE_NFC -> {
                log(Log.INFO, TAG, "Installing NFC service hooks in ${param.packageName} (branch=$branch, os=$osDesc)")
                if (isHyperOs4) {
                    HyperOs4NfcServiceHook(this).install(param.classLoader)
                } else {
                    HyperOs3NfcServiceHook(this).install(param.classLoader)
                }
                walletHush.installNfcParserHooks(param.classLoader)
            }

            SharedConstants.PKG_GOOGLE_WALLET -> {
                log(Log.INFO, TAG, "Installing Wallet Hush hooks in ${param.packageName}")
                walletHush.installWalletHooks(param.classLoader)
            }
        }
    }

    companion object {
        const val TAG = "MiPayHCE"
    }
}

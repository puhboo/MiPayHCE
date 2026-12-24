package com.puhboo.mipayhce.xposed.common.nfc.state

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.data.model.NfcHexUtils
import com.puhboo.mipayhce.xposed.MiPayHceModule
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

internal class NfcTargetStateManager(
    private val module: XposedModule,
    private val isMiWalletSelected: () -> Boolean,
    private val onApplyTarget: (target: ActiveHceTarget, reason: String) -> Unit,
    private val onRestoreEse: (reason: String) -> Unit,
    private val onSuspendToNativeWallet: (reason: String) -> Unit
) {
    @Volatile
    private var defaultTarget: ActiveHceTarget? = null

    @Volatile
    private var transientTarget: ActiveHceTarget? = null

    private val routingHijacked = AtomicBoolean(false)
    private val expiryHandler = Handler(Looper.getMainLooper())
    private val expiryRunnable = Runnable {
        clearTransientTarget("ttl_expired")
    }

    fun isDefaultOnlyActive(): Boolean = isMiWalletSelected() && defaultTarget != null && transientTarget == null

    fun currentValidTarget(): ActiveHceTarget? {
        if (!isMiWalletSelected()) return null
        val t = transientTarget
        if (t != null) {
            if (t.isExpired()) {
                clearTransientTarget("ttl_expired")
                return defaultTarget
            }
            return t
        }
        return defaultTarget
    }

    fun onBroadcastReceived(intent: Intent) {
        if (intent.action != SharedConstants.ACTION_SET_ACTIVE_HCE) return
        val isActive = intent.getBooleanExtra(SharedConstants.EXTRA_ACTIVE, false)
        val persistent = intent.getBooleanExtra(SharedConstants.EXTRA_PERSISTENT, false)
        if (!isActive) {
            if (persistent) {
                clearDefaultTarget("default_clear")
            } else {
                clearTransientTarget("broadcast_clear")
            }
            return
        }

        val pkg = intent.getStringExtra(SharedConstants.EXTRA_PACKAGE_NAME) ?: return
        val svc = intent.getStringExtra(SharedConstants.EXTRA_SERVICE_NAME) ?: return
        val cardId = intent.getStringExtra(SharedConstants.EXTRA_CARD_ID).orEmpty()
        val cardName = intent.getStringExtra(SharedConstants.EXTRA_CARD_NAME).orEmpty()
        val aids = intent.getStringArrayListExtra(SharedConstants.EXTRA_AIDS) ?: emptyList()
        val customUidHex = intent.getStringExtra(SharedConstants.EXTRA_CUSTOM_UID)
            ?.let(NfcHexUtils::normalizeHex)
            ?.takeIf(NfcHexUtils::isValidUidHex)
        val customAtsHex = intent.getStringExtra(SharedConstants.EXTRA_CUSTOM_ATS)
            ?.let(NfcHexUtils::normalizeHex)
            ?.takeIf(NfcHexUtils::isValidAtsHex)

        val target = ActiveHceTarget(
            packageName = pkg,
            serviceName = svc,
            cardId = cardId,
            cardName = cardName,
            aids = aids,
            customUidHex = customUidHex,
            customAtsHex = customAtsHex,
            activatedAtMs = System.currentTimeMillis(),
            persistent = persistent
        )

        val miWallet = isMiWalletSelected()
        val prevEffective = currentValidTarget()
        if (persistent) {
            defaultTarget = target
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Default persistent HCE target set: $cardName ($pkg/$svc), aids=${aids.size}, uid=${customUidHex ?: "random(default)"}, ats=${customAtsHex ?: "default"}"
            )
            if (!miWallet) {
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Default HCE target stored while system wallet is not Mi Wallet; waiting for switch back"
                )
                return
            }
            if (transientTarget == null) {
                if (routingHijacked.get() && isSameRoutingConfig(prevEffective, target)) {
                    module.log(
                        Log.INFO,
                        MiPayHceModule.TAG,
                        "Default HCE target unchanged; keeping active NFCC routing"
                    )
                } else {
                    activateRouting(target, "activate:default:$cardName")
                }
            } else {
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Default HCE target stored while transient target (${transientTarget?.cardName}) is active"
                )
            }
        } else {
            if (!miWallet) {
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Ignoring transient HCE activation ($cardName) because system wallet is not Mi Wallet"
                )
                return
            }
            transientTarget = target
            expiryHandler.removeCallbacks(expiryRunnable)
            expiryHandler.postDelayed(expiryRunnable, SharedConstants.ACTIVE_TARGET_TTL_MS)
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Transient HCE target set: $cardName ($pkg/$svc), aids=${aids.size}, uid=${customUidHex ?: "random(default)"}, ats=${customAtsHex ?: "default"}"
            )
            if (routingHijacked.get() && isSameRoutingConfig(prevEffective, target)) {
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Transient HCE target matches active routing; skipping NFCC reset"
                )
            } else {
                activateRouting(target, "activate:$cardName")
            }
        }
    }

    fun onSystemWalletChanged(isMiWallet: Boolean) {
        if (!isMiWallet) {
            expiryHandler.removeCallbacks(expiryRunnable)
            transientTarget = null
            routingHijacked.set(false)
            onSuspendToNativeWallet("wallet_switched_away_from_mi")
            return
        }
        val def = defaultTarget
        if (transientTarget == null && def != null) {
            module.log(Log.INFO, MiPayHceModule.TAG, "System wallet switched to Mi Wallet; activating default HCE target: ${def.cardName}")
            activateRouting(def, "activate:wallet_switched_to_mi:${def.cardName}")
        }
    }

    private fun activateRouting(target: ActiveHceTarget, reason: String) {
        routingHijacked.set(true)
        onApplyTarget(target, reason)
    }

    private fun clearTransientTarget(reason: String) {
        expiryHandler.removeCallbacks(expiryRunnable)
        val prevTransient = transientTarget
        if (prevTransient != null) {
            module.log(Log.INFO, MiPayHceModule.TAG, "Cleared transient HCE target ($reason)")
        }
        transientTarget = null

        if (!isMiWalletSelected()) {
            routingHijacked.set(false)
            return
        }

        val def = defaultTarget
        if (def != null) {
            if (prevTransient != null && !(routingHijacked.get() && isSameRoutingConfig(prevTransient, def))) {
                module.log(Log.INFO, MiPayHceModule.TAG, "Restoring default HCE target: ${def.cardName}")
                activateRouting(def, "activate:default:${def.cardName}")
            } else if (prevTransient != null) {
                module.log(
                    Log.INFO,
                    MiPayHceModule.TAG,
                    "Default HCE target matches cleared transient target; keeping active NFCC routing"
                )
            }
            return
        }

        restoreEseIfNeeded(reason)
    }

    private fun clearDefaultTarget(reason: String) {
        if (defaultTarget != null) {
            module.log(Log.INFO, MiPayHceModule.TAG, "Cleared default persistent HCE target ($reason)")
        }
        defaultTarget = null

        if (!isMiWalletSelected()) {
            routingHijacked.set(false)
            return
        }

        if (transientTarget == null) {
            restoreEseIfNeeded(reason)
        }
    }

    private fun restoreEseIfNeeded(reason: String) {
        if (routingHijacked.compareAndSet(true, false)) {
            onRestoreEse(reason)
        }
    }

    private fun isSameRoutingConfig(a: ActiveHceTarget?, b: ActiveHceTarget?): Boolean {
        if (a == null || b == null) return false
        return a.packageName == b.packageName &&
            a.serviceName == b.serviceName &&
            a.cardId == b.cardId &&
            a.aids == b.aids &&
            a.customUidHex == b.customUidHex &&
            a.customAtsHex == b.customAtsHex
    }
}

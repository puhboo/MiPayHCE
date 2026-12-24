package com.puhboo.mipayhce.xposed.common.nfc.routing

import android.os.Handler
import android.util.Log
import com.puhboo.mipayhce.data.model.NfcHexUtils
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.ReflectUtils
import com.puhboo.mipayhce.xposed.common.nfc.NciNativeBridge
import com.puhboo.mipayhce.xposed.common.nfc.state.ActiveHceTarget
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class NfcRoutingController(private val module: XposedModule) {

    @Volatile
    var isNfcEnabledMethod: Method? = null

    @Volatile
    var getNciVersionMethod: Method? = null

    @Volatile
    var computeRoutingParametersMethod: Method? = null

    @Volatile
    var commitRoutingMethod: Method? = null

    @Volatile
    var applyRoutingExtMethod: Method? = null

    private val routingLock = Any()
    private val uidModified = AtomicBoolean(false)
    private val atsModified = AtomicBoolean(false)
    private val routingExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-Routing").apply { isDaemon = true }
    }

    fun applyHostProtocolAndTechRouting(nfcService: Any?) {
        val instance = nfcService ?: return
        try {
            val deviceHost = ReflectUtils.getField(instance, "mDeviceHost") ?: return
            val setRoutingEntry = deviceHost.javaClass.methods.firstOrNull { m ->
                m.name == "setRoutingEntry" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes.all { it == Int::class.javaPrimitiveType }
            } ?: return

            val nciVersion = try {
                (getNciVersionMethod?.invoke(instance) as? Int) ?: -1
            } catch (_: Throwable) {
                -1
            }
            if (nciVersion == 16) {
                setRoutingEntry.invoke(deviceHost, 2, 32, ROUTE_HOST, POWER_STATE_HOST_ALL)
                setRoutingEntry.invoke(deviceHost, 2, 4, ROUTE_HOST, 1)
            }
            // Type 2 = protocol route, Value 1 = ISO-DEP, Route = 0 (HOST), Power = 0x11 (unlocked + lockscreen)
            setRoutingEntry.invoke(deviceHost, 2, 1, ROUTE_HOST, POWER_STATE_HOST_ALL)
            // Type 1 = tech route, Value 7 = Tech A/B/F, Route = 0 (HOST), Power = 0x11 (matches setDefaultWallet(0))
            setRoutingEntry.invoke(deviceHost, 1, 7, ROUTE_HOST, POWER_STATE_HOST_ALL)
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Applied HOST Protocol(ISO-DEP) + Tech(A/B/F) routing (power=0x${POWER_STATE_HOST_ALL.toString(16)}, nci=$nciVersion)"
            )
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to apply HOST protocol/tech routing", t)
        }
    }

    fun reapplyNfccRouting(
        nfcServiceProvider: () -> Any?,
        activeTargetProvider: () -> ActiveHceTarget?,
        reason: String
    ) {
        routingExecutor.execute {
            synchronized(routingLock) {
                val instance = nfcServiceProvider() ?: run {
                    module.log(Log.WARN, MiPayHceModule.TAG, "reapplyNfccRouting($reason) skipped: NfcService instance is null")
                    return@execute
                }
                val enabled = try {
                    (isNfcEnabledMethod?.invoke(instance) as? Boolean) ?: false
                } catch (_: Throwable) {
                    false
                }
                if (!enabled) {
                    module.log(Log.INFO, MiPayHceModule.TAG, "reapplyNfccRouting($reason) skipped: NFC disabled")
                    return@execute
                }

                module.log(Log.INFO, MiPayHceModule.TAG, "reapplyNfccRouting($reason): start")
                try {
                    val deviceHost = ReflectUtils.getField(instance, "mDeviceHost")
                    val target = activeTargetProvider()
                    val isActivate = reason.startsWith("activate:")
                    val desiredUidBytes = if (isActivate) {
                        target?.customUidHex
                            ?.takeIf(NfcHexUtils::isValidUidHex)
                            ?.let(NfcHexUtils::parseHexBytes)
                    } else {
                        null
                    }
                    val desiredAtsBytes = if (isActivate) {
                        target?.customAtsHex
                            ?.takeIf(NfcHexUtils::isValidAtsHex)
                            ?.let(NfcHexUtils::parseHexBytes)
                    } else {
                        null
                    }

                    // Per Android/NCI spec:
                    // - On activate with custom UID -> set LA_NFCID1 to custom bytes
                    // - On activate with default UID -> explicitly reset LA_NFCID1 (len=0) to random UID
                    // - On restore -> reset LA_NFCID1 (len=0) if modified
                    val shouldUpdateUid = isActivate || uidModified.compareAndSet(true, false)
                    // - On activate with custom ATS -> set LA_HIST_BY / LI_A_RATS_TB1 / LI_A_RATS_TC1
                    // - On activate without custom ATS or on restore -> reset only if previously modified
                    val shouldUpdateAts = (isActivate && desiredAtsBytes != null) || atsModified.compareAndSet(true, false)

                    if (deviceHost != null) {
                        val clearEntry = deviceHost.javaClass.methods.firstOrNull { m ->
                            m.name == "clearRoutingEntry" &&
                                m.parameterTypes.size == 1 &&
                                m.parameterTypes[0] == Int::class.javaPrimitiveType
                        }
                        clearEntry?.invoke(deviceHost, 7)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyNfccRouting: mDeviceHost is null")
                    }

                    val aidRoutingManager = ReflectUtils.getField(instance, "mAidRoutingManager")
                    if (aidRoutingManager != null) {
                        aidRoutingManager.javaClass.methods.firstOrNull {
                            it.name == "onNfccRoutingTableCleared" && it.parameterTypes.isEmpty()
                        }?.invoke(aidRoutingManager)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyNfccRouting: mAidRoutingManager is null")
                    }

                    val cardEmulationManager = ReflectUtils.getField(instance, "mCardEmulationManager")
                    if (cardEmulationManager != null) {
                        cardEmulationManager.javaClass.methods.firstOrNull {
                            it.name == "onNfcEnabled" && it.parameterTypes.isEmpty()
                        }?.invoke(cardEmulationManager)
                    } else {
                        module.log(Log.WARN, MiPayHceModule.TAG, "reapplyNfccRouting: mCardEmulationManager is null")
                    }

                    computeRoutingParametersMethod?.invoke(instance)
                    if (isActivate) {
                        try {
                            val handler = ReflectUtils.getField(instance, "mHandler") as? Handler
                            // Msg 1001 = TECH AUTO RECOVERY -> setDiscoveryTech(3, 3847), matching setDefaultWallet(0)
                            handler?.sendEmptyMessage(MSG_TECH_AUTO_RECOVERY)
                        } catch (t: Throwable) {
                            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send MSG_TECH_AUTO_RECOVERY", t)
                        }
                    }
                    commitRoutingMethod?.invoke(instance)

                    // Apply LA_NFCID1 and ATS parameters after routing commits so routing/recovery cannot clobber them.
                    if (shouldUpdateUid || shouldUpdateAts) {
                        val discoveryPaused = setDiscoveryEnabled(instance, deviceHost, false)
                        if (shouldUpdateUid) {
                            val rc = if (desiredUidBytes != null) {
                                uidModified.set(true)
                                NciNativeBridge.setUid(desiredUidBytes)
                            } else {
                                if (isActivate) uidModified.set(true)
                                NciNativeBridge.setUid(null)
                            }
                            val label = if (desiredUidBytes != null) "custom=${target?.customUidHex}" else "random(default)"
                            module.log(
                                Log.INFO,
                                MiPayHceModule.TAG,
                                "NCI LA_NFCID1 $label -> rc=$rc (paused=$discoveryPaused)"
                            )
                        }
                        if (shouldUpdateAts) {
                            val atsRc = if (desiredAtsBytes != null) {
                                atsModified.set(true)
                                NciNativeBridge.setAts(desiredAtsBytes)
                            } else {
                                NciNativeBridge.setAts(null)
                            }
                            val atsLabel = if (desiredAtsBytes != null) "custom=${target?.customAtsHex}" else "default"
                            module.log(
                                Log.INFO,
                                MiPayHceModule.TAG,
                                "NCI ATS $atsLabel -> rc=$atsRc (paused=$discoveryPaused)"
                            )
                        }
                        try {
                            Thread.sleep(30L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        if (discoveryPaused) {
                            setDiscoveryEnabled(instance, deviceHost, true)
                        }
                    }
                    module.log(Log.INFO, MiPayHceModule.TAG, "reapplyNfccRouting($reason): done")
                } catch (t: Throwable) {
                    module.log(Log.ERROR, MiPayHceModule.TAG, "reapplyNfccRouting($reason) failed", t)
                }
            }
        }
    }

    fun resetNativeUidAndAtsIfNeeded(
        nfcServiceProvider: () -> Any?,
        reason: String
    ) {
        routingExecutor.execute {
            synchronized(routingLock) {
                val shouldResetUid = uidModified.compareAndSet(true, false)
                val shouldResetAts = atsModified.compareAndSet(true, false)
                if (!shouldResetUid && !shouldResetAts) {
                    return@execute
                }
                val instance = nfcServiceProvider() ?: run {
                    module.log(Log.WARN, MiPayHceModule.TAG, "resetNativeUidAndAtsIfNeeded($reason) skipped: NfcService instance is null")
                    return@execute
                }
                val enabled = try {
                    (isNfcEnabledMethod?.invoke(instance) as? Boolean) ?: false
                } catch (_: Throwable) {
                    false
                }
                if (!enabled) {
                    module.log(Log.INFO, MiPayHceModule.TAG, "resetNativeUidAndAtsIfNeeded($reason) skipped: NFC disabled")
                    return@execute
                }

                try {
                    val deviceHost = ReflectUtils.getField(instance, "mDeviceHost")
                    val discoveryPaused = setDiscoveryEnabled(instance, deviceHost, false)
                    if (shouldResetUid) {
                        val rc = NciNativeBridge.setUid(null)
                        module.log(Log.INFO, MiPayHceModule.TAG, "NCI LA_NFCID1 reset(random) [$reason] -> rc=$rc (paused=$discoveryPaused)")
                    }
                    if (shouldResetAts) {
                        val atsRc = NciNativeBridge.setAts(null)
                        module.log(Log.INFO, MiPayHceModule.TAG, "NCI ATS reset(default) [$reason] -> rc=$atsRc (paused=$discoveryPaused)")
                    }
                    try {
                        Thread.sleep(30L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    if (discoveryPaused) {
                        setDiscoveryEnabled(instance, deviceHost, true)
                    }
                } catch (t: Throwable) {
                    module.log(Log.ERROR, MiPayHceModule.TAG, "resetNativeUidAndAtsIfNeeded($reason) failed", t)
                }
            }
        }
    }

    private fun setDiscoveryEnabled(nfcService: Any, deviceHost: Any?, enable: Boolean): Boolean {
        return try {
            val applyExt = applyRoutingExtMethod
            if (applyExt != null) {
                applyExt.invoke(nfcService, enable)
                true
            } else if (!enable && deviceHost != null) {
                val disable = deviceHost.javaClass.methods.firstOrNull {
                    it.name == "disableDiscovery" && it.parameterTypes.isEmpty()
                }
                disable?.invoke(deviceHost)
                disable != null
            } else {
                false
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "setDiscoveryEnabled($enable) failed", t)
            false
        }
    }

    companion object {
        const val ROUTE_HOST = 0
        const val ROUTE_ESE = 1
        // 0x01 (screen-on unlocked) | 0x08 (screen-off unlocked) | 0x10 (screen-on locked) | 0x20 (screen-off locked)
        const val POWER_STATE_HOST_ALL = 0x39
        const val HOST_DEFAULT_ROUTE_ENTRY = (ROUTE_HOST shl 8) or POWER_STATE_HOST_ALL

        const val AID_INFO_EXACT = 0x00
        const val AID_INFO_PREFIX = 0x10
        const val AID_INFO_SUBSET = 0x20

        private const val MSG_TECH_AUTO_RECOVERY = 1001
    }
}

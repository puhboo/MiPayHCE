package com.puhboo.mipayhce.xposed.hyperos4.nfc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.ReflectUtils
import com.puhboo.mipayhce.xposed.common.nfc.forward.HceApduForwarder
import com.puhboo.mipayhce.xposed.common.nfc.routing.NfcRoutingController
import com.puhboo.mipayhce.xposed.common.nfc.state.ActiveHceTarget
import com.puhboo.mipayhce.xposed.common.nfc.state.NfcTargetStateManager
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.HashMap
import java.util.concurrent.atomic.AtomicBoolean

class NfcServiceHook(private val module: XposedModule) {

    @Volatile
    private var nfcContext: Context? = null

    @Volatile
    private var nfcServiceInstance: Any? = null

    private var sendDataMethod: Method? = null
    private var getDefaultSeSettingMethod: Method? = null
    private var aidEntryCtor: Constructor<*>? = null

    @Volatile
    private var forwarder: HceApduForwarder? = null

    @Volatile
    private var sessionIntercepted: Boolean = false

    @Volatile
    private var walletSwitchBypass: Boolean = false

    @Volatile
    private var lastRfOnSentMs: Long = 0L

    private val bypassDefaultSeSpoof = ThreadLocal<Boolean>()
    private val receiverRegistered = AtomicBoolean(false)
    private val deferredHandler = Handler(Looper.getMainLooper())
    private val pendingActionLock = Any()

    @Volatile
    private var pendingPostSessionAction: (() -> Unit)? = null

    private val pendingSessionTimeoutRunnable = Runnable {
        flushPendingRoutingAction("rf_session_timeout")
    }
    private val routingController = NfcRoutingController(module)

    private val stateManager: NfcTargetStateManager = NfcTargetStateManager(
        module = module,
        isMiWalletSelected = ::isMiWalletSelected,
        onApplyTarget = { target, reason ->
            executeOrDeferRoutingAction(reason) {
                val effectiveTarget = stateManager.currentValidTarget() ?: target
                sessionIntercepted = false
                forwarder?.unbind()
                forwarder = null

                routingController.reapplyNfccRouting(
                    nfcServiceProvider = { nfcServiceInstance },
                    activeTargetProvider = { stateManager.currentValidTarget() },
                    reason = reason
                )

                try {
                    ensureForwarder(effectiveTarget).prepareBind()
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to pre-bind HCE service", t)
                }
            }
        },
        onRestoreEse = { reason ->
            executeOrDeferRoutingAction("restore:$reason") {
                sessionIntercepted = false
                forwarder?.unbind()
                forwarder = null

                routingController.reapplyNfccRouting(
                    nfcServiceProvider = { nfcServiceInstance },
                    activeTargetProvider = { stateManager.currentValidTarget() },
                    reason = "restore:$reason"
                )
            }
        },
        onSuspendToNativeWallet = { reason ->
            deferredHandler.removeCallbacks(pendingSessionTimeoutRunnable)
            synchronized(pendingActionLock) {
                pendingPostSessionAction = null
            }
            sessionIntercepted = false
            forwarder?.unbind()
            forwarder = null
            routingController.resetNativeUidAndAtsIfNeeded(
                nfcServiceProvider = { nfcServiceInstance },
                reason = reason
            )
        }
    )

    private val activeHceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) {
                stateManager.onBroadcastReceived(intent)
            }
        }
    }

    fun install(classLoader: ClassLoader) {
        hookNfcService(classLoader)
        hookAidRoutingManager(classLoader)
        hookHostEmulationManager(classLoader)
    }

    private fun hookNfcService(classLoader: ClassLoader) {
        try {
            val nfcServiceClass = classLoader.loadClass("com.android.nfc.NfcService")

            sendDataMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "sendData" && m.parameterTypes.size == 1 && m.parameterTypes[0] == ByteArray::class.java
            }?.apply { isAccessible = true }

            routingController.isNfcEnabledMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "isNfcEnabled" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.getNciVersionMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "getNciVersion" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.computeRoutingParametersMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "computeRoutingParameters" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.commitRoutingMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "commitRouting" && m.parameterTypes.isEmpty()
            }?.apply { isAccessible = true }

            routingController.applyRoutingExtMethod = nfcServiceClass.declaredMethods.firstOrNull { m ->
                m.name == "applyRouting_ext" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }?.apply { isAccessible = true }

            for (ctor in nfcServiceClass.declaredConstructors) {
                module.hook(ctor).intercept { chain ->
                    val result = chain.proceed()
                    captureNfcService(chain.thisObject, chain.args)
                    result
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getDefaultSeSetting" && it.parameterTypes.isEmpty()
            }?.let { m ->
                getDefaultSeSettingMethod = m.apply { isAccessible = true }
                module.hook(m).intercept { chain ->
                    if (bypassDefaultSeSpoof.get() != true && stateManager.currentValidTarget() != null) {
                        return@intercept NfcRoutingController.ROUTE_HOST
                    }
                    chain.proceed()
                }
            }

            // External callers (e.g. MiNfcAdapter.getSeRouting() from com.miui.tsmclient) must see
            // the real system default wallet setting, otherwise DoubleClickActivity prompts to set
            // Mi Wallet as default. Also observe setSeRouting(int) so switching to HCE Wallet
            // suspends MiPayHCE and restores native Android behavior (routing, UID/ATS, RF_ON).
            var getSeRoutingHooked = false
            var setSeRoutingHooked = false

            fun tryHookMiNfcAdapterMethods(candidateClass: Class<*>) {
                if (!getSeRoutingHooked) {
                    candidateClass.declaredMethods.firstOrNull {
                        it.name == "getSeRouting" && it.parameterTypes.isEmpty()
                    }?.let { getSeRouting ->
                        module.hook(getSeRouting).intercept { chain ->
                            bypassDefaultSeSpoof.set(true)
                            try {
                                chain.proceed()
                            } finally {
                                bypassDefaultSeSpoof.remove()
                            }
                        }
                        getSeRoutingHooked = true
                        module.log(Log.INFO, MiPayHceModule.TAG, "Installed getSeRouting() bypass on ${candidateClass.simpleName}")
                    }
                }

                if (!setSeRoutingHooked) {
                    candidateClass.declaredMethods.firstOrNull {
                        it.name == "setSeRouting" &&
                            it.parameterTypes.size == 1 &&
                            it.parameterTypes[0] == Int::class.javaPrimitiveType
                    }?.let { setSeRouting ->
                        module.hook(setSeRouting).intercept { chain ->
                            val seId = (chain.getArg(0) as? Int) ?: -1
                            walletSwitchBypass = true
                            val result = try {
                                chain.proceed()
                            } finally {
                                walletSwitchBypass = false
                            }
                            val nowMiWallet = isMiWalletSelected()
                            module.log(
                                Log.INFO,
                                MiPayHceModule.TAG,
                                "System wallet changed: seId=$seId, isMiWallet=$nowMiWallet"
                            )
                            stateManager.onSystemWalletChanged(nowMiWallet)
                            result
                        }
                        setSeRoutingHooked = true
                        module.log(Log.INFO, MiPayHceModule.TAG, "Installed setSeRouting(int) listener on ${candidateClass.simpleName}")
                    }
                }
            }

            try {
                val miNfcAdapterClass = classLoader.loadClass("com.android.nfc.NfcService\$MiNfcAdapterService")
                tryHookMiNfcAdapterMethods(miNfcAdapterClass)
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Direct MiNfcAdapterService lookup failed, falling back to declaredClasses", t)
            }

            if (!getSeRoutingHooked || !setSeRoutingHooked) {
                for (innerClass in nfcServiceClass.declaredClasses) {
                    try {
                        tryHookMiNfcAdapterMethods(innerClass)
                    } catch (_: Throwable) {
                    }
                    if (getSeRoutingHooked && setSeRoutingHooked) break
                }
            }
            if (!getSeRoutingHooked) {
                module.log(Log.WARN, MiPayHceModule.TAG, "getSeRouting() not found in NfcService inner classes")
            }
            if (!setSeRoutingHooked) {
                module.log(Log.WARN, MiPayHceModule.TAG, "setSeRouting(int) not found in NfcService inner classes")
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "GetDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (stateManager.currentValidTarget() != null) return@intercept NfcRoutingController.HOST_DEFAULT_ROUTE_ENTRY
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "getConfiguredDefaultRouteEntry" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (stateManager.currentValidTarget() != null) return@intercept NfcRoutingController.HOST_DEFAULT_ROUTE_ENTRY
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeAndSetRoutingParameters" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (stateManager.currentValidTarget() != null) {
                        routingController.applyHostProtocolAndTechRouting(chain.thisObject)
                        return@intercept null
                    }
                    chain.proceed()
                }
            }

            nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "computeDiscoveryParameters" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val result = chain.proceed() ?: return@intercept null
                    val screenState = (chain.getArg(0) as? Int) ?: 0
                    if (screenState >= 2 && stateManager.currentValidTarget() != null) {
                        val readerParams = ReflectUtils.getField(chain.thisObject, "mReaderModeParams")
                        if (readerParams == null) {
                            ReflectUtils.setField(result, "mEnableHostRouting", true)
                        }
                    }
                    result
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed NfcService hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook NfcService", t)
        }
    }

    private fun hookAidRoutingManager(classLoader: ClassLoader) {
        try {
            val armClass = classLoader.loadClass("com.android.nfc.cardemulation.AidRoutingManager")
            val aidEntryClass = classLoader.loadClass("com.android.nfc.cardemulation.AidRoutingManager\$AidEntry")
            aidEntryCtor = aidEntryClass.getDeclaredConstructor(armClass).apply { isAccessible = true }

            val configureMethod = armClass.declaredMethods.firstOrNull { m ->
                m.name == "configureRouting" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == HashMap::class.java &&
                    m.parameterTypes[1] == Boolean::class.javaPrimitiveType
            } ?: return

            module.hook(configureMethod).intercept { chain ->
                val target = stateManager.currentValidTarget() ?: return@intercept chain.proceed()
                val manager = chain.thisObject ?: return@intercept chain.proceed()
                val originalMap = chain.getArg(0) as? HashMap<*, *> ?: return@intercept chain.proceed()

                val modifiedMap = HashMap<String, Any>()
                for ((rawKey, rawValue) in originalMap) {
                    val aid = rawKey as? String ?: continue
                    val entry = rawValue ?: continue
                    val isOnHost = (ReflectUtils.getField(entry, "isOnHost") as? Boolean) == true
                    if (isOnHost) {
                        ReflectUtils.setField(entry, "route", NfcRoutingController.ROUTE_HOST)
                        ReflectUtils.setField(entry, "power", NfcRoutingController.POWER_STATE_HOST_ALL)
                        modifiedMap[aid] = entry
                    }
                }

                val ctor = aidEntryCtor
                if (ctor != null) {
                    for (rawAid in target.aids) {
                        val aid = rawAid.trim().uppercase()
                        if (aid.isEmpty()) continue
                        val entry = ctor.newInstance(manager)
                        ReflectUtils.setField(entry, "isOnHost", true)
                        ReflectUtils.setField(entry, "offHostSE", null)
                        ReflectUtils.setField(entry, "route", NfcRoutingController.ROUTE_HOST)
                        ReflectUtils.setField(entry, "power", NfcRoutingController.POWER_STATE_HOST_ALL)
                        val aidInfo = when {
                            aid.endsWith("*") -> NfcRoutingController.AID_INFO_PREFIX
                            aid.endsWith("#") -> NfcRoutingController.AID_INFO_SUBSET
                            else -> NfcRoutingController.AID_INFO_EXACT
                        }
                        ReflectUtils.setField(entry, "aidInfo", aidInfo)
                        modifiedMap[aid] = entry
                    }
                }

                val force = (chain.getArg(1) as? Boolean) ?: false
                chain.proceed(arrayOf<Any?>(modifiedMap, force))
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed AidRoutingManager hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook AidRoutingManager", t)
        }
    }

    private fun hookHostEmulationManager(classLoader: ClassLoader) {
        try {
            val hemClass = classLoader.loadClass("com.android.nfc.cardemulation.HostEmulationManager")

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationActivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val target = stateManager.currentValidTarget()
                    if (target != null) {
                        sessionIntercepted = true
                        val defaultOnly = stateManager.isDefaultOnlyActive()
                        module.log(
                            Log.INFO,
                            MiPayHceModule.TAG,
                            "HCE activated -> ${target.cardName} (defaultOnly=$defaultOnly)"
                        )
                        ensureForwarder(target).prepareBind()
                        if (defaultOnly) {
                            triggerTsmRfOnEvent()
                        }
                    } else {
                        sessionIntercepted = false
                    }
                    chain.proceed()
                }
            }

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationData" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == ByteArray::class.java
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val target = stateManager.currentValidTarget() ?: return@intercept chain.proceed()
                    val apdu = chain.getArg(0) as? ByteArray ?: return@intercept chain.proceed()
                    sessionIntercepted = true
                    module.log(Log.INFO, MiPayHceModule.TAG, "HCE APDU -> ${target.cardName}, len=${apdu.size}")
                    ensureForwarder(target).forwardApdu(apdu)
                    null
                }
            }

            hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationDeactivated" && it.parameterTypes.isEmpty()
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (sessionIntercepted) {
                        module.log(Log.INFO, MiPayHceModule.TAG, "HCE deactivated")
                        forwarder?.onDeactivated()
                        sessionIntercepted = false
                    }
                    flushPendingRoutingAction("rf_deactivated")
                    chain.proceed()
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed HostEmulationManager hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook HostEmulationManager", t)
        }
    }

    private fun captureNfcService(instance: Any?, args: List<Any?>) {
        if (instance != null) {
            nfcServiceInstance = instance
        }
        val ctx = args.firstOrNull { it is Context } as? Context
            ?: instance?.let { ReflectUtils.getField(it, "mContext") as? Context }
        if (ctx != null) {
            nfcContext = ctx
            registerReceiverIfNeeded(ctx)
        }
    }

    private fun registerReceiverIfNeeded(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        try {
            val filter = IntentFilter(SharedConstants.ACTION_SET_ACTIVE_HCE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(activeHceReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(activeHceReceiver, filter)
            }
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to register receiver", t)
        }
    }

    private fun triggerTsmRfOnEvent() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRfOnSentMs < RF_ON_DEBOUNCE_MS) return
        lastRfOnSentMs = now
        val ctx = nfcContext ?: return
        try {
            val rfOnIntent = Intent("com.miui.nfc.action.RF_ON").apply {
                setPackage(SharedConstants.PKG_TSM_CLIENT)
                putExtra("event_source", "key_rf_on")
            }
            ctx.startService(rfOnIntent)
            module.log(Log.INFO, MiPayHceModule.TAG, "Triggered TSM RF_ON event for default HCE card")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to send RF_ON event to TSM client", t)
        }
    }

    private fun ensureForwarder(target: ActiveHceTarget): HceApduForwarder {
        val existing = forwarder
        if (existing != null && existing.matches(target)) {
            return existing
        }
        existing?.unbind()
        val ctx = nfcContext ?: throw IllegalStateException("NfcService context not yet captured")
        return HceApduForwarder(module, ctx, target, ::sendResponseToNfcc).also { forwarder = it }
    }

    private fun sendResponseToNfcc(data: ByteArray) {
        val svc = nfcServiceInstance ?: return
        val method = sendDataMethod ?: return
        try {
            method.invoke(svc, data)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "NfcService.sendData failed", t)
        }
    }

    private fun isMiWalletSelected(): Boolean {
        if (walletSwitchBypass) return false
        val svc = nfcServiceInstance ?: return false
        val method = getDefaultSeSettingMethod ?: return false
        bypassDefaultSeSpoof.set(true)
        return try {
            val realSe = method.invoke(svc) as? Int
            realSe == NfcRoutingController.ROUTE_ESE
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to read real default SE setting", t)
            false
        } finally {
            bypassDefaultSeSpoof.remove()
        }
    }

    private fun executeOrDeferRoutingAction(reason: String, action: () -> Unit) {
        if (sessionIntercepted) {
            synchronized(pendingActionLock) {
                pendingPostSessionAction = action
            }
            deferredHandler.removeCallbacks(pendingSessionTimeoutRunnable)
            deferredHandler.postDelayed(pendingSessionTimeoutRunnable, RF_SESSION_DEFER_TIMEOUT_MS)
            module.log(
                Log.INFO,
                MiPayHceModule.TAG,
                "Deferring routing update ($reason) while RF session is active"
            )
            return
        }
        action()
    }

    private fun flushPendingRoutingAction(trigger: String) {
        deferredHandler.removeCallbacks(pendingSessionTimeoutRunnable)
        val action = synchronized(pendingActionLock) {
            pendingPostSessionAction.also { pendingPostSessionAction = null }
        } ?: return
        module.log(Log.INFO, MiPayHceModule.TAG, "Flushing deferred routing update ($trigger)")
        action()
    }

    companion object {
        private const val RF_ON_DEBOUNCE_MS = 2_000L
        private const val RF_SESSION_DEFER_TIMEOUT_MS = 5_000L
    }
}

package com.puhboo.mipayhce.xposed.hyperos4.tsm.store

import android.content.Context
import android.util.Log
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.tsm.bridge.TsmActivationNotifier
import com.puhboo.mipayhce.xposed.common.tsm.store.OrphanCardReconciler
import com.puhboo.mipayhce.xposed.common.tsm.store.TsmCardStore
import io.github.libxposed.api.XposedModule
import java.util.concurrent.Executors

internal class TsmOrphanCardCleaner(
    private val module: XposedModule,
    private val cardStore: TsmCardStore,
    private val notifier: TsmActivationNotifier
) : OrphanCardReconciler {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var appClassLoader: ClassLoader? = null

    @Volatile
    private var lastReconcileMs: Long = 0L

    private val reconcileLock = Any()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-GC").apply { isDaemon = true }
    }

    override fun attachContext(context: Context?, classLoader: ClassLoader, triggerReconcile: Boolean) {
        if (context != null) {
            appContext = context.applicationContext ?: context
        }
        appClassLoader = classLoader
        if (triggerReconcile) {
            scheduleReconcile()
        }
    }

    override fun scheduleReconcile(force: Boolean) {
        val ctx = appContext ?: return
        val cl = appClassLoader ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastReconcileMs < RECONCILE_DEBOUNCE_MS) {
            return
        }
        lastReconcileMs = now
        executor.execute {
            reconcile(cl, ctx)
        }
    }

    private fun reconcile(classLoader: ClassLoader, context: Context) {
        synchronized(reconcileLock) {
            val validAllStandardAids = cardStore.getAllCards().map { it.syntheticAid }.toSet()
            val validEnabledStandardAids = cardStore.getEnabledCards().map { it.syntheticAid }.toSet()
            val configuredEnhancedKeys = cardStore.getAllEnhancedServices().map { it.serviceKey }.toSet()
            val enabledEnhancedKeys = cardStore.getEnabledEnhancedServices().map { it.serviceKey }.toSet()
            val validEnhancedAids = cardStore.getCachedEnhancedCards().map { it.syntheticAid }.toSet()
            val confirmedEnhancedKeys = cardStore.getConfirmedEnhancedServiceKeys()

            fun isDeletedSyntheticAid(aid: String): Boolean {
                if (!SharedConstants.isSyntheticAid(aid)) return false
                if (aid.startsWith(SharedConstants.ENHANCED_AID_PREFIX)) {
                    val serviceKey = aid
                        .removePrefix(SharedConstants.ENHANCED_AID_PREFIX)
                        .substringBeforeLast(':')
                    if (serviceKey !in configuredEnhancedKeys) return true
                    // Only GC missing enhanced cards once get_cards succeeded in this session.
                    if (serviceKey in confirmedEnhancedKeys && aid !in validEnhancedAids) return true
                    return false
                }
                return aid !in validAllStandardAids
            }

            fun isDisabledOrDeletedSyntheticAid(aid: String): Boolean {
                if (!SharedConstants.isSyntheticAid(aid)) return false
                if (isDeletedSyntheticAid(aid)) return true
                if (aid.startsWith(SharedConstants.ENHANCED_AID_PREFIX)) {
                    val serviceKey = aid
                        .removePrefix(SharedConstants.ENHANCED_AID_PREFIX)
                        .substringBeforeLast(':')
                    return serviceKey !in enabledEnhancedKeys
                }
                return aid !in validEnabledStandardAids
            }

            gcGeofences(classLoader, context, ::isDeletedSyntheticAid)
            gcCustomTimeRules(classLoader, context, ::isDeletedSyntheticAid)
            gcActiveAndDefaultState(classLoader, context, ::isDisabledOrDeletedSyntheticAid)
        }
    }

    private fun gcGeofences(
        classLoader: ClassLoader,
        context: Context,
        isDeleted: (String) -> Boolean
    ) {
        try {
            val fenceMapClass = classLoader.loadClass("com.miui.tsmclient.geofence.b")
            val loadMethod = fenceMapClass.getDeclaredMethod("k", Context::class.java)
                .apply { isAccessible = true }
            val fenceMapObj = loadMethod.invoke(null, context) ?: return

            val mapField = fenceMapClass.declaredFields.firstOrNull { f ->
                f.name == "a" || f.name == "f11081a" || f.name == "f11289a" || Map::class.java.isAssignableFrom(f.type)
            }?.apply { isAccessible = true } ?: return

            val rawMap = mapField.get(fenceMapObj) as? Map<*, *> ?: return
            val deletedAids = rawMap.keys
                .mapNotNull { it as? String }
                .filter(isDeleted)
            if (deletedAids.isEmpty()) return

            val geoManagerClass = classLoader.loadClass("com.miui.tsmclient.geofence.g")
            val geoManager = geoManagerClass.getDeclaredMethod("p").apply { isAccessible = true }.invoke(null)
                ?: return
            val removeByAid = geoManagerClass.getDeclaredMethod("i", String::class.java)
                .apply { isAccessible = true }

            for (aid in deletedAids) {
                try {
                    removeByAid.invoke(geoManager, aid)
                    module.log(Log.INFO, MiPayHceModule.TAG, "GC geofences for deleted HCE card: $aid")
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to GC geofences for $aid", t)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Geofence GC skipped", t)
        }
    }

    private fun gcCustomTimeRules(
        classLoader: ClassLoader,
        context: Context,
        isDeleted: (String) -> Boolean
    ) {
        try {
            val mgrClass = classLoader.loadClass("com.miui.tsmclient.entity.RfCardsCustomTimeManager")
            val mgr = mgrClass.getDeclaredMethod("getInstance", Context::class.java)
                .apply { isAccessible = true }
                .invoke(null, context) ?: return
            val cardsMap = mgrClass.getDeclaredMethod("getCustomTimeCards")
                .apply { isAccessible = true }
                .invoke(mgr) as? Map<*, *> ?: return
            val deletedAids = cardsMap.keys
                .mapNotNull { it as? String }
                .filter(isDeleted)
            if (deletedAids.isEmpty()) return

            val deleteMethod = mgrClass.getDeclaredMethod("delete", String::class.java)
                .apply { isAccessible = true }
            for (aid in deletedAids) {
                try {
                    deleteMethod.invoke(mgr, aid)
                    module.log(Log.INFO, MiPayHceModule.TAG, "GC custom time rule for deleted HCE card: $aid")
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to GC custom time rule for $aid", t)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Custom time rule GC skipped", t)
        }
    }

    private fun gcActiveAndDefaultState(
        classLoader: ClassLoader,
        context: Context,
        isDisabledOrDeleted: (String) -> Boolean
    ) {
        var needInitSeCards = false
        try {
            val prefClass = classLoader.loadClass("com.miui.tsmclient.util.w2")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            val getRfData = prefClass.getDeclaredMethod("h", Context::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val rfData = getRfData.invoke(null, context, false)
            val defaultAid = rfData?.javaClass?.getDeclaredMethod("getAid")
                ?.apply { isAccessible = true }
                ?.invoke(rfData) as? String

            if (defaultAid != null && isDisabledOrDeleted(defaultAid)) {
                val saveRfData = prefClass.getDeclaredMethod(
                    "v",
                    Context::class.java,
                    cardInfoClass,
                    Boolean::class.javaPrimitiveType
                ).apply { isAccessible = true }
                saveRfData.invoke(null, context, null, false)
                module.log(Log.INFO, MiPayHceModule.TAG, "GC cleared default RF card pref: $defaultAid")
                needInitSeCards = true
            }

            val getString = prefClass.getDeclaredMethod(
                "j",
                Context::class.java,
                String::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val quickAid = getString.invoke(null, context, "key_rf_intelligent_quick_card_aid", null) as? String
            if (quickAid != null && isDisabledOrDeleted(quickAid)) {
                val removeKey = prefClass.getDeclaredMethod("t", Context::class.java, String::class.java)
                    .apply { isAccessible = true }
                removeKey.invoke(null, context, "key_rf_intelligent_quick_card_aid")
                module.log(Log.INFO, MiPayHceModule.TAG, "GC cleared quick pick card pref: $quickAid")
                needInitSeCards = true
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Default card pref GC skipped", t)
        }

        try {
            val recordClass = classLoader.loadClass("com.miui.tsmclient.service.InternalDaemonService\$a")
            val record = recordClass.getDeclaredMethod("f", Context::class.java)
                .apply { isAccessible = true }
                .invoke(null, context)
            val activeAid = record?.let {
                recordClass.getDeclaredMethod("d").apply { isAccessible = true }.invoke(it) as? String
            }
            if (activeAid != null && isDisabledOrDeleted(activeAid)) {
                recordClass.getDeclaredMethod("c").apply { isAccessible = true }.invoke(record)
                notifier.deactivateDefault(context)
                module.log(Log.INFO, MiPayHceModule.TAG, "GC cleared ActivateRecord & released default HCE routing: $activeAid")
                needInitSeCards = true
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "ActivateRecord GC skipped", t)
        }

        if (needInitSeCards) {
            try {
                val daemonClass = classLoader.loadClass("com.miui.tsmclient.service.DaemonService")
                val initMethod = daemonClass.getDeclaredMethod("i", Context::class.java)
                    .apply { isAccessible = true }
                initMethod.invoke(null, context)
                module.log(Log.INFO, MiPayHceModule.TAG, "GC triggered INIT_SE_CARDS after HCE card removal/disable")
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "GC failed to trigger INIT_SE_CARDS", t)
            }
        }
    }

    companion object {
        private const val RECONCILE_DEBOUNCE_MS = 500L
    }
}

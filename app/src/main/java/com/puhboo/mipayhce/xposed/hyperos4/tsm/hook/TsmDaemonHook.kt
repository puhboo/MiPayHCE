package com.puhboo.mipayhce.xposed.hyperos4.tsm.hook

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.ReflectUtils
import com.puhboo.mipayhce.xposed.common.tsm.bridge.TsmActivationNotifier
import com.puhboo.mipayhce.xposed.common.tsm.store.OrphanCardReconciler
import com.puhboo.mipayhce.xposed.common.tsm.store.TsmCardStore
import com.puhboo.mipayhce.xposed.common.tsm.store.TsmSyntheticCardFactory
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method

internal class TsmDaemonHook(
    private val module: XposedModule,
    private val cardStore: TsmCardStore,
    private val notifier: TsmActivationNotifier,
    private val orphanCleaner: OrphanCardReconciler
) {
    private var activateRecordGetInstance: Method? = null
    private var activateRecordGetAid: Method? = null
    private var activateRecordSave: Method? = null
    private var activateRecordClear: Method? = null
    private var deactivateCurrentMethod: Method? = null
    private val lastActivatedAidInG3 = ThreadLocal<String?>()

    fun install(classLoader: ClassLoader) {
        resolveActivateRecordMethods(classLoader)
        hookInternalDaemonBinder(classLoader)
        hookNfcEventMonitorService(classLoader)
    }

    private fun resolveActivateRecordMethods(classLoader: ClassLoader) {
        try {
            val recordClass = classLoader.loadClass("com.miui.tsmclient.service.InternalDaemonService\$a")
            activateRecordGetInstance = recordClass.getDeclaredMethod("f", Context::class.java)
                .apply { isAccessible = true }
            activateRecordGetAid = recordClass.getDeclaredMethod("d")
                .apply { isAccessible = true }
            activateRecordSave = recordClass.getDeclaredMethod(
                "h",
                String::class.java,
                String::class.java,
                Long::class.javaPrimitiveType
            ).apply { isAccessible = true }
            activateRecordClear = recordClass.getDeclaredMethod("c")
                .apply { isAccessible = true }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to resolve InternalDaemonService\$a", t)
        }
    }

    private fun hookInternalDaemonBinder(classLoader: ClassLoader) {
        try {
            val binderClass = classLoader.loadClass("com.miui.tsmclient.service.InternalDaemonService\$b")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            deactivateCurrentMethod = try {
                binderClass.getDeclaredMethod("k4", Context::class.java, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                null
            }

            // e4(CardInfo, long, boolean) - private activateCard
            try {
                val e4 = binderClass.getDeclaredMethod(
                    "e4",
                    cardInfoClass,
                    Long::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
                module.hook(e4).intercept { chain ->
                    val cardInfo = chain.getArg(0) ?: return@intercept chain.proceed()
                    val time = (chain.getArg(1) as? Long) ?: System.currentTimeMillis()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    val ctx = getBinderContext(chain.thisObject)

                    if (SharedConstants.isSyntheticAid(aid)) {
                        val activated = activateSyntheticCard(ctx, classLoader, aid!!, time)
                        return@intercept activated
                    }

                    if (ctx != null) {
                        notifier.deactivateDefault(ctx)
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook InternalDaemonService\$b.e4", t)
            }

            // o3(Intent) - AIDL CARD_ACTIVATE
            try {
                val o3 = binderClass.getDeclaredMethod("o3", Intent::class.java)
                module.hook(o3).intercept { chain ->
                    val intent = chain.getArg(0) as? Intent ?: return@intercept chain.proceed()
                    val ctx = getBinderContext(chain.thisObject)
                    intent.setExtrasClassLoader(cardInfoClass.classLoader)
                    val extras = intent.extras ?: Bundle()
                    @Suppress("DEPRECATION")
                    val cardInfo = extras.getParcelable<Parcelable>("card_info") ?: return@intercept chain.proceed()
                    val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                    val time = extras.getLong("extra_time", System.currentTimeMillis())

                    if (SharedConstants.isSyntheticAid(aid)) {
                        val prevAid = getActiveRecordAid(ctx)
                        if (!prevAid.isNullOrEmpty() && !SharedConstants.isSyntheticAid(prevAid) && ctx != null) {
                            try {
                                deactivateCurrentMethod?.invoke(chain.thisObject, ctx, false)
                            } catch (t: Throwable) {
                                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to deactivate previous eSE card $prevAid", t)
                            }
                        }
                        return@intercept activateSyntheticCard(ctx, classLoader, aid!!, time)
                    }

                    if (ctx != null) {
                        notifier.deactivateDefault(ctx)
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook InternalDaemonService\$b.o3", t)
            }

            // G3(Intent) - AIDL INIT_SE_CARDS (runs on default card change, NFC toggle, boot, geofence)
            try {
                val g3 = binderClass.getDeclaredMethod("G3", Intent::class.java)
                module.hook(g3).intercept { chain ->
                    lastActivatedAidInG3.set(null)
                    try {
                        val result = chain.proceed()
                        val ctx = getBinderContext(chain.thisObject) ?: return@intercept result
                        orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = true)
                        val activeAid = getActiveRecordAid(ctx)
                        if (SharedConstants.isSyntheticAid(activeAid)) {
                            val alreadyActivated = lastActivatedAidInG3.get() == activeAid
                            if (!alreadyActivated) {
                                // G3 skips calling e4 when ActivateRecord already matches str2 (e.g. NFC toggle / reboot).
                                // Always re-broadcast persistent default HCE target to keep com.android.nfc in sync.
                                module.log(Log.INFO, MiPayHceModule.TAG, "INIT_SE_CARDS re-syncing default HCE card: $activeAid")
                                activateSyntheticCard(ctx, classLoader, activeAid!!, System.currentTimeMillis())
                            }
                        } else {
                            notifier.deactivateDefault(ctx)
                        }
                        result
                    } finally {
                        lastActivatedAidInG3.remove()
                    }
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook InternalDaemonService\$b.G3", t)
            }

            // k4(Context, boolean) - deactivate current card
            deactivateCurrentMethod?.let { k4 ->
                module.hook(k4).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val activeAid = getActiveRecordAid(ctx)
                    if (SharedConstants.isSyntheticAid(activeAid)) {
                        notifier.deactivateDefault(ctx)
                        clearActiveRecord(ctx)
                        return@intercept true
                    }
                    chain.proceed()
                }
            }

            // j4(Context, String) - deactivate specific AID
            try {
                val j4 = binderClass.getDeclaredMethod("j4", Context::class.java, String::class.java)
                module.hook(j4).intercept { chain ->
                    val ctx = chain.getArg(0) as? Context ?: return@intercept chain.proceed()
                    val aid = chain.getArg(1) as? String
                    if (SharedConstants.isSyntheticAid(aid)) {
                        notifier.deactivateDefault(ctx)
                        if (getActiveRecordAid(ctx) == aid) {
                            clearActiveRecord(ctx)
                        }
                        return@intercept true
                    }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook InternalDaemonService\$b.j4", t)
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed InternalDaemonService hooks")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook InternalDaemonService\$b", t)
        }
    }

    private fun hookNfcEventMonitorService(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.service.NfcEventMonitorService")
            val method = cls.getDeclaredMethod("q")
            module.hook(method).intercept { chain ->
                if (cardStore.getEnabledCards().isNotEmpty() ||
                    cardStore.getEnabledEnhancedServices().isNotEmpty()
                ) {
                    return@intercept true
                }
                chain.proceed()
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed NfcEventMonitorService.q() hook")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook NfcEventMonitorService.q()", t)
        }
    }

    private fun activateSyntheticCard(
        ctx: Context?,
        classLoader: ClassLoader,
        aid: String,
        timeMs: Long
    ): Boolean {
        cardStore.reloadCards()
        cardStore.reloadEnhancedServices()
        cardStore.refreshEnhancedCards(ctx)

        val ok = notifier.activateBySyntheticAid(ctx, classLoader, cardStore, aid, persistent = true)
        if (ok && ctx != null) {
            lastActivatedAidInG3.set(aid)
            saveActiveRecord(ctx, aid, timeMs)
        }
        return ok
    }

    private fun getBinderContext(binder: Any?): Context? {
        if (binder == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "InternalDaemonService\$b binder is null")
            return null
        }
        val ref = (ReflectUtils.getField(binder, "a") as? WeakReference<*>)
            ?: (ReflectUtils.getField(binder, "f11906a") as? WeakReference<*>)
            ?: (ReflectUtils.getField(binder, "f12145a") as? WeakReference<*>)
            ?: try {
                binder.javaClass.declaredFields
                    .firstOrNull { WeakReference::class.java.isAssignableFrom(it.type) }
                    ?.let { f ->
                        f.isAccessible = true
                        f.get(binder) as? WeakReference<*>
                    }
            } catch (_: Throwable) {
                null
            }
        val ctx = ref?.get() as? Context
        if (ctx == null) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to resolve Context from InternalDaemonService\$b")
        }
        return ctx
    }

    private fun getActiveRecordAid(context: Context?): String? {
        if (context == null) return null
        return try {
            val record = activateRecordGetInstance?.invoke(null, context) ?: return null
            activateRecordGetAid?.invoke(record) as? String
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveActiveRecord(context: Context, aid: String, timeMs: Long) {
        try {
            val record = activateRecordGetInstance?.invoke(null, context) ?: return
            activateRecordSave?.invoke(record, aid, TsmSyntheticCardFactory.CARD_TYPE_MIFARE, timeMs)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to save ActivateRecord for $aid", t)
        }
    }

    private fun clearActiveRecord(context: Context) {
        try {
            val record = activateRecordGetInstance?.invoke(null, context) ?: return
            activateRecordClear?.invoke(record)
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to clear ActivateRecord", t)
        }
    }
}

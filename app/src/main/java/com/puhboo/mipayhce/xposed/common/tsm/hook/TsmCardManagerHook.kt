package com.puhboo.mipayhce.xposed.common.tsm.hook

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.ReflectUtils
import com.puhboo.mipayhce.xposed.common.tsm.store.TsmCardStore
import com.puhboo.mipayhce.xposed.common.tsm.store.OrphanCardReconciler
import com.puhboo.mipayhce.xposed.common.tsm.store.TsmSyntheticCardFactory
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor

internal class TsmCardManagerHook(
    private val module: XposedModule,
    private val cardStore: TsmCardStore,
    private val orphanCleaner: OrphanCardReconciler
) {
    private var baseResponseCtor: Constructor<*>? = null

    fun install(classLoader: ClassLoader) {
        try {
            val responseClass = classLoader.loadClass("com.miui.tsmclient.model.h")
            baseResponseCtor = responseClass.getDeclaredConstructor(
                Int::class.javaPrimitiveType,
                Array<Any>::class.java
            ).apply { isAccessible = true }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to resolve BaseResponse(int, Object[])", t)
        }

        hookHasCard(classLoader)
        hookGetAll(classLoader)
        hookCardInfoGetAids(classLoader)
        hookEditorPutGuards(classLoader)
        hookManagerPutGuards(classLoader)
        hookWriteAndCloudOperations(classLoader)
    }

    private fun hookHasCard(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val method = cls.getDeclaredMethod("hasCard")
            module.hook(method).intercept { chain ->
                if (cardStore.getEnabledCards().isNotEmpty() ||
                    cardStore.getEnabledEnhancedServices().isNotEmpty()
                ) {
                    return@intercept true
                }
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook CardInfoManager.hasCard", t)
        }
    }

    private fun hookGetAll(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cacheLauncherClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager\$CacheLauncher")
            val method = cls.getDeclaredMethod("getAll", cacheLauncherClass)
            module.hook(method).intercept { chain ->
                @Suppress("UNCHECKED_CAST")
                val result = chain.proceed() as? MutableList<Any?> ?: return@intercept chain.proceed()

                val ctx = ReflectUtils.getField(chain.thisObject, "mContext") as? Context
                cardStore.reloadCards()
                cardStore.reloadEnhancedServices()
                cardStore.refreshEnhancedCards(ctx)
                orphanCleaner.attachContext(ctx, classLoader, triggerReconcile = ctx != null)

                val enabled = cardStore.getEnabledCards()
                val enhancedCards = cardStore.getCachedEnhancedCards()
                if (enabled.isEmpty() && enhancedCards.isEmpty()) {
                    return@intercept result
                }

                val existingAids = HashSet<String>()
                for (item in result) {
                    val aid = item?.let { ReflectUtils.getField(it, "mAid") as? String }
                    if (aid != null) existingAids.add(aid)
                }

                val merged = ArrayList<Any?>(result.size + enabled.size + enhancedCards.size)
                merged.addAll(result)

                for (card in enabled) {
                    if (existingAids.add(card.syntheticAid)) {
                        TsmSyntheticCardFactory.createForStandard(module, ctx, classLoader, card, cardStore)
                            ?.let { merged.add(it) }
                    }
                }
                for (resolved in enhancedCards) {
                    if (existingAids.add(resolved.syntheticAid)) {
                        TsmSyntheticCardFactory.createForEnhanced(module, classLoader, resolved, cardStore)
                            ?.let { merged.add(it) }
                    }
                }
                merged
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed CardInfoManager.getAll read-only injection")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook CardInfoManager.getAll", t)
        }
    }

    private fun hookCardInfoGetAids(classLoader: ClassLoader) {
        try {
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val getAidsMethod = cardInfoClass.getDeclaredMethod("getAids")
            module.hook(getAidsMethod).intercept { chain ->
                val cardInfo = chain.thisObject ?: return@intercept chain.proceed()
                val mAid = ReflectUtils.getField(cardInfo, "mAid") as? String
                if (!SharedConstants.isSyntheticAid(mAid)) {
                    return@intercept chain.proceed()
                }
                val realAids = cardStore.getRealAidsForSyntheticAid(mAid)
                    .map { it.trim().uppercase().trimEnd('*', '#') }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (realAids.isNotEmpty()) {
                    ArrayList(realAids)
                } else {
                    arrayListOf(mAid)
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed CardInfo.getAids hook for smart select matching")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook CardInfo.getAids", t)
        }
    }

    private fun hookEditorPutGuards(classLoader: ClassLoader) {
        try {
            val editorClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager\$Editor")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            editorClass.declaredMethods.firstOrNull {
                it.name == "put" && it.parameterTypes.size == 1 && it.parameterTypes[0] == cardInfoClass
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (isSyntheticCardInfo(chain.getArg(0))) {
                        return@intercept chain.thisObject
                    }
                    chain.proceed()
                }
            }

            editorClass.declaredMethods.firstOrNull {
                it.name == "put" && it.parameterTypes.size == 1 && it.parameterTypes[0] == List::class.java
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val list = chain.getArg(0) as? List<*> ?: return@intercept chain.proceed()
                    val filtered = list.filterNot { isSyntheticCardInfo(it) }
                    if (filtered.size == list.size) {
                        return@intercept chain.proceed()
                    }
                    if (filtered.isEmpty()) {
                        return@intercept chain.thisObject
                    }
                    chain.proceed(arrayOf<Any?>(filtered))
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed CardInfoManager\$Editor write barriers")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook CardInfoManager\$Editor.put", t)
        }
    }

    private fun hookManagerPutGuards(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            cls.declaredMethods.firstOrNull {
                it.name == "put" && it.parameterTypes.size == 1 && it.parameterTypes[0] == cardInfoClass
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    if (isSyntheticCardInfo(chain.getArg(0))) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            }

            cls.declaredMethods.firstOrNull {
                it.name == "put" && it.parameterTypes.size == 1 && it.parameterTypes[0] == List::class.java
            }?.let { m ->
                module.hook(m).intercept { chain ->
                    val list = chain.getArg(0) as? List<*> ?: return@intercept chain.proceed()
                    val filtered = list.filterNot { isSyntheticCardInfo(it) }
                    if (filtered.size == list.size) {
                        return@intercept chain.proceed()
                    }
                    if (filtered.isEmpty()) {
                        return@intercept null
                    }
                    chain.proceed(arrayOf<Any?>(filtered))
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook CardInfoManager.put guards", t)
        }
    }

    private fun hookWriteAndCloudOperations(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")

            val guardedSignatures: List<Pair<String, Array<Class<*>>>> = listOf(
                "updateCards" to arrayOf(cardInfoClass, Bundle::class.java),
                "updateCards" to arrayOf(cardInfoClass),
                "update" to arrayOf(cardInfoClass, Bundle::class.java),
                "deleteCard" to arrayOf(cardInfoClass, Bundle::class.java),
                "processCard" to arrayOf(cardInfoClass),
                "issue" to arrayOf(cardInfoClass, Bundle::class.java),
                "transferOut" to arrayOf(cardInfoClass, Bundle::class.java),
                "returnCard" to arrayOf(cardInfoClass, Bundle::class.java)
            )

            for ((name, params) in guardedSignatures) {
                val method = try {
                    cls.getDeclaredMethod(name, *params)
                } catch (_: NoSuchMethodException) {
                    continue
                }
                module.hook(method).intercept { chain ->
                    if (isSyntheticCardInfo(chain.getArg(0))) {
                        module.log(
                            Log.INFO,
                            MiPayHceModule.TAG,
                            "Blocked CardInfoManager.$name on synthetic HCE card"
                        )
                        return@intercept createUnsupportedResponse()
                    }
                    chain.proceed()
                }
            }
            module.log(Log.INFO, MiPayHceModule.TAG, "Installed CardInfoManager cloud/SE operation barriers")
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook CardInfoManager write/cloud methods", t)
        }
    }

    private fun isSyntheticCardInfo(obj: Any?): Boolean {
        if (obj == null) return false
        val mAid = ReflectUtils.getField(obj, "mAid") as? String
        return SharedConstants.isSyntheticAid(mAid)
    }

    private fun createUnsupportedResponse(): Any? {
        return try {
            baseResponseCtor?.newInstance(-2, emptyArray<Any>())
        } catch (_: Throwable) {
            null
        }
    }
}

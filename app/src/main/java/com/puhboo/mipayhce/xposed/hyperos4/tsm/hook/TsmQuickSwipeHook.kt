package com.puhboo.mipayhce.xposed.hyperos4.tsm.hook

import android.app.Activity
import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.util.Log
import android.view.View
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.ReflectUtils
import com.puhboo.mipayhce.xposed.common.tsm.bridge.TsmActivationNotifier
import com.puhboo.mipayhce.xposed.common.tsm.render.TsmSlideViewRenderer
import com.puhboo.mipayhce.xposed.common.tsm.store.TsmCardStore
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal class TsmQuickSwipeHook(
    private val module: XposedModule,
    private val cardStore: TsmCardStore,
    private val renderer: TsmSlideViewRenderer,
    private val notifier: TsmActivationNotifier
) {
    fun install(classLoader: ClassLoader) {
        hookSlideViewRender(classLoader)
        hookSettingsPreferenceIcons(classLoader)
        hookSimpleSwipeNotificationIcon(classLoader)
        hookCardRequiresFingerprint(classLoader)
        hookCardActivation(classLoader)
        hookDeactivationLifecycle(classLoader)
    }

    private fun hookSlideViewRender(classLoader: ClassLoader) {
        try {
            val slideViewClass = classLoader.loadClass("com.miui.tsmclient.ui.widget.SlideView")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val method = slideViewClass.declaredMethods.firstOrNull { m ->
                m.parameterTypes.size == 1 && m.parameterTypes[0] == cardInfoClass
            } ?: return

            module.hook(method).intercept { chain ->
                val cardInfo = chain.getArg(0)
                val aid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                val view = chain.thisObject as? View ?: return@intercept chain.proceed()

                val injectedCard = cardStore.findCardByAid(aid)
                if (injectedCard != null) {
                    renderer.renderInjectedSlideView(view, injectedCard)
                    return@intercept null
                }

                val enhancedCard = cardStore.findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    renderer.renderEnhancedSlideView(view, enhancedCard)
                    return@intercept null
                }

                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SlideView", t)
        }
    }

    private fun hookSettingsPreferenceIcons(classLoader: ClassLoader) {
        val preferenceTargets = listOf(
            "com.miui.tsmclient.ui.widget.ServerIconRadioButtonPreference" to "f1",
            "com.miui.tsmclient.ui.widget.ExtendTextPreference" to "g1"
        )
        for ((className, methodName) in preferenceTargets) {
            try {
                val prefClass = classLoader.loadClass(className)
                val loadIconMethod = prefClass.getDeclaredMethod(methodName, String::class.java, Int::class.javaPrimitiveType)
                val getContextMethod = findPreferenceMethod(prefClass, "n", emptyArray())
                    ?: findPreferenceMethod(prefClass, "getContext", emptyArray())
                val setIconMethod = findPreferenceMethod(prefClass, "C0", arrayOf(Drawable::class.java))
                    ?: findPreferenceMethod(prefClass, "setIcon", arrayOf(Drawable::class.java))

                module.hook(loadIconMethod).intercept { chain ->
                    val aid = chain.getArg(0) as? String
                    if (!SharedConstants.isSyntheticAid(aid)) {
                        return@intercept chain.proceed()
                    }
                    val pref = chain.thisObject ?: return@intercept chain.proceed()
                    val ctx = try {
                        getContextMethod?.invoke(pref) as? Context
                    } catch (_: Throwable) {
                        null
                    } ?: return@intercept chain.proceed()

                    val drawable = renderer.createSettingsIconDrawable(ctx, aid!!, cardStore)
                        ?: return@intercept chain.proceed()
                    try {
                        setIconMethod?.invoke(pref, drawable)
                        return@intercept null
                    } catch (_: Throwable) {
                        return@intercept chain.proceed()
                    }
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook icon loader on $className", t)
            }
        }
    }

    private fun hookSimpleSwipeNotificationIcon(classLoader: ClassLoader) {
        try {
            val utilClass = classLoader.loadClass("com.miui.tsmclient.util.l3")
            val callbackClass = classLoader.loadClass("com.miui.tsmclient.util.l3\$c")
            val onSuccessMethod = callbackClass.getDeclaredMethod("c", Icon::class.java)
                .apply { isAccessible = true }

            val loadMethod = utilClass.getDeclaredMethod(
                "c",
                Context::class.java,
                String::class.java,
                callbackClass
            )
            module.hook(loadMethod).intercept { chain ->
                val ctx = chain.getArg(0) as? Context
                val aid = chain.getArg(1) as? String
                val callback = chain.getArg(2)
                if (!SharedConstants.isSyntheticAid(aid) || ctx == null || callback == null) {
                    return@intercept chain.proceed()
                }
                if (cardStore.findCardByAid(aid) == null && cardStore.findEnhancedCardByAid(aid) == null) {
                    cardStore.reloadCards()
                    cardStore.reloadEnhancedServices()
                    cardStore.refreshEnhancedCards(ctx)
                }
                val icon = renderer.createNotificationIcon(ctx, aid!!, cardStore)
                    ?: return@intercept chain.proceed()
                try {
                    onSuccessMethod.invoke(callback, icon)
                    return@intercept null
                } catch (t: Throwable) {
                    module.log(Log.WARN, MiPayHceModule.TAG, "Failed to deliver Simple Swipe notification icon", t)
                    return@intercept chain.proceed()
                }
            }

            try {
                val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
                val preloadMethod = utilClass.getDeclaredMethod("n", Context::class.java, cardInfoClass)
                module.hook(preloadMethod).intercept { chain ->
                    val cardInfo = chain.getArg(1)
                    val mAid = cardInfo?.let { ReflectUtils.getField(it, "mAid") as? String }
                    if (SharedConstants.isSyntheticAid(mAid)) {
                        return@intercept null
                    }
                    chain.proceed()
                }
            } catch (_: NoSuchMethodException) {
            }

            module.log(Log.INFO, MiPayHceModule.TAG, "Installed Simple Swipe notification icon hook")
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook Simple Swipe notification icon loader", t)
        }
    }

    private fun hookCardRequiresFingerprint(classLoader: ClassLoader) {
        try {
            val fragmentClass = classLoader.loadClass("l7.l0")
            val method = try {
                fragmentClass.getDeclaredMethod("m7")
            } catch (_: NoSuchMethodException) {
                return
            }

            module.hook(method).intercept { chain ->
                val fragmentObj = chain.thisObject ?: return@intercept chain.proceed()
                val stackItem = ReflectUtils.getField(fragmentObj, "J0") ?: return@intercept chain.proceed()
                val cardInfo = try {
                    stackItem.javaClass.getDeclaredMethod("a").apply { isAccessible = true }.invoke(stackItem)
                } catch (_: Throwable) {
                    ReflectUtils.getField(stackItem, "f14132a")
                } ?: return@intercept chain.proceed()

                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                val injectedCard = cardStore.findCardByAid(aid)
                if (injectedCard != null) {
                    val needFp = cardStore.shouldRequireFingerprint(getFragmentContext(fragmentObj), injectedCard)
                    ReflectUtils.setField(cardInfo, "mIsSecure", needFp)
                    ReflectUtils.setField(cardInfo, "mFingerAuthFlag", if (needFp) 0 else 1)
                    return@intercept needFp
                }

                val enhancedCard = cardStore.findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    val needFp = cardStore.shouldRequireFingerprintForEnhanced(enhancedCard)
                    ReflectUtils.setField(cardInfo, "mIsSecure", needFp)
                    ReflectUtils.setField(cardInfo, "mFingerAuthFlag", if (needFp) 0 else 1)
                    return@intercept needFp
                }

                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook SwitchCardFragment.m7()", t)
        }
    }

    private fun hookCardActivation(classLoader: ClassLoader) {
        try {
            val fragmentClass = classLoader.loadClass("l7.l0")
            val cardInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardInfo")
            val activateMethod = try {
                fragmentClass.getDeclaredMethod("I6", cardInfoClass)
            } catch (_: NoSuchMethodException) {
                fragmentClass.declaredMethods.firstOrNull { m ->
                    Modifier.isPrivate(m.modifiers) &&
                        m.returnType == Void.TYPE &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == cardInfoClass
                }
            } ?: return

            module.hook(activateMethod).intercept { chain ->
                val cardInfo = chain.getArg(0) ?: return@intercept chain.proceed()
                val aid = ReflectUtils.getField(cardInfo, "mAid") as? String
                val context = getFragmentContext(chain.thisObject)

                val injectedCard = cardStore.findCardByAid(aid)
                if (injectedCard != null) {
                    notifier.activateStandardCard(context, classLoader, injectedCard)
                    return@intercept null
                }

                val enhancedCard = cardStore.findEnhancedCardByAid(aid)
                if (enhancedCard != null) {
                    notifier.activateEnhancedCard(context, classLoader, enhancedCard)
                    return@intercept null
                }

                notifier.deactivate(context)
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to hook card activation", t)
        }
    }

    private fun hookDeactivationLifecycle(classLoader: ClassLoader) {
        try {
            val adapterClass = classLoader.loadClass("com.miui.tsmclient.ui.quick.CardStackAdapter")
            module.hook(adapterClass.getDeclaredMethod("onCardsPoppedUp")).intercept { chain ->
                notifier.deactivate(ReflectUtils.getField(chain.thisObject, "mContext") as? Context)
                chain.proceed()
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook CardStackAdapter.onCardsPoppedUp", t)
        }

        try {
            val activityClass = classLoader.loadClass("com.miui.tsmclient.ui.quick.DoubleClickActivity")
            for (name in listOf("onPause", "onDestroy")) {
                try {
                    module.hook(activityClass.getDeclaredMethod(name)).intercept { chain ->
                        notifier.deactivate(chain.thisObject as? Activity)
                        chain.proceed()
                    }
                } catch (_: NoSuchMethodException) {
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Failed to hook DoubleClickActivity lifecycle", t)
        }
    }

    private fun findPreferenceMethod(cls: Class<*>, name: String, params: Array<Class<*>>): Method? {
        var cur: Class<*>? = cls
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        return null
    }

    private fun getFragmentContext(fragmentObj: Any?): Context? {
        if (fragmentObj == null) return null
        return try {
            fragmentObj.javaClass.methods.firstOrNull {
                it.name == "getContext" && it.parameterTypes.isEmpty()
            }?.invoke(fragmentObj) as? Context
        } catch (_: Throwable) {
            null
        }
    }
}

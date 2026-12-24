package com.puhboo.mipayhce.xposed.common.tsm.bridge

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.data.model.InjectedHceCard
import com.puhboo.mipayhce.enhance.EnhanceServiceClient
import com.puhboo.mipayhce.enhance.ResolvedEnhancedCard
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.tsm.store.TsmCardStore
import io.github.libxposed.api.XposedModule

internal class TsmActivationNotifier(private val module: XposedModule) {

    @Volatile
    private var activeEnhancedCard: ResolvedEnhancedCard? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    fun activateStandardCard(
        context: Context?,
        classLoader: ClassLoader,
        card: InjectedHceCard,
        persistent: Boolean = false
    ) {
        if (context != null) {
            clearActiveEnhancedCard(context)
            sendActiveHceBroadcast(context, card, persistent)
        }
        postEnablePayEvent(classLoader, card.syntheticAid)
    }

    fun activateEnhancedCard(
        context: Context?,
        classLoader: ClassLoader,
        resolved: ResolvedEnhancedCard,
        persistent: Boolean = false
    ) {
        val prev = activeEnhancedCard
        if (prev != null && prev.syntheticAid != resolved.syntheticAid && context != null) {
            notifyEnhancedDeselected(context, prev)
        }
        activeEnhancedCard = resolved
        if (context != null) {
            EnhanceServiceClient.notifyCardSelectedAsync(
                context = context,
                authority = resolved.service.enhanceAuthority,
                serviceName = resolved.service.serviceClassName,
                cardId = resolved.card.cardId
            )
            sendActiveEnhancedHceBroadcast(context, resolved, persistent)
        }
        postEnablePayEvent(classLoader, resolved.syntheticAid)
    }

    fun activateBySyntheticAid(
        context: Context?,
        classLoader: ClassLoader,
        cardStore: TsmCardStore,
        aid: String,
        persistent: Boolean
    ): Boolean {
        val injectedCard = cardStore.findCardByAid(aid)
        if (injectedCard != null) {
            activateStandardCard(context, classLoader, injectedCard, persistent)
            return true
        }
        val enhancedCard = cardStore.findEnhancedCardByAid(aid)
        if (enhancedCard != null) {
            activateEnhancedCard(context, classLoader, enhancedCard, persistent)
            return true
        }
        return false
    }

    fun deactivate(context: Context?, persistent: Boolean = false) {
        if (context == null) return
        clearActiveEnhancedCard(context)
        sendClearHceBroadcast(context, persistent)
    }

    fun deactivateDefault(context: Context?) {
        deactivate(context, persistent = true)
    }

    private fun clearActiveEnhancedCard(context: Context) {
        val prev = activeEnhancedCard ?: return
        activeEnhancedCard = null
        notifyEnhancedDeselected(context, prev)
    }

    private fun notifyEnhancedDeselected(context: Context, resolved: ResolvedEnhancedCard) {
        EnhanceServiceClient.notifyCardDeselectedAsync(
            context = context,
            authority = resolved.service.enhanceAuthority,
            serviceName = resolved.service.serviceClassName,
            cardId = resolved.card.cardId
        )
    }

    private fun postEnablePayEvent(classLoader: ClassLoader, syntheticAid: String) {
        mainHandler.postDelayed({
            try {
                val eventClass = classLoader.loadClass("com.miui.tsmclient.entity.eventbus.ContactLessPayEvent")
                val operTypeClass = classLoader.loadClass("com.miui.tsmclient.entity.eventbus.ContactLessPayEvent\$PayOperType")
                val enablePayEnum = operTypeClass.enumConstants?.firstOrNull { (it as Enum<*>).name == "ENABLE_PAY" }
                    ?: return@postDelayed
                val event = eventClass.getDeclaredConstructor(operTypeClass, String::class.java, Int::class.javaPrimitiveType)
                    .newInstance(enablePayEnum, syntheticAid, 0)
                val eventBusClass = classLoader.loadClass("de.greenrobot.event.EventBus")
                val bus = eventBusClass.getDeclaredMethod("getDefault").invoke(null)
                eventBusClass.getDeclaredMethod("post", Any::class.java).invoke(bus, event)
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Failed to post ContactLessPayEvent", t)
            }
        }, 50L)
    }

    private fun sendActiveHceBroadcast(context: Context, card: InjectedHceCard, persistent: Boolean) {
        val baseIntent = Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, true)
            putExtra(SharedConstants.EXTRA_PERSISTENT, persistent)
            putExtra(SharedConstants.EXTRA_PACKAGE_NAME, card.packageName)
            putExtra(SharedConstants.EXTRA_SERVICE_NAME, card.serviceClassName)
            putExtra(SharedConstants.EXTRA_CARD_ID, card.id)
            putExtra(SharedConstants.EXTRA_CARD_NAME, card.cardName)
            putStringArrayListExtra(SharedConstants.EXTRA_AIDS, ArrayList(card.aids))
            card.activeUidProfile?.uidHex?.let { uidHex ->
                putExtra(SharedConstants.EXTRA_CUSTOM_UID, uidHex)
            }
        }
        sendToNfcPackages(context, baseIntent)
    }

    private fun sendActiveEnhancedHceBroadcast(
        context: Context,
        resolved: ResolvedEnhancedCard,
        persistent: Boolean
    ) {
        val baseIntent = Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, true)
            putExtra(SharedConstants.EXTRA_PERSISTENT, persistent)
            putExtra(SharedConstants.EXTRA_PACKAGE_NAME, resolved.service.packageName)
            putExtra(SharedConstants.EXTRA_SERVICE_NAME, resolved.service.serviceClassName)
            putExtra(SharedConstants.EXTRA_CARD_ID, resolved.card.cardId)
            putExtra(SharedConstants.EXTRA_CARD_NAME, resolved.card.displayName)
            putStringArrayListExtra(SharedConstants.EXTRA_AIDS, ArrayList(resolved.service.aids))
            resolved.card.normalizedUidHex?.let { uidHex ->
                putExtra(SharedConstants.EXTRA_CUSTOM_UID, uidHex)
            }
            resolved.card.normalizedAtsHex?.let { atsHex ->
                putExtra(SharedConstants.EXTRA_CUSTOM_ATS, atsHex)
            }
        }
        sendToNfcPackages(context, baseIntent)
    }

    private fun sendClearHceBroadcast(context: Context, persistent: Boolean) {
        sendToNfcPackages(context, Intent(SharedConstants.ACTION_SET_ACTIVE_HCE).apply {
            putExtra(SharedConstants.EXTRA_ACTIVE, false)
            putExtra(SharedConstants.EXTRA_PERSISTENT, persistent)
        })
    }

    private fun sendToNfcPackages(context: Context, baseIntent: Intent) {
        for (pkg in listOf(SharedConstants.PKG_ANDROID_NFC, SharedConstants.PKG_GOOGLE_NFC)) {
            try {
                context.sendBroadcast(Intent(baseIntent).setPackage(pkg))
            } catch (t: Throwable) {
                module.log(Log.WARN, MiPayHceModule.TAG, "Broadcast to $pkg failed", t)
            }
        }
    }
}

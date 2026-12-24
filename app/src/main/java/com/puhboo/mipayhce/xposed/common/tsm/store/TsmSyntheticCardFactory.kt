package com.puhboo.mipayhce.xposed.common.tsm.store

import android.content.Context
import android.util.Log
import com.puhboo.mipayhce.data.model.InjectedHceCard
import com.puhboo.mipayhce.enhance.ResolvedEnhancedCard
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.ReflectUtils
import io.github.libxposed.api.XposedModule

internal object TsmSyntheticCardFactory {

    const val CARD_TYPE_MIFARE = "MIFARE_ENTRANCE"
    const val CARD_GROUP_MIFARE = 3
    // MifareCardInfo.MifareType.CARD_TYPE_ONLINE_CPU: isMiFareCard() == true, isM1Card() == false,
    // and avoids CardInfoManager.convert() car-key conversion (type 5).
    private const val MIFARE_TYPE_ONLINE_CPU = 7
    private const val TECH_TYPE_ALL = 7
    private const val FINGER_AUTH_CANCEL = 1

    fun createForStandard(
        module: XposedModule,
        context: Context?,
        classLoader: ClassLoader,
        card: InjectedHceCard,
        cardStore: TsmCardStore
    ): Any? {
        return createInternal(
            module = module,
            classLoader = classLoader,
            syntheticAid = card.syntheticAid,
            cardName = card.cardName,
            isSecure = cardStore.shouldRequireFingerprint(context, card)
        )
    }

    fun createForEnhanced(
        module: XposedModule,
        classLoader: ClassLoader,
        resolved: ResolvedEnhancedCard,
        cardStore: TsmCardStore
    ): Any? {
        return createInternal(
            module = module,
            classLoader = classLoader,
            syntheticAid = resolved.syntheticAid,
            cardName = resolved.card.displayName,
            isSecure = cardStore.shouldRequireFingerprintForEnhanced(resolved)
        )
    }

    private fun createInternal(
        module: XposedModule,
        classLoader: ClassLoader,
        syntheticAid: String,
        cardName: String,
        isSecure: Boolean
    ): Any? {
        return try {
            val mifareClass = classLoader.loadClass("com.miui.tsmclient.entity.MifareCardInfo")
            val ctor = mifareClass.getDeclaredConstructor().apply { isAccessible = true }
            val instance = ctor.newInstance()

            ReflectUtils.setField(instance, "mAid", syntheticAid)
            ReflectUtils.setField(instance, "mCardName", cardName)
            ReflectUtils.setField(instance, "mCardType", CARD_TYPE_MIFARE)
            ReflectUtils.setField(instance, "mCardGroupId", CARD_GROUP_MIFARE)
            ReflectUtils.setField(instance, "mMifareCardType", MIFARE_TYPE_ONLINE_CPU)
            ReflectUtils.setField(instance, "mApplyStatus", "ISSUED")
            ReflectUtils.setField(instance, "mHasIssue", true)
            ReflectUtils.setField(instance, "mIsKeepActivated", false)
            ReflectUtils.setField(instance, "mTechType", TECH_TYPE_ALL)
            ReflectUtils.setField(instance, "mIsSecure", isSecure)
            // MifareCardInfo.isSecure() returns (mFingerAuthFlag != 1)
            ReflectUtils.setField(instance, "mFingerAuthFlag", if (isSecure) 0 else FINGER_AUTH_CANCEL)
            ReflectUtils.setField(instance, "mCardArt", syntheticAid)

            // Disable all cloud/SE write/backup/delete capabilities on virtual HCE cards
            ReflectUtils.setField(instance, "isSupportBackup", false)
            ReflectUtils.setField(instance, "isBackedUp", false)
            ReflectUtils.setField(instance, "isDeletable", false)
            ReflectUtils.setField(instance, "isSupportDownload", false)
            ReflectUtils.setField(instance, "isSupportQueryTransRecord", false)
            ReflectUtils.setField(instance, "isSupportRecharge", false)
            ReflectUtils.setField(instance, "isCustomizable", false)
            ReflectUtils.setField(instance, "mIsSupportPersonalArt", false)

            val uiInfoClass = classLoader.loadClass("com.miui.tsmclient.entity.CardUIInfo")
            val uiInfo = uiInfoClass.getDeclaredConstructor().newInstance()
            ReflectUtils.setField(instance, "mCardUIInfo", uiInfo)

            instance
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to create synthetic MifareCardInfo for $cardName", t)
            null
        }
    }
}

package com.puhboo.mipayhce.xposed.common.tsm.store

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.puhboo.mipayhce.data.constants.SharedConstants
import com.puhboo.mipayhce.data.model.InjectedHceCard
import com.puhboo.mipayhce.enhance.EnhanceProtocol
import com.puhboo.mipayhce.enhance.EnhanceServiceClient
import com.puhboo.mipayhce.enhance.EnhancedHceServiceConfig
import com.puhboo.mipayhce.enhance.ResolvedEnhancedCard
import com.puhboo.mipayhce.xposed.MiPayHceModule
import com.puhboo.mipayhce.xposed.common.ReflectUtils
import io.github.libxposed.api.XposedModule

internal class TsmCardStore(
    private val module: XposedModule,
    private val onCoverCacheInvalidated: () -> Unit,
    private val onCardsChanged: () -> Unit = {}
) {
    @Volatile
    private var cachedCards: List<InjectedHceCard> = emptyList()

    @Volatile
    private var cachedEnhancedServices: List<EnhancedHceServiceConfig> = emptyList()

    @Volatile
    private var cachedEnhancedCards: List<ResolvedEnhancedCard> = emptyList()

    private val confirmedEnhancedServices: MutableSet<String> = HashSet()

    @Volatile
    private var requireFpWhenLocked: Boolean = true

    @Volatile
    private var forcedFpServices: Set<String> = emptySet()

    @Volatile
    private var lastEnhancedRefreshMs: Long = 0L

    private var remotePrefs: SharedPreferences? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            SharedConstants.KEY_CARDS_JSON -> {
                reloadCards()
                onCoverCacheInvalidated()
                onCardsChanged()
            }

            SharedConstants.KEY_ENHANCED_SERVICES_JSON -> {
                reloadEnhancedServices()
                onCoverCacheInvalidated()
                lastEnhancedRefreshMs = 0L
                onCardsChanged()
            }

            SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED,
            SharedConstants.KEY_FORCED_FP_SERVICES -> {
                reloadSettings()
            }
        }
    }

    fun init() {
        try {
            val prefs = module.getRemotePreferences(SharedConstants.PREFS_GROUP)
            remotePrefs = prefs
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            reloadSettings()
            reloadCards()
            reloadEnhancedServices()
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to init remote preferences", t)
        }
    }

    fun reloadCards() {
        try {
            val json = remotePrefs?.getString(SharedConstants.KEY_CARDS_JSON, null)
            cachedCards = InjectedHceCard.listFromJson(json)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload cards", t)
        }
    }

    fun reloadEnhancedServices() {
        try {
            val json = remotePrefs?.getString(SharedConstants.KEY_ENHANCED_SERVICES_JSON, null)
            cachedEnhancedServices = EnhancedHceServiceConfig.listFromJson(json)
            val enabledKeys = getEnabledEnhancedServices().map { it.serviceKey }.toSet()
            cachedEnhancedCards = cachedEnhancedCards.filter { it.service.serviceKey in enabledKeys }
            synchronized(confirmedEnhancedServices) {
                confirmedEnhancedServices.retainAll(enabledKeys)
            }
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload enhanced services", t)
        }
    }

    private fun reloadSettings() {
        try {
            val prefs = remotePrefs
            requireFpWhenLocked = prefs?.getBoolean(SharedConstants.KEY_REQUIRE_FP_WHEN_LOCKED, true) ?: true
            val forcedRaw = prefs?.getString(SharedConstants.KEY_FORCED_FP_SERVICES, null)
            forcedFpServices = ReflectUtils.parseStringSetJson(forcedRaw)
        } catch (t: Throwable) {
            module.log(Log.ERROR, MiPayHceModule.TAG, "Failed to reload settings", t)
        }
    }

    fun getAllCards(): List<InjectedHceCard> = cachedCards

    fun getEnabledCards(): List<InjectedHceCard> = cachedCards.filter { it.enabled }

    fun getAllEnhancedServices(): List<EnhancedHceServiceConfig> = cachedEnhancedServices

    fun getEnabledEnhancedServices(): List<EnhancedHceServiceConfig> =
        cachedEnhancedServices.filter { it.enabled }

    fun getCachedEnhancedCards(): List<ResolvedEnhancedCard> = cachedEnhancedCards

    fun getConfirmedEnhancedServiceKeys(): Set<String> = synchronized(confirmedEnhancedServices) {
        HashSet(confirmedEnhancedServices)
    }

    fun refreshEnhancedCards(context: Context?, force: Boolean = false) {
        if (context == null) return
        val enabledServices = getEnabledEnhancedServices()
        if (enabledServices.isEmpty()) {
            cachedEnhancedCards = emptyList()
            synchronized(confirmedEnhancedServices) {
                confirmedEnhancedServices.clear()
            }
            lastEnhancedRefreshMs = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastEnhancedRefreshMs < ENHANCED_REFRESH_DEBOUNCE_MS) {
            return
        }
        lastEnhancedRefreshMs = now

        val previousByService = cachedEnhancedCards.groupBy { it.service.serviceKey }
        val resolved = ArrayList<ResolvedEnhancedCard>()
        for (svc in enabledServices) {
            val version = EnhanceServiceClient.queryProtocolVersion(
                context = context,
                authority = svc.enhanceAuthority,
                serviceName = svc.serviceClassName
            )
            if (!EnhanceProtocol.isVersionCompatible(version)) {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "Enhanced service ${svc.serviceKey} unsupported or unavailable (version=$version)"
                )
                previousByService[svc.serviceKey]?.let { resolved.addAll(it) }
                continue
            }
            val cards = EnhanceServiceClient.queryCards(
                context = context,
                authority = svc.enhanceAuthority,
                serviceName = svc.serviceClassName
            )
            if (cards != null) {
                synchronized(confirmedEnhancedServices) {
                    confirmedEnhancedServices.add(svc.serviceKey)
                }
                for (card in cards) {
                    resolved.add(ResolvedEnhancedCard(svc, card))
                }
            } else {
                module.log(
                    Log.WARN,
                    MiPayHceModule.TAG,
                    "Enhanced service ${svc.serviceKey} get_cards returned null; keeping previous cache"
                )
                previousByService[svc.serviceKey]?.let { resolved.addAll(it) }
            }
        }
        val prevAids = cachedEnhancedCards.map { it.syntheticAid }.toSet()
        cachedEnhancedCards = resolved
        val nextAids = resolved.map { it.syntheticAid }.toSet()
        if (nextAids != prevAids) {
            onCardsChanged()
        }
    }

    fun findCardByAid(aid: String?): InjectedHceCard? {
        if (aid == null ||
            !aid.startsWith(SharedConstants.AID_PREFIX) ||
            aid.startsWith(SharedConstants.ENHANCED_AID_PREFIX)
        ) {
            return null
        }
        val id = aid.removePrefix(SharedConstants.AID_PREFIX)
        return cachedCards.firstOrNull { it.id == id }
    }

    fun findEnhancedCardByAid(aid: String?): ResolvedEnhancedCard? {
        if (aid == null || !aid.startsWith(SharedConstants.ENHANCED_AID_PREFIX)) return null
        return cachedEnhancedCards.firstOrNull { it.syntheticAid == aid }
    }

    fun getRealAidsForSyntheticAid(aid: String?): List<String> {
        if (!SharedConstants.isSyntheticAid(aid)) return emptyList()
        findCardByAid(aid)?.let { return it.aids }
        findEnhancedCardByAid(aid)?.let { return it.service.aids }
        return emptyList()
    }

    fun shouldRequireFingerprint(context: Context?, card: InjectedHceCard): Boolean {
        if (card.serviceKey in forcedFpServices) return true
        if (!requireFpWhenLocked || !card.requireDeviceUnlock) return false
        val km = context?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked && km.isKeyguardSecure
    }

    fun shouldRequireFingerprintForEnhanced(card: ResolvedEnhancedCard): Boolean {
        if (card.service.serviceKey in forcedFpServices) return true
        return card.card.requiresBiometric
    }

    companion object {
        private const val ENHANCED_REFRESH_DEBOUNCE_MS = 1_500L
    }
}

package com.akinachan.mipayhce.ui.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.akinachan.mipayhce.R
import com.akinachan.mipayhce.data.bridge.XposedServiceBridge
import com.akinachan.mipayhce.data.bridge.XposedStatus
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.media.CoverImageUtils
import com.akinachan.mipayhce.data.model.HceServiceInfo
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.data.model.UidProfile
import com.akinachan.mipayhce.data.model.WalletHushConfig
import com.akinachan.mipayhce.data.scanner.HceScanner
import com.akinachan.mipayhce.enhance.EnhanceCard
import com.akinachan.mipayhce.enhance.EnhancedHceServiceConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class EditorState(
    val editingCard: InjectedHceCard? = null,
    val targetService: HceServiceInfo? = null,
    val cardName: String = "",
    val accentColor: Int = SharedConstants.PRESET_ACCENT_COLORS.first(),
    val existingCoverFileName: String? = null,
    val pendingCoverBitmap: Bitmap? = null,
    val clearCover: Boolean = false
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext

    val xposedStatus: StateFlow<XposedStatus> = XposedServiceBridge.status

    private val _services = MutableStateFlow<List<HceServiceInfo>>(emptyList())
    val services: StateFlow<List<HceServiceInfo>> = _services.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _cards = MutableStateFlow<List<InjectedHceCard>>(emptyList())
    val cards: StateFlow<List<InjectedHceCard>> = _cards.asStateFlow()

    private val _coverBitmaps = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val coverBitmaps: StateFlow<Map<String, Bitmap>> = _coverBitmaps.asStateFlow()

    private val _enhancedServices = MutableStateFlow<List<EnhancedHceServiceConfig>>(emptyList())
    val enhancedServices: StateFlow<List<EnhancedHceServiceConfig>> = _enhancedServices.asStateFlow()

    private val _enhancedCardsByService = MutableStateFlow<Map<String, List<EnhanceCard>>>(emptyMap())
    val enhancedCardsByService: StateFlow<Map<String, List<EnhanceCard>>> = _enhancedCardsByService.asStateFlow()

    private val _enhancedCoverBitmaps = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val enhancedCoverBitmaps: StateFlow<Map<String, Bitmap>> = _enhancedCoverBitmaps.asStateFlow()

    private val _editorState = MutableStateFlow<EditorState?>(null)
    val editorState: StateFlow<EditorState?> = _editorState.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _requireFpWhenLocked = MutableStateFlow(true)
    val requireFpWhenLocked: StateFlow<Boolean> = _requireFpWhenLocked.asStateFlow()

    private val _forcedFpServices = MutableStateFlow<Set<String>>(emptySet())
    val forcedFpServices: StateFlow<Set<String>> = _forcedFpServices.asStateFlow()

    private val _walletHushConfig = MutableStateFlow(WalletHushConfig())
    val walletHushConfig: StateFlow<WalletHushConfig> = _walletHushConfig.asStateFlow()

    init {
        _requireFpWhenLocked.value = XposedServiceBridge.loadRequireFpWhenLocked(appContext)
        _forcedFpServices.value = XposedServiceBridge.loadForcedFpServices(appContext)
        _walletHushConfig.value = XposedServiceBridge.loadWalletHushConfig(appContext)
        loadSavedCards()
        loadSavedEnhancedServices()
        scanServices()
    }

    fun setRequireFpWhenLocked(enabled: Boolean) {
        _requireFpWhenLocked.value = enabled
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveRequireFpWhenLocked(appContext, enabled)
        }
    }

    fun setWalletHushConfig(config: WalletHushConfig) {
        _walletHushConfig.value = config
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveWalletHushConfig(appContext, config)
        }
    }

    fun toggleForcedFpService(serviceKey: String, forced: Boolean) {
        val updated = if (forced) {
            _forcedFpServices.value + serviceKey
        } else {
            _forcedFpServices.value - serviceKey
        }
        _forcedFpServices.value = updated
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveForcedFpServices(appContext, updated)
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun scanServices() {
        if (_isScanning.value) return
        viewModelScope.launch {
            _isScanning.value = true
            val found = withContext(Dispatchers.IO) {
                HceScanner.scanInstalledServices(appContext)
            }
            _services.value = found
            backfillUnlockFlags(found)
            backfillEnhancedServices(found)
            _isScanning.value = false
        }
    }

    private suspend fun backfillUnlockFlags(found: List<HceServiceInfo>) {
        val currentCards = _cards.value
        if (currentCards.isEmpty()) return
        val byKey = found.associateBy { it.uniqueKey }
        var changed = false
        val updated = currentCards.map { card ->
            val info = byKey[card.serviceKey]
            if (info != null && card.requireDeviceUnlock != info.requireDeviceUnlock) {
                changed = true
                card.copy(requireDeviceUnlock = info.requireDeviceUnlock)
            } else {
                card
            }
        }
        if (changed) {
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updated)
            }
            _cards.value = updated
        }
    }

    private suspend fun backfillEnhancedServices(found: List<HceServiceInfo>) {
        val updated = EnhancedServiceManager.backfillMetadata(_enhancedServices.value, found) ?: return
        withContext(Dispatchers.IO) {
            XposedServiceBridge.saveEnhancedServices(appContext, updated)
        }
        _enhancedServices.value = updated
    }

    private fun loadSavedEnhancedServices() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                XposedServiceBridge.loadLocalEnhancedServices(appContext)
            }
            _enhancedServices.value = loaded
            if (loaded.isNotEmpty()) {
                refreshEnhancedServiceCardsInternal(loaded)
            }
        }
    }

    fun addEnhancedService(service: HceServiceInfo) {
        if (!service.isEnhanced || !service.isEnhanceCompatible) return
        val existing = _enhancedServices.value.firstOrNull { it.serviceKey == service.uniqueKey }
        if (existing != null) {
            _snackbarMessage.value = appContext.getString(
                R.string.msg_enhanced_already_added,
                service.serviceLabel.ifBlank { service.appName }
            )
            return
        }
        val config = EnhancedServiceManager.createConfig(service)
        viewModelScope.launch {
            val updated = _enhancedServices.value + config
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveEnhancedServices(appContext, updated)
            }
            _enhancedServices.value = updated
            _snackbarMessage.value = appContext.getString(
                R.string.msg_enhanced_added,
                config.serviceLabel.ifBlank { config.appName }
            )
            refreshEnhancedServiceCardsInternal(listOf(config))
        }
    }

    fun toggleEnhancedServiceEnabled(serviceKey: String, enabled: Boolean) {
        viewModelScope.launch {
            val updated = _enhancedServices.value.map {
                if (it.serviceKey == serviceKey) it.copy(enabled = enabled) else it
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveEnhancedServices(appContext, updated)
            }
            _enhancedServices.value = updated
        }
    }

    fun removeEnhancedService(serviceKey: String) {
        viewModelScope.launch {
            val target = _enhancedServices.value.firstOrNull { it.serviceKey == serviceKey } ?: return@launch
            val updated = _enhancedServices.value.filterNot { it.serviceKey == serviceKey }
            val stillHasManual = _cards.value.any { it.serviceKey == serviceKey }
            val updatedForced = if (!stillHasManual && serviceKey in _forcedFpServices.value) {
                _forcedFpServices.value - serviceKey
            } else {
                null
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveEnhancedServices(appContext, updated)
                if (updatedForced != null) {
                    XposedServiceBridge.saveForcedFpServices(appContext, updatedForced)
                }
            }
            _enhancedServices.value = updated
            _enhancedCardsByService.value = _enhancedCardsByService.value - serviceKey
            if (updatedForced != null) {
                _forcedFpServices.value = updatedForced
            }
            _snackbarMessage.value = appContext.getString(
                R.string.msg_enhanced_removed,
                target.serviceLabel.ifBlank { target.appName }
            )
        }
    }

    fun refreshEnhancedServiceCards(serviceKey: String? = null) {
        val targets = if (serviceKey != null) {
            _enhancedServices.value.filter { it.serviceKey == serviceKey }
        } else {
            _enhancedServices.value
        }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            refreshEnhancedServiceCardsInternal(targets)
            _snackbarMessage.value = appContext.getString(R.string.msg_enhanced_refreshed)
        }
    }

    private suspend fun refreshEnhancedServiceCardsInternal(targets: List<EnhancedHceServiceConfig>) {
        val (fetchedCards, fetchedBitmaps) = withContext(Dispatchers.IO) {
            EnhancedServiceManager.fetchCardsAndCovers(appContext, targets)
        }
        if (fetchedCards.isNotEmpty()) {
            _enhancedCardsByService.value = _enhancedCardsByService.value + fetchedCards
        }
        if (fetchedBitmaps.isNotEmpty()) {
            _enhancedCoverBitmaps.value = _enhancedCoverBitmaps.value + fetchedBitmaps
        }
    }

    private fun loadSavedCards() {
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                XposedServiceBridge.loadLocalCards(appContext)
            }
            _cards.value = loaded
            val bitmaps = withContext(Dispatchers.IO) {
                buildMap<String, Bitmap> {
                    for (card in loaded) {
                        val fileName = card.coverFileName ?: continue
                        XposedServiceBridge.loadLocalCoverBitmap(appContext, fileName)?.let { bmp ->
                            put(fileName, bmp)
                        }
                    }
                }
            }
            _coverBitmaps.value = bitmaps
        }
    }

    fun openAddEditor(service: HceServiceInfo) {
        val defaultName = service.serviceLabel.ifBlank { service.appName }
        val colorIndex = (service.uniqueKey.hashCode() and 0x7FFFFFFF) % SharedConstants.PRESET_ACCENT_COLORS.size
        _editorState.value = EditorState(
            targetService = service,
            cardName = defaultName,
            accentColor = SharedConstants.PRESET_ACCENT_COLORS[colorIndex]
        )
    }

    fun openEditEditor(card: InjectedHceCard) {
        _editorState.value = EditorState(
            editingCard = card,
            cardName = card.cardName,
            accentColor = card.accentColor,
            existingCoverFileName = card.coverFileName
        )
    }

    fun dismissEditor() {
        _editorState.value = null
    }

    fun updateEditorName(name: String) {
        _editorState.value = _editorState.value?.copy(cardName = name)
    }

    fun updateEditorAccentColor(color: Int) {
        _editorState.value = _editorState.value?.copy(accentColor = color)
    }

    fun clearEditorCover() {
        _editorState.value = _editorState.value?.copy(
            pendingCoverBitmap = null,
            clearCover = true
        )
    }

    fun setEditorCoverFromUri(uri: Uri) {
        viewModelScope.launch {
            val cropped = withContext(Dispatchers.IO) {
                CoverImageUtils.decodeAndCenterCrop(appContext, uri)
            }
            if (cropped != null) {
                _editorState.value = _editorState.value?.copy(
                    pendingCoverBitmap = cropped,
                    clearCover = false
                )
            } else {
                _snackbarMessage.value = appContext.getString(R.string.msg_cover_read_failed)
            }
        }
    }

    fun commitEditor() {
        val state = _editorState.value ?: return
        val name = state.cardName.trim()
        if (name.isEmpty()) {
            _snackbarMessage.value = appContext.getString(R.string.msg_card_name_empty)
            return
        }

        viewModelScope.launch {
            val editing = state.editingCard
            val service = state.targetService
            val cardId = editing?.id ?: UUID.randomUUID().toString().replace("-", "").take(16)
            var finalCoverFileName = if (state.clearCover) null else state.existingCoverFileName

            val updatedBitmaps = _coverBitmaps.value.toMutableMap()

            withContext(Dispatchers.IO) {
                if (state.clearCover && !state.existingCoverFileName.isNullOrBlank()) {
                    XposedServiceBridge.deleteCoverImage(appContext, state.existingCoverFileName)
                    updatedBitmaps.remove(state.existingCoverFileName)
                }
                val newBmp = state.pendingCoverBitmap
                if (newBmp != null) {
                    val fileName = "cover_${cardId}_${System.currentTimeMillis()}.jpg"
                    val oldFileName = state.existingCoverFileName
                    if (XposedServiceBridge.saveCoverImage(appContext, fileName, newBmp)) {
                        if (!oldFileName.isNullOrBlank() && oldFileName != fileName) {
                            XposedServiceBridge.deleteCoverImage(appContext, oldFileName)
                            updatedBitmaps.remove(oldFileName)
                        }
                        finalCoverFileName = fileName
                        updatedBitmaps[fileName] = newBmp
                    }
                }
            }

            val updatedCards = if (editing != null) {
                _cards.value.map { card ->
                    if (card.id == editing.id) {
                        card.copy(
                            cardName = name,
                            accentColor = state.accentColor,
                            coverFileName = finalCoverFileName
                        )
                    } else {
                        card
                    }
                }
            } else if (service != null) {
                val inheritedProfiles = _cards.value
                    .firstOrNull { it.serviceKey == service.uniqueKey }
                    ?.uidProfiles
                    .orEmpty()
                _cards.value + InjectedHceCard(
                    id = cardId,
                    cardName = name,
                    packageName = service.packageName,
                    serviceClassName = service.serviceClassName,
                    aids = service.aids,
                    coverFileName = finalCoverFileName,
                    accentColor = state.accentColor,
                    enabled = true,
                    requireDeviceUnlock = service.requireDeviceUnlock,
                    uidProfiles = inheritedProfiles
                )
            } else {
                _cards.value
            }

            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updatedCards)
            }

            _coverBitmaps.value = updatedBitmaps
            _cards.value = updatedCards
            _editorState.value = null
            _snackbarMessage.value = if (editing != null) {
                appContext.getString(R.string.msg_card_updated)
            } else {
                appContext.getString(R.string.msg_card_added)
            }
        }
    }

    fun toggleCardEnabled(card: InjectedHceCard, enabled: Boolean) {
        viewModelScope.launch {
            val updated = _cards.value.map {
                if (it.id == card.id) it.copy(enabled = enabled) else it
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updated)
            }
            _cards.value = updated
        }
    }

    fun selectCardUidProfile(cardId: String, profileId: String?) {
        viewModelScope.launch {
            val updated = _cards.value.map { card ->
                if (card.id == cardId) card.copy(activeUidProfileId = profileId) else card
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updated)
            }
            _cards.value = updated
        }
    }

    fun saveUidProfile(
        cardId: String,
        profileId: String?,
        name: String,
        rawUidHex: String
    ): Boolean {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            _snackbarMessage.value = appContext.getString(R.string.uid_name_empty)
            return false
        }
        val normalizedHex = UidProfile.normalizeHex(rawUidHex)
        if (!UidProfile.isValidHex(normalizedHex)) {
            _snackbarMessage.value = appContext.getString(R.string.uid_hex_invalid)
            return false
        }
        val updated = UidProfileManager.applySave(_cards.value, cardId, profileId, trimmedName, normalizedHex)
            ?: return false
        _cards.value = updated
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveCards(appContext, updated)
        }
        _snackbarMessage.value = appContext.getString(R.string.msg_uid_saved)
        return true
    }

    fun deleteUidProfile(cardId: String, profileId: String) {
        val updated = UidProfileManager.applyDelete(_cards.value, cardId, profileId) ?: return
        _cards.value = updated
        viewModelScope.launch(Dispatchers.IO) {
            XposedServiceBridge.saveCards(appContext, updated)
        }
        _snackbarMessage.value = appContext.getString(R.string.msg_uid_deleted)
    }

    fun deleteCard(card: InjectedHceCard) {
        viewModelScope.launch {
            val updated = _cards.value.filterNot { it.id == card.id }
            val stillHasService = updated.any { it.serviceKey == card.serviceKey } ||
                _enhancedServices.value.any { it.serviceKey == card.serviceKey }
            val updatedForced = if (!stillHasService && card.serviceKey in _forcedFpServices.value) {
                _forcedFpServices.value - card.serviceKey
            } else {
                null
            }
            withContext(Dispatchers.IO) {
                XposedServiceBridge.saveCards(appContext, updated)
                XposedServiceBridge.deleteCoverImage(appContext, card.coverFileName)
                if (updatedForced != null) {
                    XposedServiceBridge.saveForcedFpServices(appContext, updatedForced)
                }
            }
            card.coverFileName?.let { name ->
                _coverBitmaps.value = _coverBitmaps.value - name
            }
            _cards.value = updated
            if (updatedForced != null) {
                _forcedFpServices.value = updatedForced
            }
            _snackbarMessage.value = appContext.getString(R.string.msg_card_removed, card.cardName)
        }
    }
}

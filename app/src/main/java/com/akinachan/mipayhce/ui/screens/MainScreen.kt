package com.akinachan.mipayhce.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import com.akinachan.mipayhce.R
import com.akinachan.mipayhce.ui.components.XposedStatusChip
import com.akinachan.mipayhce.ui.sheets.CardEditorBottomSheet
import com.akinachan.mipayhce.ui.viewmodel.MainViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(viewModel: MainViewModel) {
    val xposedStatus by viewModel.xposedStatus.collectAsState()
    val services by viewModel.services.collectAsState()
    val isScanning by viewModel.isScanning.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val cards by viewModel.cards.collectAsState()
    val coverBitmaps by viewModel.coverBitmaps.collectAsState()
    val enhancedServices by viewModel.enhancedServices.collectAsState()
    val enhancedCardsByService by viewModel.enhancedCardsByService.collectAsState()
    val enhancedCoverBitmaps by viewModel.enhancedCoverBitmaps.collectAsState()
    val editorState by viewModel.editorState.collectAsState()
    val snackbarMessage by viewModel.snackbarMessage.collectAsState()
    val requireFpWhenLocked by viewModel.requireFpWhenLocked.collectAsState()
    val forcedFpServices by viewModel.forcedFpServices.collectAsState()
    val walletHushConfig by viewModel.walletHushConfig.collectAsState()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearSnackbar()
    }

    val filteredServices = remember(services, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) {
            services
        } else {
            services.filter { svc ->
                svc.appName.lowercase().contains(q) ||
                    svc.packageName.lowercase().contains(q) ||
                    svc.serviceLabel.lowercase().contains(q) ||
                    svc.serviceClassName.lowercase().contains(q) ||
                    svc.aids.any { it.lowercase().contains(q) }
            }
        }
    }

    val addedServiceKeys = remember(cards) { cards.map { it.serviceKey }.toSet() }
    val addedEnhancedServiceKeys = remember(enhancedServices) { enhancedServices.map { it.serviceKey }.toSet() }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                },
                actions = {
                    XposedStatusChip(status = xposedStatus)
                    IconButton(onClick = { viewModel.scanServices() }) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.action_rescan_hce)
                        )
                    }
                },
                scrollBehavior = scrollBehavior
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Rounded.CreditCard, contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_added_cards)) }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Rounded.Nfc, contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_hce_scanner)) }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_settings)) }
                )
            }
        }
    ) { innerPadding ->
        when (selectedTab) {
            0 -> CardsTab(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                cards = cards,
                coverBitmaps = coverBitmaps,
                enhancedServices = enhancedServices,
                enhancedCardsByService = enhancedCardsByService,
                enhancedCoverBitmaps = enhancedCoverBitmaps,
                forcedFpServices = forcedFpServices,
                onToggleEnabled = viewModel::toggleCardEnabled,
                onEdit = viewModel::openEditEditor,
                onDelete = viewModel::deleteCard,
                onToggleEnhancedEnabled = viewModel::toggleEnhancedServiceEnabled,
                onRefreshEnhanced = viewModel::refreshEnhancedServiceCards,
                onRemoveEnhanced = viewModel::removeEnhancedService,
                onSelectUidProfile = viewModel::selectCardUidProfile,
                onSaveUidProfile = viewModel::saveUidProfile,
                onDeleteUidProfile = viewModel::deleteUidProfile,
                onGoToScanner = { selectedTab = 1 }
            )

            1 -> ScannerTab(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                services = filteredServices,
                totalCount = services.size,
                isScanning = isScanning,
                searchQuery = searchQuery,
                addedServiceKeys = addedServiceKeys,
                addedEnhancedServiceKeys = addedEnhancedServiceKeys,
                onSearchChange = viewModel::updateSearchQuery,
                onAddService = viewModel::openAddEditor,
                onAddEnhancedService = viewModel::addEnhancedService
            )

            2 -> SettingsTab(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                xposedStatus = xposedStatus,
                requireFpWhenLocked = requireFpWhenLocked,
                onRequireFpWhenLockedChange = viewModel::setRequireFpWhenLocked,
                cards = cards,
                enhancedServices = enhancedServices,
                forcedFpServices = forcedFpServices,
                onToggleForcedFpService = viewModel::toggleForcedFpService,
                walletHushConfig = walletHushConfig,
                onWalletHushConfigChange = viewModel::setWalletHushConfig
            )
        }
    }

    val currentEditor = editorState
    if (currentEditor != null) {
        CardEditorBottomSheet(
            state = currentEditor,
            existingCoverBitmap = currentEditor.existingCoverFileName?.let { coverBitmaps[it] },
            onNameChange = viewModel::updateEditorName,
            onAccentColorChange = viewModel::updateEditorAccentColor,
            onCoverPicked = viewModel::setEditorCoverFromUri,
            onClearCover = viewModel::clearEditorCover,
            onDismiss = viewModel::dismissEditor,
            onConfirm = viewModel::commitEditor
        )
    }
}

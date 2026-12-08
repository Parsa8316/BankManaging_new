package com.bankmanaging.app

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.bankmanaging.app.data.SpendingAlertNotifier
import com.bankmanaging.app.ui.components.SmsPrivacyDisclosureDialog
import com.bankmanaging.app.ui.scene3d.Scene3DStudioScreen
import com.bankmanaging.app.ui.screens.DashboardScreen
import com.bankmanaging.app.ui.screens.FilterScreen
import com.bankmanaging.app.ui.screens.PatternEditorScreen
import com.bankmanaging.app.ui.screens.SettingsScreen
import com.bankmanaging.app.ui.theme.BankManagingTheme
import com.bankmanaging.app.ui.util.Formatters
import com.bankmanaging.app.viewmodel.BankViewModel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
data object MainTabsRoute

@Serializable
data class PatternEditorRoute(val patternId: String? = null)

@Serializable
data object Scene3DRoute

private const val PAGE_DASHBOARD = 0
private const val PAGE_FILTER = 1
private const val PAGE_SETTINGS = 2

private data class TopLevelDestination(
    val pageIndex: Int,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
)

private enum class PendingNotificationAction {
    ENABLE_ALERTS,
    TEST_ALERT
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BankManagingApp()
        }
    }
}

@Composable
fun BankManagingApp(
    viewModel: BankViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val navController = rememberNavController()
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val notifDeniedMessage = stringResource(R.string.alerts_permission_denied)
    val smsDeniedMessage = stringResource(R.string.permission_sms_denied_snackbar)

    val pagerState = rememberPagerState(initialPage = PAGE_DASHBOARD, pageCount = { 3 })
    var pendingNotificationAction by remember { mutableStateOf<PendingNotificationAction?>(null) }
    var showSmsPrivacyDisclosure by remember { mutableStateOf(false) }

    val smsPermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val readGranted = grants[Manifest.permission.READ_SMS] == true
        viewModel.onPermissionResult(readGranted)
        if (!readGranted) {
            viewModel.showSnackbar(smsDeniedMessage)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingNotificationAction
        pendingNotificationAction = null
        if (granted) {
            when (action) {
                PendingNotificationAction.ENABLE_ALERTS -> viewModel.setSpendingAlertsEnabled(true)
                PendingNotificationAction.TEST_ALERT -> viewModel.testSpendingAlertNotification()
                null -> Unit
            }
        } else {
            viewModel.showSnackbar(notifDeniedMessage)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.syncSmsPermissionState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(uiState.snackbarMessage) {
        uiState.snackbarMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.consumeSnackbar()
        }
    }

    val destinations = remember {
        listOf(
            TopLevelDestination(
                pageIndex = PAGE_DASHBOARD,
                labelRes = R.string.nav_transactions,
                selectedIcon = Icons.Rounded.ReceiptLong,
                unselectedIcon = Icons.Outlined.ReceiptLong,
                tag = "nav_dashboard"
            ),
            TopLevelDestination(
                pageIndex = PAGE_FILTER,
                labelRes = R.string.nav_filter,
                selectedIcon = Icons.Rounded.FilterList,
                unselectedIcon = Icons.Outlined.FilterList,
                tag = "nav_filter"
            ),
            TopLevelDestination(
                pageIndex = PAGE_SETTINGS,
                labelRes = R.string.nav_settings,
                selectedIcon = Icons.Rounded.Settings,
                unselectedIcon = Icons.Outlined.Settings,
                tag = "nav_settings"
            )
        )
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val isPatternEditor = currentDestination?.hasRoute<PatternEditorRoute>() == true
    val isScene3D = currentDestination?.hasRoute<Scene3DRoute>() == true
    val hideChrome = isPatternEditor || isScene3D

    fun navigateToPage(pageIndex: Int) {
        if (hideChrome) {
            navController.popBackStack()
        }
        coroutineScope.launch {
            pagerState.animateScrollToPage(pageIndex)
        }
    }

    fun requestNotificationOrRun(action: PendingNotificationAction, block: () -> Unit) {
        if (SpendingAlertNotifier.hasNotificationPermission(context)) {
            block()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pendingNotificationAction = action
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            block()
        }
    }

    // Pressing Back on Filter or Settings returns to Dashboard tab
    BackHandler(enabled = !hideChrome && pagerState.currentPage != PAGE_DASHBOARD) {
        coroutineScope.launch {
            pagerState.animateScrollToPage(PAGE_DASHBOARD)
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        BankManagingTheme(themeMode = uiState.themeMode) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val useNavigationRail = maxWidth >= 600.dp

                Scaffold(
                    contentWindowInsets = if (isScene3D) WindowInsets(0, 0, 0, 0) else WindowInsets.safeDrawing,
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                    bottomBar = {
                        if (!useNavigationRail && !hideChrome) {
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.surface
                            ) {
                                destinations.forEach { dest ->
                                    val selected = pagerState.currentPage == dest.pageIndex
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { navigateToPage(dest.pageIndex) },
                                        icon = {
                                            DestinationIcon(
                                                dest = dest,
                                                selected = selected,
                                                activeFilterCount = uiState.filter.activeCount,
                                                persianDigits = uiState.usePersianDigits
                                            )
                                        },
                                        label = { Text(stringResource(dest.labelRes)) },
                                        modifier = Modifier.testTag(dest.tag)
                                    )
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        if (useNavigationRail && !hideChrome) {
                            NavigationRail(
                                containerColor = MaterialTheme.colorScheme.surface
                            ) {
                                destinations.forEach { dest ->
                                    val selected = pagerState.currentPage == dest.pageIndex
                                    NavigationRailItem(
                                        selected = selected,
                                        onClick = { navigateToPage(dest.pageIndex) },
                                        icon = {
                                            DestinationIcon(
                                                dest = dest,
                                                selected = selected,
                                                activeFilterCount = uiState.filter.activeCount,
                                                persianDigits = uiState.usePersianDigits
                                            )
                                        },
                                        label = { Text(stringResource(dest.labelRes)) },
                                        modifier = Modifier.testTag(dest.tag)
                                    )
                                }
                            }
                        }

                        NavHost(
                            navController = navController,
                            startDestination = MainTabsRoute,
                            modifier = Modifier.weight(1f)
                        ) {
                            composable<MainTabsRoute> {
                                HorizontalPager(
                                    state = pagerState,
                                    beyondViewportPageCount = 1,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("main_horizontal_pager")
                                ) { page ->
                                    when (page) {
                                        PAGE_DASHBOARD -> {
                                            DashboardScreen(
                                                uiState = uiState,
                                                onRequestSmsPermission = {
                                                    showSmsPrivacyDisclosure = true
                                                },
                                                onRefresh = { viewModel.refreshTransactions(userInitiated = true) },
                                                onSearchChange = { viewModel.updateSearchQuery(it) },
                                                onClearFilters = { viewModel.resetFilter() },
                                                onSelectCurrentMonth = { viewModel.selectCurrentMonth() },
                                                onSelectPreviousMonth = { viewModel.selectPreviousMonth() },
                                                onSelectAllMonths = { viewModel.selectAllMonths() },
                                                onToggleIgnoreTransaction = { viewModel.toggleIgnoreTransaction(it) },
                                                onOpen3DStudio = { navController.navigate(Scene3DRoute) },
                                                onOpenFilter = { navigateToPage(PAGE_FILTER) },
                                                onOpenSettings = { navigateToPage(PAGE_SETTINGS) },
                                                onRetryStorageRecovery = { viewModel.retrySensitiveStorageRecovery() },
                                                onRetryPendingKeyCleanup = { viewModel.retryPendingKeyCleanup() },
                                                onAnalyzeSingleSms = { sms, sender ->
                                                    viewModel.analyzeMessageWithActivePatterns(sms, sender)
                                                },
                                                onShowMessage = { viewModel.showSnackbar(it) }
                                            )
                                        }

                                        PAGE_FILTER -> {
                                            FilterScreen(
                                                uiState = uiState,
                                                onFilterChange = { newFilter ->
                                                    viewModel.updateFilter(newFilter)
                                                },
                                                onResetFilter = { viewModel.resetFilter() },
                                                onViewResults = { navigateToPage(PAGE_DASHBOARD) }
                                            )
                                        }

                                        PAGE_SETTINGS -> {
                                            SettingsScreen(
                                                uiState = uiState,
                                                onAddSender = { viewModel.addBankSender(it) },
                                                onDeleteSender = { viewModel.removeBankSender(it) },
                                                onTogglePattern = { id, enabled -> viewModel.togglePatternEnabled(id, enabled) },
                                                onAddNewPattern = {
                                                    navController.navigate(PatternEditorRoute(patternId = null))
                                                },
                                                onEditPattern = { id ->
                                                    navController.navigate(PatternEditorRoute(patternId = id))
                                                },
                                                onDuplicatePattern = { pattern ->
                                                    viewModel.duplicatePattern(pattern) { copy ->
                                                        navController.navigate(PatternEditorRoute(patternId = copy.id))
                                                    }
                                                },
                                                onDeletePattern = { viewModel.deletePattern(it) },
                                                onResetDefaultPatterns = { viewModel.resetDefaultPatterns() },
                                                onThemeModeChange = { viewModel.setThemeMode(it) },
                                                onPersianDigitsChange = { viewModel.setUsePersianDigits(it) },
                                                onSpendingAlertsToggle = { enable ->
                                                    if (enable) {
                                                        requestNotificationOrRun(PendingNotificationAction.ENABLE_ALERTS) {
                                                            viewModel.setSpendingAlertsEnabled(true)
                                                        }
                                                    } else {
                                                        viewModel.setSpendingAlertsEnabled(false)
                                                    }
                                                },
                                                onAddSpendingThreshold = { viewModel.addSpendingThreshold(it) },
                                                onRemoveSpendingThreshold = { viewModel.removeSpendingThreshold(it) },
                                                onTestSpendingAlert = {
                                                    requestNotificationOrRun(PendingNotificationAction.TEST_ALERT) {
                                                        viewModel.testSpendingAlertNotification()
                                                    }
                                                },
                                                onRetryStorageRecovery = { viewModel.retrySensitiveStorageRecovery() },
                                                onRetryPendingKeyCleanup = { viewModel.retryPendingKeyCleanup() },
                                                onResetLockedStorage = {
                                                    viewModel.resetUnrecoverableSensitivePreferences(userConfirmed = true)
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            composable<PatternEditorRoute> { entry ->
                                val route = entry.toRoute<PatternEditorRoute>()
                                val existing = remember(route.patternId, uiState.smsPatterns) {
                                    viewModel.getPatternById(route.patternId)
                                }
                                PatternEditorScreen(
                                    existingPattern = existing,
                                    persianDigits = uiState.usePersianDigits,
                                    onTestPattern = { pattern, sample ->
                                        viewModel.testPattern(pattern, sample)
                                    },
                                    onSave = { pattern ->
                                        viewModel.saveSmsPattern(pattern) {
                                            navController.popBackStack()
                                        }
                                    },
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable<Scene3DRoute> {
                                Scene3DStudioScreen(
                                    uiState = uiState,
                                    onBack = { navController.popBackStack() }
                                )
                            }
                        }
                    }

                    if (showSmsPrivacyDisclosure) {
                        SmsPrivacyDisclosureDialog(
                            onConfirmProceed = {
                                showSmsPrivacyDisclosure = false
                                smsPermissionsLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.READ_SMS,
                                        Manifest.permission.RECEIVE_SMS
                                    )
                                )
                            },
                            onDecline = {
                                showSmsPrivacyDisclosure = false
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DestinationIcon(
    dest: TopLevelDestination,
    selected: Boolean,
    activeFilterCount: Int,
    persianDigits: Boolean
) {
    val iconVector = if (selected) dest.selectedIcon else dest.unselectedIcon
    val label = stringResource(dest.labelRes)
    if (dest.pageIndex == PAGE_FILTER && activeFilterCount > 0) {
        BadgedBox(
            badge = {
                Badge {
                    Text(Formatters.formatDigits(activeFilterCount.toString(), persianDigits))
                }
            }
        ) {
            Icon(imageVector = iconVector, contentDescription = label)
        }
    } else {
        Icon(imageVector = iconVector, contentDescription = label)
    }
}

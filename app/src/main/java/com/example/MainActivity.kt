package com.example

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.security.configureAppCheck
import com.example.ui.screens.AppInventoryScreen
import com.example.ui.screens.AppInvestigationScreen
import com.example.ui.screens.HomeDashboardScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.SafePrivyTheme
import com.example.ui.viewmodel.SafePrivyViewModel

const val ROUTE_HOME = "home"
const val ROUTE_INVENTORY = "inventory"
const val ROUTE_INVESTIGATION = "investigation/{packageName}"
const val ROUTE_SETTINGS = "settings"

fun investigationRoute(packageName: String): String =
    "investigation/${Uri.encode(packageName)}"

private data class PrimaryNavItem(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure App Check with launch intent before any UI or Firebase operations
        configureAppCheck(this, intent)

        // STEP 2: Enable Edge-to-Edge and render Compose UI
        enableEdgeToEdge()
        setContent {
            val viewModel: SafePrivyViewModel = viewModel()
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            SafePrivyTheme(themeMode = uiState.themeMode) {
                SafePrivyApp(viewModel = viewModel)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SafePrivyApp(
    viewModel: SafePrivyViewModel
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: ROUTE_HOME
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    val navItems = remember {
        listOf(
            PrimaryNavItem(
                route = ROUTE_HOME,
                labelRes = R.string.nav_home,
                selectedIcon = Icons.Filled.Home,
                unselectedIcon = Icons.Outlined.Home,
                testTag = "nav_home"
            ),
            PrimaryNavItem(
                route = ROUTE_INVENTORY,
                labelRes = R.string.nav_inventory,
                selectedIcon = Icons.Filled.Apps,
                unselectedIcon = Icons.Outlined.Apps,
                testTag = "nav_inventory"
            ),
            PrimaryNavItem(
                route = ROUTE_SETTINGS,
                labelRes = R.string.nav_settings,
                selectedIcon = Icons.Filled.Settings,
                unselectedIcon = Icons.Outlined.Settings,
                testTag = "nav_settings"
            )
        )
    }

    val isInvestigationScreen = currentRoute.startsWith("investigation/")

    fun navigateTopLevel(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun openInvestigation(packageName: String) {
        viewModel.openAppInvestigation(packageName)
        navController.navigate(investigationRoute(packageName))
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                if (!isInvestigationScreen && currentRoute != ROUTE_SETTINGS) {
                    TopAppBar(
                        title = {
                            Text(
                                text = when (currentRoute) {
                                    ROUTE_INVENTORY -> "App Inventory"
                                    else -> stringResource(id = R.string.app_name)
                                }
                            )
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        )
                    )
                }
            },
            bottomBar = {
                if (!useNavigationRail && !isInvestigationScreen) {
                    NavigationBar {
                        navItems.forEach { item ->
                            val selected = currentRoute == item.route
                            val label = stringResource(id = item.labelRes)
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTopLevel(item.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(text = label) },
                                modifier = Modifier.testTag(item.testTag)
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
                if (useNavigationRail && !isInvestigationScreen) {
                    NavigationRail {
                        navItems.forEach { item ->
                            val selected = currentRoute == item.route
                            val label = stringResource(id = item.labelRes)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTopLevel(item.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(text = label) },
                                modifier = Modifier.testTag(item.testTag)
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = ROUTE_HOME,
                    modifier = Modifier.weight(1f)
                ) {
                    composable(ROUTE_HOME) {
                        HomeDashboardScreen(
                            uiState = uiState,
                            onInvestigateApps = {
                                viewModel.investigateInstalledApps {
                                    navigateTopLevel(ROUTE_INVENTORY)
                                }
                            },
                            onLoadDemoAudit = {
                                viewModel.loadDemoAudit {
                                    navigateTopLevel(ROUTE_INVENTORY)
                                }
                            },
                            onOpenReport = { pkg -> openInvestigation(pkg) }
                        )
                    }

                    composable(ROUTE_INVENTORY) {
                        AppInventoryScreen(
                            uiState = uiState,
                            onSearchQueryChange = viewModel::updateSearchQuery,
                            onToggleSystemApps = viewModel::setShowSystemApps,
                            onRequestAppIcon = viewModel::requestAppIcon,
                            onSelectApp = { pkg -> openInvestigation(pkg) },
                            onInvestigateApps = { viewModel.investigateInstalledApps() },
                            onLoadDemoAudit = { viewModel.loadDemoAudit() }
                        )
                    }

                    composable(
                        route = ROUTE_INVESTIGATION,
                        arguments = listOf(
                            navArgument("packageName") { type = NavType.StringType }
                        )
                    ) { backEntry ->
                        val encodedPkg = backEntry.arguments?.getString("packageName").orEmpty()
                        val decodedPkg = Uri.decode(encodedPkg)
                        LaunchedEffect(decodedPkg) {
                            if (decodedPkg.isNotEmpty() && uiState.selectedApp?.packageName != decodedPkg) {
                                viewModel.openAppInvestigation(decodedPkg)
                            }
                        }
                        AppInvestigationScreen(
                            uiState = uiState,
                            onBack = { navController.popBackStack() },
                            onGenerateAiSummary = viewModel::generateAiPrivacyReport,
                            onDismissAiError = viewModel::dismissAiErrorBanner,
                            onPolicyInputChange = viewModel::updatePolicyInput,
                            onAnalyzePolicy = viewModel::analyzePolicyTextOrUrl,
                            onRequestAppIcon = viewModel::requestAppIcon,
                            onShowMessage = viewModel::showMessage
                        )
                    }

                    composable(ROUTE_SETTINGS) {
                        SettingsScreen(
                            uiState = uiState,
                            onSelectThemeMode = viewModel::setThemeMode,
                            onToggleShowSystemApps = viewModel::setShowSystemApps,
                            onSaveDirectApiKey = viewModel::saveDirectApiKey,
                            onClearDirectApiKey = viewModel::clearDirectApiKey,
                            onDeleteAllLocalReports = viewModel::deleteAllLocalReports
                        )
                    }
                }
            }
        }
    }
}

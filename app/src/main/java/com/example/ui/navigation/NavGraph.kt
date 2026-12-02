package com.example.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddBox
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.ui.components.BannerAdView
import com.example.ui.components.ScanProBottomBar
import com.example.ui.create.CreateQrScreen
import com.example.ui.history.HistoryScreen
import com.example.ui.home.HomeScreen
import com.example.ui.result.ScanResultDetailScreen
import com.example.ui.scanner.ScannerScreen
import com.example.ui.settings.SettingsScreen

@Composable
fun ScanProNavGraph(
    navController: NavHostController = rememberNavController()
) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    // Hide navigation chrome on live camera scanner and detailed result view
    val isBottomBarVisible = currentRoute != null &&
            !currentRoute.startsWith("scan") &&
            !currentRoute.startsWith("result")

    val isFullBleedScreen = currentRoute != null && currentRoute.startsWith("scan")

    // Robust navigation dispatcher: reliably handles popping to Home or switching destinations
    val navigateTo: (String) -> Unit = { targetRoute ->
        if (targetRoute == Screen.Home.route) {
            val popped = navController.popBackStack(Screen.Home.route, inclusive = false)
            if (!popped) {
                navController.navigate(Screen.Home.route) {
                    popUpTo(0) { inclusive = true }
                    launchSingleTop = true
                }
            }
        } else {
            navController.navigate(targetRoute) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    val navigateBack: () -> Unit = {
        if (!navController.popBackStack()) {
            navController.navigate(Screen.Home.route) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavRail = maxWidth >= 840.dp
        val maxContentWidth = if (isFullBleedScreen) maxWidth else 800.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useNavRail && isBottomBarVisible) {
                ScanProNavigationRail(
                    currentRoute = currentRoute,
                    onNavigate = navigateTo
                )
            }

            Scaffold(
                modifier = Modifier.weight(1f),
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    if (isBottomBarVisible) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            if (useNavRail) {
                                BannerAdView(modifier = Modifier.navigationBarsPadding())
                            } else {
                                BannerAdView()
                                ScanProBottomBar(
                                    currentRoute = currentRoute,
                                    onNavigate = navigateTo
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.TopCenter
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = Screen.Home.route,
                        modifier = if (isFullBleedScreen) {
                            Modifier.fillMaxSize()
                        } else {
                            Modifier
                                .fillMaxHeight()
                                .widthIn(max = maxContentWidth)
                                .fillMaxWidth()
                        }
                    ) {
                        // Home Dashboard
                        composable(Screen.Home.route) {
                            HomeScreen(
                                viewModel = viewModel(),
                                onNavigate = navigateTo
                            )
                        }

                        // Real-Time Camera Scanner
                        composable(
                            route = Screen.Scan.route,
                            arguments = listOf(
                                navArgument("mode") {
                                    type = NavType.StringType
                                    defaultValue = "single"
                                }
                            )
                        ) { backStackEntry ->
                            val mode = backStackEntry.arguments?.getString("mode")
                            ScannerScreen(
                                viewModel = viewModel(),
                                initialMode = mode,
                                onNavigate = navigateTo,
                                onBack = navigateBack
                            )
                        }

                        // QR Code Creator / Code Lab
                        composable(
                            route = Screen.Create.route,
                            arguments = listOf(
                                navArgument("category") {
                                    type = NavType.StringType
                                    defaultValue = "URL"
                                }
                            )
                        ) { backStackEntry ->
                            val category = backStackEntry.arguments?.getString("category")
                            CreateQrScreen(
                                viewModel = viewModel(),
                                initialCategory = category,
                                onNavigate = navigateTo,
                                onBack = navigateBack
                            )
                        }

                        // History Vault
                        composable(
                            route = Screen.History.route,
                            arguments = listOf(
                                navArgument("filter") {
                                    type = NavType.StringType
                                    defaultValue = "all"
                                }
                            )
                        ) { backStackEntry ->
                            val filter = backStackEntry.arguments?.getString("filter")
                            HistoryScreen(
                                viewModel = viewModel(),
                                initialFilter = filter,
                                onNavigate = navigateTo,
                                onBack = navigateBack
                            )
                        }

                        // Settings & Preferences
                        composable(Screen.Settings.route) {
                            SettingsScreen(
                                viewModel = viewModel(),
                                onNavigate = navigateTo,
                                onBack = navigateBack
                            )
                        }

                        // Safe Scan Result Detail Screen
                        composable(
                            route = Screen.ResultDetail.route,
                            arguments = listOf(
                                navArgument("recordId") {
                                    type = NavType.LongType
                                    defaultValue = 0L
                                }
                            )
                        ) { backStackEntry ->
                            val recordId = backStackEntry.arguments?.getLong("recordId") ?: 0L
                            ScanResultDetailScreen(
                                recordId = recordId,
                                viewModel = viewModel(),
                                onNavigate = navigateTo,
                                onBack = navigateBack
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanProNavigationRail(
    currentRoute: String?,
    onNavigate: (String) -> Unit
) {
    val railItemColors = NavigationRailItemDefaults.colors(
        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
        selectedTextColor = MaterialTheme.colorScheme.primary,
        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
    )

    NavigationRail(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxHeight()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        NavigationRailItem(
            selected = currentRoute == Screen.Home.route,
            onClick = { onNavigate(Screen.Home.route) },
            icon = { Icon(Icons.Default.Home, contentDescription = "Home") },
            label = { Text("Home", fontSize = 11.sp, fontWeight = if (currentRoute == Screen.Home.route) FontWeight.Bold else FontWeight.Normal) },
            colors = railItemColors,
            modifier = Modifier.testTag("rail_home")
        )
        NavigationRailItem(
            selected = currentRoute?.startsWith("scan") == true,
            onClick = { onNavigate(Screen.Scan.defaultRoute) },
            icon = { Icon(Icons.Default.QrCodeScanner, contentDescription = "Scan") },
            label = { Text("Scan", fontSize = 11.sp, fontWeight = if (currentRoute?.startsWith("scan") == true) FontWeight.Bold else FontWeight.Normal) },
            colors = railItemColors,
            modifier = Modifier.testTag("rail_scan")
        )
        NavigationRailItem(
            selected = currentRoute?.startsWith("create") == true,
            onClick = { onNavigate(Screen.Create.defaultRoute) },
            icon = { Icon(Icons.Default.AddBox, contentDescription = "Create") },
            label = { Text("Create", fontSize = 11.sp, fontWeight = if (currentRoute?.startsWith("create") == true) FontWeight.Bold else FontWeight.Normal) },
            colors = railItemColors,
            modifier = Modifier.testTag("rail_create")
        )
        NavigationRailItem(
            selected = currentRoute?.startsWith("history") == true,
            onClick = { onNavigate(Screen.History.defaultRoute) },
            icon = { Icon(Icons.Default.History, contentDescription = "History") },
            label = { Text("History", fontSize = 11.sp, fontWeight = if (currentRoute?.startsWith("history") == true) FontWeight.Bold else FontWeight.Normal) },
            colors = railItemColors,
            modifier = Modifier.testTag("rail_history")
        )
        NavigationRailItem(
            selected = currentRoute == Screen.Settings.route,
            onClick = { onNavigate(Screen.Settings.route) },
            icon = { Icon(Icons.Default.Tune, contentDescription = "Settings") },
            label = { Text("Settings", fontSize = 11.sp, fontWeight = if (currentRoute == Screen.Settings.route) FontWeight.Bold else FontWeight.Normal) },
            colors = railItemColors,
            modifier = Modifier.testTag("rail_settings")
        )
    }
}

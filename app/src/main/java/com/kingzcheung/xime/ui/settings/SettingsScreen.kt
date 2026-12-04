package com.kingzcheung.xime.ui.settings

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController

data class SettingsNavigationRequest(val route: String, val id: Int)

@Composable
fun SettingsScreen(
    initialRoute: String? = null,
    onThemeChanged: () -> Unit = {},
    navigationRequest: SettingsNavigationRequest? = null,
) {
    val navController = rememberNavController()
    val validRoutes = setOf(
        SettingsRoutes.Main,
        SettingsRoutes.Theme,
        SettingsRoutes.KeyEffect,
        SettingsRoutes.Typing,
        SettingsRoutes.Dictionary,
        SettingsRoutes.ClipboardPanel,
        SettingsRoutes.CloudIme,
        SettingsRoutes.Backup,
        SettingsRoutes.PowerMemory,
        SettingsRoutes.About,
    )

    LaunchedEffect(initialRoute) {
        if (initialRoute != null && initialRoute != SettingsRoutes.Main && initialRoute in validRoutes) {
            runCatching { navController.navigate(initialRoute) { launchSingleTop = true } }
        }
    }

    LaunchedEffect(navigationRequest) {
        val request = navigationRequest ?: return@LaunchedEffect
        val target = if (request.route in validRoutes) request.route else SettingsRoutes.Main
        if (target == SettingsRoutes.Main) {
            navController.popBackStack(SettingsRoutes.Main, inclusive = false)
        } else if (navController.currentDestination?.route != target) {
            runCatching {
                navController.navigate(target) {
                    popUpTo(SettingsRoutes.Main) { inclusive = false }
                    launchSingleTop = true
                }
            }
        }
    }

    // 关闭页面转场动画以降低渲染开销，切换更干脆
    NavHost(
        navController = navController,
        startDestination = SettingsRoutes.Main,
        enterTransition = { EnterTransition.None },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { ExitTransition.None },
    ) {
        composable(SettingsRoutes.Main) {
            SettingsMainContent(
                onNavigateToTheme = { navController.navigate(SettingsRoutes.Theme) },
                onNavigateToKeyEffect = { navController.navigate(SettingsRoutes.KeyEffect) },
                onNavigateToTyping = { navController.navigate(SettingsRoutes.Typing) },
                onNavigateToDictionary = { navController.navigate(SettingsRoutes.Dictionary) },
                onNavigateToClipboard = { navController.navigate(SettingsRoutes.ClipboardPanel) },
                onNavigateToCloudIme = { navController.navigate(SettingsRoutes.CloudIme) },
                onNavigateToBackup = { navController.navigate(SettingsRoutes.Backup) },
                onNavigateToPowerMemory = { navController.navigate(SettingsRoutes.PowerMemory) },
                onNavigateToAbout = { navController.navigate(SettingsRoutes.About) },
            )
        }
        composable(SettingsRoutes.Theme) {
            SimpleThemeSettingsScreen(
                onBack = { navController.popBackStack() },
                onThemeChanged = onThemeChanged,
            )
        }
        composable(SettingsRoutes.KeyEffect) {
            SimpleKeyEffectSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(SettingsRoutes.Typing) {
            SimpleTypingSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(SettingsRoutes.Dictionary) {
            SimpleDictionarySettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(SettingsRoutes.ClipboardPanel) {
            SimpleClipboardSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(SettingsRoutes.CloudIme) {
            CloudImeSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(SettingsRoutes.Backup) {
            DataBackupScreen(
                onBack = { navController.popBackStack() },
                onThemeChanged = onThemeChanged,
            )
        }
        composable(SettingsRoutes.PowerMemory) {
            SimplePowerMemorySettingsScreen(onBack = { navController.popBackStack() })
        }
        composable(SettingsRoutes.About) {
            SimpleAboutScreen(onBack = { navController.popBackStack() })
        }
    }
}

package com.personal.bebesync.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.personal.bebesync.BebeSyncApp
import com.personal.bebesync.ui.history.HistoryScreen
import com.personal.bebesync.ui.history.HistoryDetailScreen
import com.personal.bebesync.ui.home.HomeScreen
import com.personal.bebesync.ui.settings.SettingsScreen
import com.personal.bebesync.ui.theme.tossColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider

private data class Tab(val label: String, val icon: ImageVector)

@Composable
fun MainScreen(
    viewModel: AppViewModel = run {
        val app = LocalContext.current.applicationContext as BebeSyncApp
        viewModel(factory = AppViewModelFactory(app))
    },
) {
    val state by viewModel.uiState.collectAsState()
    val colors = MaterialTheme.tossColors
    val tabs = listOf(
        Tab("홈", Icons.Filled.Home),
        Tab("이력", Icons.Filled.History),
        Tab("설정", Icons.Filled.Settings),
    )
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    // 이력 디테일 화면이 열려있으면 하단 탭 바 숨김
    val showBottomBar = state.selectedPostKey == null

    Scaffold(
        containerColor = colors.canvas,
        bottomBar = {
            if (showBottomBar) {
                androidx.compose.material3.Surface(
                    color = colors.surface,
                    shadowElevation = 0.dp,
                ) {
                    androidx.compose.foundation.layout.Column {
                        HorizontalDivider(
                            color = colors.divider,
                            thickness = 1.dp,
                        )
                        NavigationBar(
                            containerColor = colors.surface,
                        ) {
                            tabs.forEachIndexed { index, tab ->
                                NavigationBarItem(
                                    selected = selectedTab == index,
                                    onClick = { selectedTab = index },
                                    icon = { Icon(tab.icon, contentDescription = tab.label) },
                                    label = { Text(tab.label) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = colors.primary,
                                        selectedTextColor = colors.primary,
                                        unselectedIconColor = colors.textTertiary,
                                        unselectedTextColor = colors.textTertiary,
                                        indicatorColor = colors.primarySoft,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        Box(modifier = Modifier.padding(padding)) {
            when {
                state.selectedPostKey != null -> {
                    HistoryDetailScreen(
                        viewModel = viewModel,
                        postKey = state.selectedPostKey!!,
                        onBack = { viewModel.selectHistoryPost(null) },
                    )
                }
                selectedTab == 0 -> HomeScreen(viewModel)
                selectedTab == 1 -> HistoryScreen(viewModel)
                else -> SettingsScreen(viewModel)
            }
        }
    }
}

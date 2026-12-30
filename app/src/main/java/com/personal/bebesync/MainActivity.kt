package com.personal.bebesync

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import com.personal.bebesync.ui.MainScreen
import com.personal.bebesync.ui.theme.BebeSyncTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge 활성화 (상태바/네비게이션 바 투명)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            BebeSyncTheme {
                MainScreen()
            }
        }
    }
}

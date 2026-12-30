package com.personal.bebesync.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat

// ============ Toss Colors ============

data class TossColors(
    val canvas: Color,
    val surface: Color,
    val primary: Color,
    val primarySoft: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val success: Color,
    val successBg: Color,
    val error: Color,
    val errorBg: Color,
    val warning: Color,
    val warningBg: Color,
    val divider: Color,
)

private val LightTossColors = TossColors(
    canvas = Color(0xFFF2F4F6),
    surface = Color(0xFFFFFFFF),
    primary = Color(0xFF3182F6),
    primarySoft = Color(0xFFE8F3FF),
    textPrimary = Color(0xFF191F28),
    textSecondary = Color(0xFF4E5968),
    textTertiary = Color(0xFF8B95A1),
    success = Color(0xFF00A86B),
    successBg = Color(0xFFE6F7F0),
    error = Color(0xFFF04452),
    errorBg = Color(0xFFFFECEE),
    warning = Color(0xFFF59F00),
    warningBg = Color(0xFFFFF4E0),
    divider = Color(0xFFE5E8EB),
)

private val DarkTossColors = TossColors(
    canvas = Color(0xFF101012),
    surface = Color(0xFF1C1C22),
    primary = Color(0xFF4593FC),
    primarySoft = Color(0xFF1B2D47),
    textPrimary = Color(0xFFF2F4F6),
    textSecondary = Color(0xFFB0B8C1),
    textTertiary = Color(0xFF6B7684),
    success = Color(0xFF25C184),
    successBg = Color(0xFF142E24),
    error = Color(0xFFFF5C6C),
    errorBg = Color(0xFF35191D),
    warning = Color(0xFFFFB72B),
    warningBg = Color(0xFF332712),
    divider = Color(0xFF2C2C34),
)

val LocalTossColors = staticCompositionLocalOf<TossColors> { LightTossColors }

// Material3 ColorScheme을 TossColors로 매핑
private fun TossColors.toColorScheme(dark: Boolean) = if (dark) darkColorScheme(
    primary = primary,
    onPrimary = Color.White,
    primaryContainer = primarySoft,
    onPrimaryContainer = primary,
    secondary = textSecondary,
    onSecondary = Color.White,
    secondaryContainer = canvas,
    onSecondaryContainer = textPrimary,
    tertiary = warning,
    onTertiary = Color.White,
    tertiaryContainer = warningBg,
    onTertiaryContainer = warning,
    error = this.error,
    onError = Color.White,
    errorContainer = errorBg,
    onErrorContainer = this.error,
    background = canvas,
    onBackground = textPrimary,
    surface = surface,
    onSurface = textPrimary,
    surfaceVariant = canvas,
    onSurfaceVariant = textSecondary,
    outline = divider,
    outlineVariant = divider,
    scrim = Color.Black.copy(alpha = 0.4f),
    surfaceTint = primary,
) else lightColorScheme(
    primary = primary,
    onPrimary = Color.White,
    primaryContainer = primarySoft,
    onPrimaryContainer = primary,
    secondary = textSecondary,
    onSecondary = Color.White,
    secondaryContainer = canvas,
    onSecondaryContainer = textPrimary,
    tertiary = warning,
    onTertiary = Color.White,
    tertiaryContainer = warningBg,
    onTertiaryContainer = warning,
    error = this.error,
    onError = Color.White,
    errorContainer = errorBg,
    onErrorContainer = this.error,
    background = canvas,
    onBackground = textPrimary,
    surface = surface,
    onSurface = textPrimary,
    surfaceVariant = canvas,
    onSurfaceVariant = textSecondary,
    outline = divider,
    outlineVariant = divider,
    scrim = Color.Black.copy(alpha = 0.4f),
    surfaceTint = primary,
)

// ============ Toss Typography ============

private val TossTypography = Typography(
    headlineLarge = TextStyle(
        fontSize = 24.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 32.sp,
        letterSpacing = (-0.5).sp,
    ),
    headlineMedium = TextStyle(
        fontSize = 22.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 28.sp,
        letterSpacing = (-0.5).sp,
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 15.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
    ),
    bodySmall = TextStyle(
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
    ),
    labelLarge = TextStyle(
        fontSize = 16.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
    ),
)

// ============ Theme Composable ============

@Composable
fun BebeSyncTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val tossColors = if (darkTheme) DarkTossColors else LightTossColors
    val colorScheme = tossColors.toColorScheme(darkTheme)

    // Pixel 1(API 29) 포함 라이트/다크 모드에서 상태바·3버튼 네비게이션 아이콘 가독성 동기화.
    // WindowInsetsControllerCompat는 API 27 미만(navigation bar appearance)에서 무효(no-op)이다.
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            (view.context as? Activity)?.window?.let { window ->
                WindowInsetsControllerCompat(window, view).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
        }
    }

    CompositionLocalProvider(LocalTossColors provides tossColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = TossTypography,
            content = content,
        )
    }
}

// 편의 접근자
val androidx.compose.material3.MaterialTheme.tossColors: TossColors
    @Composable
    get() = LocalTossColors.current

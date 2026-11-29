package com.mark.babylog

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

internal enum class ThemeMode(val label: String, val platformMode: Int, val nightUiMode: Int?) {
    SYSTEM("Как на устройстве", UiModeManager.MODE_NIGHT_AUTO, null),
    LIGHT("Светлая", UiModeManager.MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_NO),
    DARK("Тёмная", UiModeManager.MODE_NIGHT_YES, Configuration.UI_MODE_NIGHT_YES),
}

private val Context.appearancePreferences
    get() = getSharedPreferences("appearance", Context.MODE_PRIVATE)

internal var Context.themeMode: ThemeMode
    get() {
        val savedMode = appearancePreferences.getString("theme_mode", null)
        return ThemeMode.entries.firstOrNull { it.name == savedMode } ?: ThemeMode.SYSTEM
    }
    set(value) {
        appearancePreferences.edit().putString("theme_mode", value.name).apply()
    }

private val Light =
    lightColorScheme(
        primary = Color(0xFF594B87),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFEAE4FB),
        onPrimaryContainer = Color(0xFF332851),
        secondary = Color(0xFF885333),
        secondaryContainer = Color(0xFFFFE6D2),
        onSecondaryContainer = Color(0xFF492C1A),
        background = Color(0xFFF8F6F2),
        onBackground = Color(0xFF24212C),
        surface = Color(0xFFFFFDFA),
        onSurface = Color(0xFF24212C),
        surfaceVariant = Color(0xFFECE7EF),
        onSurfaceVariant = Color(0xFF514B59),
        outlineVariant = Color(0xFFDBD5DD),
    )

internal val Dark =
    darkColorScheme(
        primary = Color(0xFFCEBDF6),
        onPrimary = Color(0xFF302447),
        primaryContainer = Color(0xFF372F4E),
        onPrimaryContainer = Color(0xFFEDE4FF),
        secondary = Color(0xFFEEBC95),
        secondaryContainer = Color(0xFF42332C),
        onSecondaryContainer = Color(0xFFFFE5CF),
        background = Color(0xFF16151C),
        onBackground = Color(0xFFEDE8F1),
        surface = Color(0xFF201E27),
        onSurface = Color(0xFFEDE8F1),
        surfaceVariant = Color(0xFF35313E),
        onSurfaceVariant = Color(0xFFD0C8D7),
        outlineVariant = Color(0xFF4A4452),
    )

@Composable
fun BabyTheme(content: @Composable () -> Unit) =
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = Typography(),
        content = content,
    )

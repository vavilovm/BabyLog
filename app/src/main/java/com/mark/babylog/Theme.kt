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
        primary = Color(0xFF65558F),
        secondary = Color(0xFF7D5260),
        surfaceVariant = Color(0xFFE7E0EC),
    )

internal val Dark =
    darkColorScheme(
        primary = Color(0xFFB7A4DB),
        onPrimary = Color(0xFF241A38),
        primaryContainer = Color(0xFF373044),
        onPrimaryContainer = Color(0xFFE4DCEC),
        surfaceVariant = Color(0xFF302D34),
        secondary = Color(0xFFEFB8C8),
        background = Color(0xFF141218),
        surface = Color(0xFF211F26),
    )

@Composable
fun BabyTheme(content: @Composable () -> Unit) =
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = Typography(),
        content = content,
    )

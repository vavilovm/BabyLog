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
        primary = Color(0xFF465794),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFE0E8FF),
        onPrimaryContainer = Color(0xFF192D5A),
        secondary = Color(0xFF934618),
        tertiary = Color(0xFF28746D),
        secondaryContainer = Color(0xFFFFE7CD),
        onSecondaryContainer = Color(0xFF502B15),
        background = Color(0xFFFBF9F5),
        onBackground = Color(0xFF1E293E),
        surface = Color(0xFFFFFDFA),
        onSurface = Color(0xFF1E293E),
        surfaceVariant = Color(0xFFE6EBF3),
        onSurfaceVariant = Color(0xFF47546B),
        outlineVariant = Color(0xFFD7DDE8),
    )

internal val Dark =
    darkColorScheme(
        primary = Color(0xFFB4C8FF),
        onPrimary = Color(0xFF142950),
        primaryContainer = Color(0xFF20365D),
        onPrimaryContainer = Color(0xFFE4ECFF),
        secondary = Color(0xFFF7C18D),
        tertiary = Color(0xFF8FD4C8),
        secondaryContainer = Color(0xFF3C302A),
        onSecondaryContainer = Color(0xFFFFE6CE),
        background = Color(0xFF101827),
        onBackground = Color(0xFFE6EDFB),
        surface = Color(0xFF172237),
        onSurface = Color(0xFFE6EDFB),
        surfaceVariant = Color(0xFF26354D),
        onSurfaceVariant = Color(0xFFBDCAE0),
        outlineVariant = Color(0xFF384964),
    )

@Composable
fun BabyTheme(content: @Composable () -> Unit) =
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        typography = Typography(),
        content = content,
    )

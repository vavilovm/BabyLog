package com.mark.babylog

import android.content.ComponentName
import android.content.res.Configuration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import com.mark.babylog.audio.SoundscapeService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = BabyLogApp::class, shadows = [StartupAppShadow::class])
class StartupTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun realActivityOpensSleepScreenAndAppliesThemeSetting() {
        compose.onNodeWithText("Сон малыша").assertExists()
        compose.onNodeWithText("Update app").assertDoesNotExist()
        compose.onNodeWithContentDescription("Настройки").assertExists()
        compose.onNodeWithContentDescription("Звуки для сна").assertExists()
        val app = compose.activity.application as BabyLogApp
        kotlinx.coroutines.runBlocking {
            app.database
                .events()
                .putProfile(com.mark.babylog.data.BabyProfile(birthday = "2026-01-01"))
            val start =
                java.time.LocalDate.now()
                    .atTime(1, 0)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
            app.database
                .events()
                .insert(
                    com.mark.babylog.data.BabyEvent(
                        type = com.mark.babylog.data.EventType.SLEEP,
                        detail = "BACK",
                        startedAt = start,
                        endedAt = start + 3_600_000,
                        sleepRecordVersion = 1,
                    )
                )
        }
        compose.onNodeWithContentDescription("Настройки").performClick()
        compose.onNodeWithText("Update app").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Готово").performClick()
        compose.onNodeWithText("Журнал").performClick()
        compose.onNodeWithText("Для ИИ / CSV").assertIsDisplayed().performClick()
        compose.onNodeWithText("Всё время").assertIsSelected()
        compose.onNodeWithText("14 дней").performScrollTo().performClick()
        compose.onNodeWithText("Сон за последние 14 дн.", substring = true).assertExists()
        compose.onNodeWithText("Полный CSV…").assertDoesNotExist()
        compose.onNodeWithText("Сохранить CSV").assertIsDisplayed()
        compose.onNodeWithText("Копировать").assertIsDisplayed()
        compose.onNodeWithText("Поделиться").assertIsDisplayed()
        compose.onNodeWithText("Закрыть").performClick()
        compose.onNodeWithText("Ритм").performClick()
        compose.waitUntil(5_000) {
            compose
                .onAllNodesWithContentDescription("сон 01:00 — 02:00", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }

        compose.onNodeWithContentDescription("Настройки").performClick()
        compose.onNodeWithText("Тема · Как на устройстве").performClick()
        compose.onNodeWithText("Как на устройстве").assertIsSelected()
        compose.onNodeWithText("Тёмная").performClick()
        compose.onNodeWithText("Тема · Тёмная").assertIsDisplayed()
        assertEquals(ThemeMode.DARK, app.themeMode)
        assertEquals(
            Configuration.UI_MODE_NIGHT_YES,
            compose.activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
        )
        compose.runOnIdle {
            val window = compose.activity.window
            assertFalse(
                WindowCompat.getInsetsController(window, window.decorView)
                    .isAppearanceLightNavigationBars
            )
        }
        compose.onNodeWithText("Тема · Тёмная").performClick()
        compose.onNodeWithText("Как на устройстве").performClick()
        compose.onNodeWithText("Тема · Как на устройстве").assertIsDisplayed()
        assertEquals(ThemeMode.SYSTEM, app.themeMode)
    }
}

@Implements(BabyLogApp::class)
class StartupAppShadow : org.robolectric.shadows.ShadowApplication() {
    @org.robolectric.annotation.RealObject lateinit var app: BabyLogApp

    @Implementation
    fun onCreate() {
        // Robolectric does not start a MediaSessionService when binding to it.
        declareComponentUnbindable(ComponentName(app, SoundscapeService::class.java))
        // Robolectric omits the Android Startup provider. Initialize its WorkManager
        // dependency before running the real Application.onCreate.
        androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        org.robolectric.shadow.api.Shadow.directlyOn<Unit, BabyLogApp>(
            app,
            BabyLogApp::class.java,
            "onCreate",
        )
    }
}

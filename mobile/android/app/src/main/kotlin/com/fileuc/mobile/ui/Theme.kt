package com.fileuc.mobile.ui

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Window
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat

val FileUCViolet = Color(0xFF7066E0)
val FileUCEmerald = Color(0xFF22C55E)

private val DarkBgHex = 0xFF0F1117.toInt()
private val LightBgHex = 0xFFF5F6F8.toInt()

private val DarkPalette = darkColorScheme(
    primary = FileUCViolet,
    onPrimary = Color.White,
    secondaryContainer = Color(0xFF222633),
    onSecondaryContainer = Color(0xFFF8FAFC),
    background = Color(0xFF0F1117),
    surface = Color(0xFF181B24),
    surfaceVariant = Color(0xFF222633),
    surfaceContainerLow = Color(0xFF151821),
    surfaceContainer = Color(0xFF181B24),
    surfaceContainerHigh = Color(0xFF1F232F),
    surfaceContainerHighest = Color(0xFF252A38),
    outline = Color(0xFF33394A),
    outlineVariant = Color(0xFF262B38),
    onBackground = Color(0xFFF8FAFC),
    onSurface = Color(0xFFF8FAFC),
    onSurfaceVariant = Color(0xFF94A3B8),
    error = Color(0xFFEF4444),
    onError = Color.White,
    errorContainer = Color(0xFF3F1D24),
    onErrorContainer = Color(0xFFFCA5A5)
)

private val LightPalette = lightColorScheme(
    primary = FileUCViolet,
    onPrimary = Color.White,
    secondaryContainer = Color(0xFFE8EAF2),
    onSecondaryContainer = Color(0xFF111827),
    background = Color(0xFFF5F6F8),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFEEF0F5),
    surfaceContainerLow = Color(0xFFFBFBFC),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFF3F4F6),
    surfaceContainerHighest = Color(0xFFFFFFFF),
    outline = Color(0xFFD1D5DB),
    outlineVariant = Color(0xFFE5E7EB),
    onBackground = Color(0xFF111827),
    onSurface = Color(0xFF111827),
    onSurfaceVariant = Color(0xFF6B7280),
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF991B1B)
)

enum class AppThemeMode(val key: String, val label: String) {
    SYSTEM("system", "System"),
    DARK("dark", "Dark"),
    LIGHT("light", "Light");

    companion object {
        fun fromKey(raw: String?): AppThemeMode =
            entries.firstOrNull { it.key == raw } ?: SYSTEM
    }
}

/**
 * Synchronous, flicker-free theme store backed by MODE_PRIVATE SharedPreferences and
 * Android 12+ UiModeManager persistence so cold splash screens and Activities render
 * in the exact chosen appearance from Frame 0.
 */
object ThemeStore {
    private const val PREFS_NAME = "fileuc_ui_prefs"
    private const val KEY_THEME_MODE = "theme_mode"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingNightSync: Runnable? = null

    @Volatile
    private var cachedMode: AppThemeMode? = null

    fun getMode(context: Context): AppThemeMode {
        cachedMode?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val parsed = AppThemeMode.fromKey(prefs.getString(KEY_THEME_MODE, AppThemeMode.SYSTEM.key))
        cachedMode = parsed
        return parsed
    }

    fun setMode(context: Context, mode: AppThemeMode) {
        cachedMode = mode
        val appCtx = context.applicationContext
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, mode.key)
            .apply()

        pendingNightSync?.let { mainHandler.removeCallbacks(it) }
        if (mode == AppThemeMode.SYSTEM) {
            pendingNightSync = null
            syncPlatformNightMode(appCtx, mode)
        } else {
            // Sync OS per-app night mode slightly after the UI frame settles so Popup & Page
            // switch in unison while still persisting before the user exits or swipes the app.
            val task = Runnable { syncPlatformNightMode(appCtx, mode) }
            pendingNightSync = task
            mainHandler.postDelayed(task, 350L)
        }
    }

    fun flushPlatformNightMode(context: Context) {
        pendingNightSync?.let { mainHandler.removeCallbacks(it) }
        pendingNightSync = null
        syncPlatformNightMode(context.applicationContext, getMode(context))
    }

    fun syncPlatformNightMode(context: Context, mode: AppThemeMode = getMode(context)) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val umm = context.applicationContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
                val nightMode = when (mode) {
                    AppThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
                    AppThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
                    AppThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
                }
                umm?.setApplicationNightMode(nightMode)
            }
        }
    }

    fun resolveIsDark(uiModeMask: Int, mode: AppThemeMode): Boolean {
        return when (mode) {
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
            AppThemeMode.SYSTEM ->
                (uiModeMask and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }

    @Suppress("DEPRECATION")
    fun applyWindowBars(window: Window, isDark: Boolean, translucent: Boolean = false) {
        if (!translucent) {
            val bgColor = if (isDark) DarkBgHex else LightBgHex
            window.setBackgroundDrawable(ColorDrawable(bgColor))
            window.statusBarColor = bgColor
            window.navigationBarColor = bgColor
        } else {
            window.statusBarColor = AndroidColor.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                window.navigationBarColor = AndroidColor.TRANSPARENT
            }
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
    }
}

@Composable
fun FileUCTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkPalette else LightPalette,
        content = content
    )
}

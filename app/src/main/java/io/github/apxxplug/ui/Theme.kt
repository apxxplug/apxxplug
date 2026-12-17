package io.github.apxxplug.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.materialkolor.PaletteStyle
import com.materialkolor.rememberDynamicColorScheme

/** Theme setting: follow the system, or always light / dark. */
const val THEME_SYSTEM = 0
const val THEME_LIGHT = 1
const val THEME_DARK = 2

/** Accent setting: an ARGB color, or this for the wallpaper colors (Android 12+). */
const val ACCENT_YOU = 0
const val ACCENT_DEFAULT = 0xFFEC407A.toInt()
val ACCENTS = listOf(ACCENT_DEFAULT, 0xFFAB47BC.toInt(), 0xFF42A5F5.toInt(), 0xFF26A69A.toInt(), 0xFF66BB6A.toInt(), 0xFFFFA726.toInt())

val materialYou get() = Build.VERSION.SDK_INT >= 31

@Composable
fun isDark(theme: Int) = when (theme) {
    THEME_LIGHT -> false
    THEME_DARK -> true
    else -> isSystemInDarkTheme()
}

@Composable
fun AppTheme(theme: Int, accent: Int, content: @Composable () -> Unit) {
    val dark = isDark(theme)
    val ctx = LocalContext.current
    val scheme = if (accent == ACCENT_YOU && materialYou) {
        if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else {
        // Fidelity keeps the picked color recognizable instead of toning it down.
        rememberDynamicColorScheme(Color(if (accent == ACCENT_YOU) ACCENT_DEFAULT else accent), dark, style = PaletteStyle.Fidelity)
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

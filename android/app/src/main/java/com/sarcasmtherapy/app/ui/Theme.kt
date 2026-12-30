package com.sarcasmtherapy.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFFF4A261),
    onPrimary = Color(0xFF1F1308),
    primaryContainer = Color(0xFF3E2A19),
    onPrimaryContainer = Color(0xFFFFDCC2),
    secondary = Color(0xFF8AB4F8),
    onSecondary = Color(0xFF0E1D36),
    secondaryContainer = Color(0xFF233047),
    onSecondaryContainer = Color(0xFFD6E4FF),
    background = Color(0xFF12141C),
    onBackground = Color(0xFFE7E8EE),
    surface = Color(0xFF1A1D28),
    onSurface = Color(0xFFE7E8EE),
    surfaceVariant = Color(0xFF242837),
    onSurfaceVariant = Color(0xFFB7BCCB),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF2D0606),
    errorContainer = Color(0xFF4A181C),
    onErrorContainer = Color(0xFFFFDAD8)
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFFB85D19),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDCC2),
    onPrimaryContainer = Color(0xFF371600),
    secondary = Color(0xFF3B5BA9),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD9E2FF),
    onSecondaryContainer = Color(0xFF001945),
    background = Color(0xFFF8F7F4),
    onBackground = Color(0xFF1B1C20),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1B1C20),
    surfaceVariant = Color(0xFFEBE8E1),
    onSurfaceVariant = Color(0xFF4B4D55),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002)
)

@Composable
fun SarcasmTherapyTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}

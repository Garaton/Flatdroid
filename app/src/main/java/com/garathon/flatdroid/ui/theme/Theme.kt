package com.garathon.flatdroid.ui.theme

import android.app.ActivityManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.toArgb
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.Color
import com.garathon.flatdroid.settings.InterfaceTheme
import com.garathon.flatdroid.settings.LiveSettings
import androidx.compose.ui.platform.LocalContext

@Composable
fun FlatdroidTheme(
    theme: InterfaceTheme = LiveSettings.theme.collectAsState().value,
    // Dynamic color is available on Android 12+
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val darkTheme = theme.isDark(isSystemInDarkTheme())
    val pureBlack = theme == InterfaceTheme.AMOLED
    val scheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }
    val colorScheme = if (darkTheme && pureBlack) {
        scheme.copy(
            background = Color.Black, surface = Color.Black, surfaceDim = Color.Black,
            surfaceContainerLowest = Color.Black, surfaceContainerLow = Color.Black, surfaceContainer = Color.Black,
        )
    } else {
        scheme
    }

    // Recent apps draw a hidden screen (Hide Flatdroid's screen) as the task's background colour:
    // the one shown now, not the XML theme's (settable from Android 13).
    val activity = LocalActivity.current
    val background = colorScheme.background.toArgb()
    LaunchedEffect(background) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity?.setTaskDescription(ActivityManager.TaskDescription.Builder().setBackgroundColor(background).build())
        }
    }

    val reduceMotion = LiveSettings.user.collectAsState().value?.reduceMotion == true
    val overscroll = LocalOverscrollFactory.current
    CompositionLocalProvider(
        LocalReduceMotion provides reduceMotion,
        // Dragged past its end, a list doesn't stretch.
        LocalOverscrollFactory provides if (reduceMotion) null else overscroll,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            shapes = FlatdroidShapes,
            content = content
        )
    }
}
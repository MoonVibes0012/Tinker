package com.tinker.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.tinker.app.core.log.TinkerLog
import com.tinker.app.core.ui.theme.Motion
import com.tinker.app.core.ui.theme.TinkerTheme
import com.tinker.app.feature.fastlog.FastLogScreen
import com.tinker.app.feature.home.HomeScreen
import com.tinker.app.feature.modmenu.ModMenuScreen
import com.tinker.app.feature.rustify.RustifyScreen
import com.tinker.app.feature.settings.SettingsScreen
import com.tinker.app.feature.submodule.SubmoduleScreen

/** 6 layar (rev A + rev F Submodul Rust + rev G Mod Menu) — navigasi `when(screen)`, tanpa Compose Navigation. */
enum class TinkerScreen { Home, Rustify, FastLog, Settings, Submodule, ModMenu }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        TinkerLog.i("Lifecycle", "MainActivity onCreate")
        TinkerLog.v("Lifecycle", "splash selesai · content dipasang")
        setContent {
            TinkerTheme {
                TinkerNav()
            }
        }
    }

    override fun onDestroy() {
        TinkerLog.i("Lifecycle", "MainActivity onDestroy")
        super.onDestroy()
    }
}

@Composable
fun TinkerNav() {
    var screen by rememberSaveable { mutableStateOf(TinkerScreen.Home) }

    LaunchedEffect(screen) {
        TinkerLog.i("Nav", "layar → ${screen.name}")
    }

    BackHandler(enabled = screen != TinkerScreen.Home) {
        screen = TinkerScreen.Home
    }

    AnimatedContent(
        targetState = screen,
        transitionSpec = {
            fadeIn(tween(Motion.EnterMs, easing = Motion.EnterEasing)) togetherWith
                fadeOut(tween(Motion.StandardMs, easing = Motion.StandardEasing))
        },
        label = "tinker-screen",
    ) { target ->
        when (target) {
            TinkerScreen.Home -> HomeScreen(
                onOpenRustify = { screen = TinkerScreen.Rustify },
                onOpenFastLog = { screen = TinkerScreen.FastLog },
                onOpenSettings = { screen = TinkerScreen.Settings },
                onOpenSubmodule = { screen = TinkerScreen.Submodule },
                onOpenModMenu = { screen = TinkerScreen.ModMenu },
            )

            TinkerScreen.Rustify -> RustifyScreen(onBack = { screen = TinkerScreen.Home })
            TinkerScreen.FastLog -> FastLogScreen(onBack = { screen = TinkerScreen.Home })
            TinkerScreen.Settings -> SettingsScreen(onBack = { screen = TinkerScreen.Home })
            TinkerScreen.Submodule -> SubmoduleScreen(onBack = { screen = TinkerScreen.Home })
            TinkerScreen.ModMenu -> ModMenuScreen(onBack = { screen = TinkerScreen.Home })
        }
    }
}

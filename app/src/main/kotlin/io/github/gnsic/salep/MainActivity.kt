// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import io.github.gnsic.salep.ui.AppModel
import io.github.gnsic.salep.ui.EditorScreen
import io.github.gnsic.salep.ui.LicensesScreen
import io.github.gnsic.salep.ui.NewProjectScreen
import io.github.gnsic.salep.ui.ProjectListScreen
import io.github.gnsic.salep.ui.Screen
import io.github.gnsic.salep.ui.kit.Palette
import io.github.gnsic.salep.ui.kit.Theme

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()

    /** Sound from an app that was left is a surprise. `onStop` can come seconds later than this. */
    override fun onPause() {
        super.onPause()
        model.pause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent {
            Theme {
                Box(Modifier.fillMaxSize().background(Palette.window).safeDrawingPadding()) {
                    when (val screen = model.screen) {
                        is Screen.Projects -> ProjectListScreen(model, screen.entries)
                        is Screen.Licenses -> LicensesScreen(model, screen.paragraphs)
                        is Screen.NewProject -> NewProjectScreen(model, screen.number, screen.presets)
                        is Screen.Editor -> EditorScreen(model, screen.project, screen.isSaved, screen.presets)
                    }
                }
            }
        }
    }
}

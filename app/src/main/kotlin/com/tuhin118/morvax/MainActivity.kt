package com.tuhin118.morvax

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModelProvider
import com.tuhin118.morvax.ui.motion.MotionConfigResolver
import com.tuhin118.morvax.ui.theme.MorvaxTheme
import com.tuhin118.morvax.ui.workspace.MorvaxWorkspaceScreen
import com.tuhin118.morvax.ui.workspace.MorvaxWorkspaceViewModel

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )

        val appContainer = (application as MorvaxApp).appContainer
        val viewModel = ViewModelProvider(
            this,
            appContainer.workspaceViewModelFactory
        )[MorvaxWorkspaceViewModel::class.java]

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            val motionConfig = remember(
                uiState.preferences.performanceProfile,
                uiState.preferences.reducedMotionSetting,
                uiState.diagnostics.isSystemReducedMotion,
                uiState.diagnostics.isPowerSaveMode
            ) {
                MotionConfigResolver.resolve(
                    selectedProfile = uiState.preferences.performanceProfile,
                    reducedMotionSetting = uiState.preferences.reducedMotionSetting,
                    diagnostics = uiState.diagnostics
                )
            }

            MorvaxTheme(motionConfig = motionConfig) {
                MorvaxWorkspaceScreen(
                    uiState = uiState,
                    onEvent = viewModel::onEvent
                )
            }
        }
    }
}

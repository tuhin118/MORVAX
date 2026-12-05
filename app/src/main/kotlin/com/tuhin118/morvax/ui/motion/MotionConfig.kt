package com.tuhin118.morvax.ui.motion

import androidx.compose.runtime.Immutable
import com.tuhin118.morvax.core.state.DeviceDiagnosticSnapshot
import com.tuhin118.morvax.core.state.PerformanceProfile
import com.tuhin118.morvax.core.state.ReducedMotionSetting

@Immutable
data class EffectiveMotionConfig(
    val effectiveProfile: PerformanceProfile = PerformanceProfile.LOW,
    val isReducedMotionActive: Boolean = false,
    val enableIdlePulse: Boolean = false,
    val enableActiveSpin: Boolean = false,
    val enableCardTransitions: Boolean = true,
    val transitionDurationMs: Int = 100
)

object MotionConfigResolver {

    fun resolve(
        selectedProfile: PerformanceProfile,
        reducedMotionSetting: ReducedMotionSetting,
        diagnostics: DeviceDiagnosticSnapshot
    ): EffectiveMotionConfig {
        val forceReducedMotion = when (reducedMotionSetting) {
            ReducedMotionSetting.ON -> true
            ReducedMotionSetting.OFF -> false
            ReducedMotionSetting.AUTO -> diagnostics.isSystemReducedMotion || diagnostics.isPowerSaveMode
        }

        if (forceReducedMotion || selectedProfile == PerformanceProfile.STATIC) {
            return EffectiveMotionConfig(
                effectiveProfile = PerformanceProfile.STATIC,
                isReducedMotionActive = true,
                enableIdlePulse = false,
                enableActiveSpin = false,
                enableCardTransitions = false,
                transitionDurationMs = 0
            )
        }

        return when (selectedProfile) {
            PerformanceProfile.STATIC -> EffectiveMotionConfig(
                effectiveProfile = PerformanceProfile.STATIC,
                isReducedMotionActive = true,
                enableIdlePulse = false,
                enableActiveSpin = false,
                enableCardTransitions = false,
                transitionDurationMs = 0
            )
            PerformanceProfile.LOW -> EffectiveMotionConfig(
                effectiveProfile = PerformanceProfile.LOW,
                isReducedMotionActive = false,
                enableIdlePulse = false,
                enableActiveSpin = false,
                enableCardTransitions = true,
                transitionDurationMs = 100
            )
            PerformanceProfile.MEDIUM -> EffectiveMotionConfig(
                effectiveProfile = PerformanceProfile.MEDIUM,
                isReducedMotionActive = false,
                enableIdlePulse = true,
                enableActiveSpin = true,
                enableCardTransitions = true,
                transitionDurationMs = 200
            )
            PerformanceProfile.HIGH -> EffectiveMotionConfig(
                effectiveProfile = PerformanceProfile.HIGH,
                isReducedMotionActive = false,
                enableIdlePulse = true,
                enableActiveSpin = true,
                enableCardTransitions = true,
                transitionDurationMs = 280
            )
        }
    }
}

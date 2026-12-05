package com.tuhin118.morvax.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tuhin118.morvax.core.state.ConnectionMode
import com.tuhin118.morvax.core.state.MorvaxActivityState
import com.tuhin118.morvax.ui.theme.LocalMorvaxColors
import com.tuhin118.morvax.ui.theme.LocalMorvaxMotionConfig
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryLabelStyle
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryValueStyle
import kotlinx.coroutines.isActive

@Composable
fun MorvaxAiCoreStage(
    activityState: MorvaxActivityState,
    connectionMode: ConnectionMode,
    statusDetail: String,
    compact: Boolean,
    modifier: Modifier = Modifier
) {
    val colors = LocalMorvaxColors.current
    val motionConfig = LocalMorvaxMotionConfig.current

    val primaryCoreColor = when (activityState) {
        MorvaxActivityState.ERROR -> colors.errorRed
        MorvaxActivityState.PAUSED -> colors.warningAmber
        MorvaxActivityState.SUCCESS -> colors.neonGreen
        MorvaxActivityState.THINKING,
        MorvaxActivityState.EXECUTING -> colors.neonGreen
        MorvaxActivityState.IDLE,
        MorvaxActivityState.LISTENING,
        MorvaxActivityState.SPEAKING -> {
            if (connectionMode == ConnectionMode.OFFLINE) colors.secondaryGreen else colors.neonGreen
        }
    }

    val outerRingColor = when (connectionMode) {
        ConnectionMode.ONLINE -> colors.secondaryGreen
        ConnectionMode.DEGRADED -> colors.warningAmber
        ConnectionMode.OFFLINE -> colors.offlineMuted
    }

    val pulseAnim = remember { Animatable(0f) }
    val sweepAnim = remember { Animatable(0f) }

    LaunchedEffect(
        activityState,
        motionConfig.enableIdlePulse,
        motionConfig.enableActiveSpin,
        motionConfig.isReducedMotionActive
    ) {
        if (motionConfig.isReducedMotionActive) {
            pulseAnim.snapTo(0f)
            sweepAnim.snapTo(0f)
            return@LaunchedEffect
        }

        when (activityState) {
            MorvaxActivityState.THINKING,
            MorvaxActivityState.EXECUTING -> {
                pulseAnim.snapTo(0.65f)
                if (motionConfig.enableActiveSpin) {
                    while (isActive) {
                        sweepAnim.animateTo(
                            targetValue = sweepAnim.value + 360f,
                            animationSpec = tween(durationMillis = 1600, easing = LinearEasing)
                        )
                    }
                } else {
                    sweepAnim.snapTo(45f)
                }
            }
            MorvaxActivityState.SUCCESS -> {
                sweepAnim.snapTo(0f)
                pulseAnim.snapTo(1f)
                pulseAnim.animateTo(0f, tween(durationMillis = 450, easing = FastOutSlowInEasing))
            }
            MorvaxActivityState.IDLE -> {
                sweepAnim.snapTo(0f)
                if (motionConfig.enableIdlePulse) {
                    while (isActive) {
                        pulseAnim.animateTo(1f, tween(durationMillis = 1600, easing = FastOutSlowInEasing))
                        pulseAnim.animateTo(0f, tween(durationMillis = 1600, easing = FastOutSlowInEasing))
                    }
                } else {
                    pulseAnim.snapTo(0.25f)
                }
            }
            MorvaxActivityState.ERROR,
            MorvaxActivityState.PAUSED,
            MorvaxActivityState.LISTENING,
            MorvaxActivityState.SPEAKING -> {
                pulseAnim.snapTo(0.3f)
                sweepAnim.snapTo(0f)
            }
        }
    }

    val orbSize: Dp = if (compact) 52.dp else 112.dp
    val coreDescription = "MORVAX Core state ${activityState.name}, connection ${connectionMode.name}, $statusDetail"

    if (compact) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .semantics { contentDescription = coreDescription },
            verticalAlignment = Alignment.CenterVertically
        ) {
            CoreCanvasOrb(
                orbSize = orbSize,
                primaryColor = primaryCoreColor,
                outerColor = outerRingColor,
                pulse = pulseAnim.value,
                sweepAngle = sweepAnim.value,
                isActiveWork = activityState == MorvaxActivityState.THINKING ||
                    activityState == MorvaxActivityState.EXECUTING
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "STATE // ${activityState.name}",
                    style = MorvaxTelemetryLabelStyle,
                    color = primaryCoreColor
                )
                Text(
                    text = statusDetail,
                    style = MorvaxTelemetryValueStyle,
                    color = colors.textSecondary,
                    maxLines = 1
                )
            }
        }
    } else {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .semantics { contentDescription = coreDescription },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            CoreCanvasOrb(
                orbSize = orbSize,
                primaryColor = primaryCoreColor,
                outerColor = outerRingColor,
                pulse = pulseAnim.value,
                sweepAngle = sweepAnim.value,
                isActiveWork = activityState == MorvaxActivityState.THINKING ||
                    activityState == MorvaxActivityState.EXECUTING
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "CORE // ${activityState.name}",
                style = MorvaxTelemetryLabelStyle,
                color = primaryCoreColor
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = statusDetail,
                style = MorvaxTelemetryValueStyle,
                color = colors.textSecondary
            )
        }
    }
}

@Composable
private fun CoreCanvasOrb(
    orbSize: Dp,
    primaryColor: Color,
    outerColor: Color,
    pulse: Float,
    sweepAngle: Float,
    isActiveWork: Boolean
) {
    Box(modifier = Modifier.size(orbSize), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(orbSize)) {
            val radius = size.minDimension / 2f
            val center = Offset(size.width / 2f, size.height / 2f)

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        primaryColor.copy(alpha = 0.24f + pulse * 0.14f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = radius
                ),
                radius = radius,
                center = center
            )

            drawCircle(
                color = outerColor.copy(alpha = 0.42f),
                radius = radius * 0.86f,
                center = center,
                style = Stroke(width = 1.5.dp.toPx())
            )

            drawCircle(
                color = primaryColor.copy(alpha = 0.65f + pulse * 0.3f),
                radius = radius * (0.58f + pulse * 0.05f),
                center = center,
                style = Stroke(width = 2.dp.toPx())
            )

            if (isActiveWork) {
                val arcRadius = radius * 0.72f
                drawArc(
                    color = primaryColor,
                    startAngle = sweepAngle,
                    sweepAngle = 78f,
                    useCenter = false,
                    topLeft = Offset(center.x - arcRadius, center.y - arcRadius),
                    size = Size(arcRadius * 2f, arcRadius * 2f),
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }

            drawCircle(
                color = primaryColor,
                radius = radius * (0.20f + pulse * 0.04f),
                center = center
            )
        }
    }
}

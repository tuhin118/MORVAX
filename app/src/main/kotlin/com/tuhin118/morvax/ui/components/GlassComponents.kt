package com.tuhin118.morvax.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tuhin118.morvax.core.state.ConnectionMode
import com.tuhin118.morvax.data.model.ChatMessage
import com.tuhin118.morvax.data.model.MessageRole
import com.tuhin118.morvax.ui.theme.LocalMorvaxColors
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryLabelStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TopTelemetryBar(
    connectionMode: ConnectionMode,
    profileLabel: String,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalMorvaxColors.current
    val (modeText, modeColor) = when (connectionMode) {
        ConnectionMode.ONLINE -> "ONLINE" to colors.neonGreen
        ConnectionMode.DEGRADED -> "NO INTERNET" to colors.warningAmber
        ConnectionMode.OFFLINE -> "OFFLINE" to colors.offlineMuted
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        color = colors.glassSurface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, colors.borderSubtle)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(modeColor)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column {
                    Text(
                        text = "MORVAX",
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.textPrimary
                    )
                    Text(
                        text = "$modeText • $profileLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = modeColor
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.dimGreen.copy(alpha = 0.45f))
                    .border(1.dp, colors.borderSubtle, RoundedCornerShape(12.dp))
                    .clickable(onClick = onOpenSettings)
                    .semantics { contentDescription = "Open MORVAX Settings and Memory Control" },
                contentAlignment = Alignment.Center
            ) {
                MorvaxSettingsIcon(tint = colors.neonGreen)
            }
        }
    }
}

@Composable
fun DarkGlassCard(
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    backgroundColor: Color? = null,
    content: @Composable () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val resolvedBorder = borderColor ?: colors.borderSubtle
    val resolvedBg = backgroundColor ?: colors.glassSurface

    Surface(
        modifier = modifier,
        color = resolvedBg,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            width = 1.dp,
            brush = Brush.linearGradient(
                listOf(resolvedBorder, colors.borderDim)
            )
        )
    ) {
        content()
    }
}

@Composable
fun MessageBubbleCard(
    message: ChatMessage,
    onCopy: (String) -> Unit,
    onDelete: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalMorvaxColors.current
    val isUser = message.role == MessageRole.USER
    val timeText = formatShortTime(message.createdAt)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        DarkGlassCard(
            modifier = Modifier.widthIn(max = 310.dp),
            backgroundColor = if (isUser) colors.glassUserSurface else colors.glassSurface,
            borderColor = if (isUser) colors.neonGreen.copy(alpha = 0.35f) else colors.borderSubtle
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isUser) "YOU" else "MORVAX • LOCAL",
                        style = MorvaxTelemetryLabelStyle,
                        color = if (isUser) colors.neonGreen else colors.secondaryGreen
                    )
                    Text(
                        text = "$timeText • ${message.connectionTag}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.textSecondary
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.textPrimary
                )

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onCopy(message.content) }
                            .semantics { contentDescription = "Copy message" },
                        contentAlignment = Alignment.Center
                    ) {
                        MorvaxCopyIcon(tint = colors.textSecondary)
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onDelete(message.id) }
                            .semantics { contentDescription = "Delete message" },
                        contentAlignment = Alignment.Center
                    ) {
                        MorvaxDeleteIcon(tint = colors.textSecondary)
                    }
                }
            }
        }
    }
}

private fun formatShortTime(timestampMs: Long): String {
    val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
    return formatter.format(Date(timestampMs))
}

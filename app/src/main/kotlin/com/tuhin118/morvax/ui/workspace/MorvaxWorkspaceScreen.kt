package com.tuhin118.morvax.ui.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.tuhin118.morvax.core.state.MorvaxControlEvent
import com.tuhin118.morvax.core.state.MorvaxWorkspaceUiState
import com.tuhin118.morvax.ui.components.DarkGlassCard
import com.tuhin118.morvax.ui.components.MessageBubbleCard
import com.tuhin118.morvax.ui.components.MorvaxAiCoreStage
import com.tuhin118.morvax.ui.components.MorvaxSendIcon
import com.tuhin118.morvax.ui.components.MorvaxStopIcon
import com.tuhin118.morvax.ui.components.TopTelemetryBar
import com.tuhin118.morvax.ui.settings.MorvaxSettingsSheet
import com.tuhin118.morvax.ui.theme.LocalMorvaxColors
import com.tuhin118.morvax.ui.theme.LocalMorvaxMotionConfig
import com.tuhin118.morvax.ui.theme.MorvaxTelemetryLabelStyle

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MorvaxWorkspaceScreen(
    uiState: MorvaxWorkspaceUiState,
    onEvent: (MorvaxControlEvent) -> Unit
) {
    val colors = LocalMorvaxColors.current
    val motionConfig = LocalMorvaxMotionConfig.current
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var showSettingsSheet by remember { mutableStateOf(false) }

    val isKeyboardOpen = WindowInsets.isImeVisible
    val hasMessages by remember(uiState.messages) {
        derivedStateOf { uiState.messages.isNotEmpty() }
    }
    val compactCore = isKeyboardOpen || hasMessages

    LaunchedEffect(uiState.messages.size) {
        if (uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.lastIndex)
        }
    }

    LaunchedEffect(uiState.transientNotice) {
        val notice = uiState.transientNotice
        if (!notice.isNullOrBlank()) {
            Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
            onEvent(MorvaxControlEvent.DismissNotice)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        colors.dimGreen.copy(alpha = 0.28f),
                        colors.deepBackground,
                        colors.pureBlack
                    )
                )
            )
            .safeDrawingPadding()
            .imePadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopTelemetryBar(
                connectionMode = uiState.connectionMode,
                profileLabel = motionConfig.effectiveProfile.name,
                onOpenSettings = {
                    onEvent(MorvaxControlEvent.RefreshSystemInfo)
                    showSettingsSheet = true
                }
            )

            MorvaxAiCoreStage(
                activityState = uiState.activityState,
                connectionMode = uiState.connectionMode,
                statusDetail = uiState.statusDetail,
                compact = compactCore
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (uiState.messages.isEmpty()) {
                    EmptyWorkspaceWelcomeCard(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 16.dp)
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        items(
                            items = uiState.messages,
                            key = { it.id },
                            contentType = { it.role }
                        ) { message ->
                            MessageBubbleCard(
                                message = message,
                                onCopy = { text ->
                                    copyToClipboard(context, text)
                                },
                                onDelete = { id ->
                                    onEvent(MorvaxControlEvent.DeleteMessage(id))
                                }
                            )
                        }
                    }
                }
            }

            UnifiedInputDock(
                draftText = uiState.draftInput,
                isOperationActive = uiState.isOperationActive,
                onTextChange = { onEvent(MorvaxControlEvent.UpdateDraftInput(it)) },
                onSend = { onEvent(MorvaxControlEvent.SubmitInput) },
                onCancel = { onEvent(MorvaxControlEvent.CancelActiveOperation) }
            )
        }

        if (showSettingsSheet) {
            MorvaxSettingsSheet(
                uiState = uiState,
                onEvent = onEvent,
                onDismiss = { showSettingsSheet = false }
            )
        }
    }
}

@Composable
private fun EmptyWorkspaceWelcomeCard(modifier: Modifier = Modifier) {
    val colors = LocalMorvaxColors.current
    DarkGlassCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "MORVAX // PHASE 1 LOCAL FOUNDATION",
                style = MorvaxTelemetryLabelStyle,
                color = colors.neonGreen
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "স্বাগতম। এটি MORVAX-এর ইউনিফাইড ইন্টারফেস ও লোকাল মেমোরি ভিত্তি।",
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "নিচের বক্সে যেকোনো বার্তা লিখে লোকাল SQLite স্টোরেজ পরীক্ষা করতে পারেন, অথবা `/status` লিখে ডিভাইস ডায়াগনস্টিকস দেখতে পারেন। উপরের সেটিংস আইকন থেকে Memory Control Center ও Performance Profile পরিচালনা করুন।",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary
            )
        }
    }
}

@Composable
private fun UnifiedInputDock(
    draftText: String,
    isOperationActive: Boolean,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = LocalMorvaxColors.current
    val canSend = draftText.isNotBlank() && !isOperationActive

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        color = colors.glassSurface,
        shape = RoundedCornerShape(18.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.borderSubtle)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            OutlinedTextField(
                value = draftText,
                onValueChange = onTextChange,
                modifier = Modifier.weight(1f),
                enabled = !isOperationActive,
                maxLines = 4,
                placeholder = {
                    Text(
                        text = "বার্তা বা /status লিখুন...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary
                    )
                },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.textPrimary),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.neonGreen,
                    unfocusedBorderColor = colors.borderDim,
                    cursorColor = colors.neonGreen,
                    focusedContainerColor = colors.surfaceDark,
                    unfocusedContainerColor = colors.surfaceDark
                ),
                shape = RoundedCornerShape(14.dp)
            )

            Spacer(modifier = Modifier.width(8.dp))

            if (isOperationActive) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.errorRed.copy(alpha = 0.22f))
                        .border(1.dp, colors.errorRed, RoundedCornerShape(14.dp))
                        .clickable(onClick = onCancel)
                        .semantics { contentDescription = "Cancel active operation" },
                    contentAlignment = Alignment.Center
                ) {
                    MorvaxStopIcon(tint = colors.errorRed)
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (canSend) colors.neonGreen else colors.dimGreen.copy(alpha = 0.4f)
                        )
                        .border(
                            width = 1.dp,
                            color = if (canSend) colors.neonGreen else colors.borderDim,
                            shape = RoundedCornerShape(14.dp)
                        )
                        .clickable(enabled = canSend, onClick = onSend)
                        .semantics { contentDescription = "Send message" },
                    contentAlignment = Alignment.Center
                ) {
                    MorvaxSendIcon(
                        tint = if (canSend) colors.deepBackground else colors.textSecondary
                    )
                }
            }
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    if (clipboard != null) {
        clipboard.setPrimaryClip(ClipData.newPlainText("MORVAX Message", text))
        Toast.makeText(context, "Copied to clipboard", Toast.LENGTH_SHORT).show()
    }
}

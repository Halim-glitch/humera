package com.example.ui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.database.ConversationMessageEntity
import com.example.domain.models.AssistantState
import com.example.ui.theme.AbyssalNavy
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.DeepGlassSurface
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.GlassBorderCyan
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.PlasmaViolet
import com.example.ui.theme.StarlightWhite
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ConversationScreen(
    messages: List<ConversationMessageEntity>,
    streamingResponse: String,
    assistantState: AssistantState,
    onSendMessage: (String) -> Unit,
    onVoiceInput: () -> Unit,
    onStopSpeech: () -> Unit,
    onClearHistory: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var draftMessage by remember { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val filtered = remember(messages, searchQuery) {
        if (searchQuery.isBlank()) messages
        else messages.filter { it.content.contains(searchQuery, ignoreCase = true) }
    }

    LaunchedEffect(filtered.size, streamingResponse.length) {
        if (filtered.isNotEmpty()) {
            listState.animateScrollToItem(filtered.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianVoid)
    ) {
        // Header + Search
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("CONVERSATIONS", style = MaterialTheme.typography.headlineMedium, color = StarlightWhite)
                Text(
                    text = "English • Hindi • Bengali auto-detection",
                    style = MaterialTheme.typography.labelSmall,
                    color = NeonCyan
                )
            }
            IconButton(
                onClick = { showClearConfirm = true },
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(DeepGlassSurface)
                    .border(1.dp, GlassBorderSubtle, CircleShape)
                    .testTag("clear_chat_history_button")
            ) {
                Icon(Icons.Default.DeleteSweep, contentDescription = "Clear conversation history", tint = AlertCrimson)
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search dialogue memory...") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = NeonCyan) },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = NeonCyan,
                unfocusedBorderColor = GlassBorderSubtle,
                focusedTextColor = StarlightWhite,
                unfocusedTextColor = StarlightWhite
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .testTag("conversation_search_input")
        )

        Spacer(Modifier.height(10.dp))

        if (filtered.isEmpty() && streamingResponse.isBlank()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = NeonCyan,
                        modifier = Modifier.size(48.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "No Conversations Yet",
                        style = MaterialTheme.typography.titleLarge,
                        color = StarlightWhite
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Ask Humera in English, Hindi, or Bengali. All messages persist locally in Room.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(filtered, key = { it.id }) { item ->
                    MessageBubbleCard(item)
                }
                if (streamingResponse.isNotBlank()) {
                    item(key = "streaming_live") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(DeepGlassSurface)
                                .border(1.dp, PlasmaViolet.copy(alpha = 0.7f), RoundedCornerShape(18.dp))
                                .padding(14.dp)
                        ) {
                            Text("HUMERA • LIVE STREAM", style = MaterialTheme.typography.labelSmall, color = PlasmaViolet)
                            Spacer(Modifier.height(6.dp))
                            Text(streamingResponse, style = MaterialTheme.typography.bodyLarge, color = StarlightWhite)
                        }
                    }
                }
            }
        }

        // Bottom input bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(DeepGlassSurface.copy(alpha = 0.94f))
                .border(1.dp, GlassBorderSubtle)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = draftMessage,
                onValueChange = { draftMessage = it },
                placeholder = { Text("Message Humera...") },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = NeonCyan,
                    unfocusedBorderColor = GlassBorderSubtle,
                    focusedTextColor = StarlightWhite,
                    unfocusedTextColor = StarlightWhite
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("chat_message_input")
            )
            if (draftMessage.isNotBlank()) {
                IconButton(
                    onClick = {
                        val txt = draftMessage
                        draftMessage = ""
                        onSendMessage(txt)
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(NeonCyan)
                        .testTag("chat_send_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = ObsidianVoid)
                }
            } else {
                IconButton(
                    onClick = onVoiceInput,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (assistantState == AssistantState.LISTENING) HoloMint else NeonCyan)
                        .testTag("chat_mic_button")
                ) {
                    Icon(Icons.Default.Mic, contentDescription = "Voice input", tint = ObsidianVoid)
                }
            }
            if (assistantState == AssistantState.SPEAKING || assistantState == AssistantState.THINKING) {
                IconButton(
                    onClick = onStopSpeech,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(AlertCrimson.copy(alpha = 0.22f))
                        .border(1.dp, AlertCrimson, CircleShape)
                        .testTag("chat_interrupt_button")
                ) {
                    Icon(Icons.Default.Stop, contentDescription = "Interrupt speech", tint = AlertCrimson)
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = DeepGlassSurface,
            titleContentColor = StarlightWhite,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text("Clear Conversation History?") },
            text = { Text("This permanently deletes all saved Humera chat messages from local Room storage.") },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        onClearHistory()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AlertCrimson, contentColor = StarlightWhite)
                ) {
                    Text("Clear All")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun MessageBubbleCard(message: ConversationMessageEntity) {
    val isUser = message.role == "user"
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val timeLabel = timeFormat.format(Date(message.timestamp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .clip(RoundedCornerShape(18.dp))
                .background(
                    if (isUser) ElectricBlue.copy(alpha = 0.22f)
                    else AbyssalNavy
                )
                .border(
                    1.dp,
                    if (isUser) ElectricBlue.copy(alpha = 0.6f) else GlassBorderCyan.copy(alpha = 0.55f),
                    RoundedCornerShape(18.dp)
                )
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isUser) "YOU" else "HUMERA • ${message.languageTag}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isUser) ElectricBlue else NeonCyan
                )
                Text(
                    text = timeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = message.content,
                style = MaterialTheme.typography.bodyLarge,
                color = StarlightWhite
            )
            if (message.taskSummary.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = message.taskSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = HoloMint
                )
            }
        }
    }
}

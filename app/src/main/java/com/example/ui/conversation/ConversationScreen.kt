package com.example.ui.conversation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeNestedScroll
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ai.provider.FailoverStage
import com.example.ai.provider.FailoverStatusUpdate
import com.example.core.database.ConversationMessageEntity
import com.example.domain.models.AssistantState
import com.example.ui.theme.AbyssalNavy
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.DeepGlassSurface
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.GlassBorderCyan
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.PlasmaViolet
import com.example.ui.theme.SolarGold
import com.example.ui.theme.StarlightWhite
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val STARTER_PROMPTS = listOf(
    "Summarize today's priorities in 3 bullet points",
    "Explain quantum computing simply in Hinglish",
    "বাংলায় একটি ছোট অনুপ্রেরণামূলক বার্তা লিখো"
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConversationScreen(
    messages: List<ConversationMessageEntity>,
    streamingResponse: String,
    assistantState: AssistantState,
    liveFailoverStatus: FailoverStatusUpdate? = null,
    activeModelSubtitle: String = "",
    errorBanner: String? = null,
    canRetryLastPrompt: Boolean = false,
    isBottomBarVisible: Boolean = true,
    onSendMessage: (String) -> Unit,
    onVoiceInput: () -> Unit,
    onStopSpeech: () -> Unit,
    onClearHistory: () -> Unit,
    onRetryLastPrompt: () -> Unit = {},
    onDismissError: () -> Unit = {}
) {
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var draftMessage by rememberSaveable { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }
    var composerFocused by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val filtered = remember(messages, searchQuery) {
        if (searchQuery.isBlank()) messages
        else messages.filter { it.content.contains(searchQuery, ignoreCase = true) }
    }

    val isBusy = assistantState == AssistantState.CONNECTING ||
        assistantState == AssistantState.THINKING ||
        assistantState == AssistantState.SPEAKING

    val showThinkingCard = (assistantState == AssistantState.CONNECTING || assistantState == AssistantState.THINKING) &&
        streamingResponse.isBlank()

    // Determine whether the user is currently near the latest message (prevents yanking scroll when reading history)
    val isNearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total == 0) true
            else {
                val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= total - 2
            }
        }
    }

    // Track message count changes for smart auto-scroll
    var lastObservedMessageCount by remember { mutableStateOf(filtered.size) }
    LaunchedEffect(filtered.size, streamingResponse.length, showThinkingCard) {
        val totalItems = filtered.size +
            (if (streamingResponse.isNotBlank()) 1 else 0) +
            (if (showThinkingCard) 1 else 0)
        if (totalItems == 0) return@LaunchedEffect

        val latestIsNewUserMsg = filtered.size > lastObservedMessageCount && filtered.lastOrNull()?.role == "user"
        lastObservedMessageCount = filtered.size

        if (isNearBottom || latestIsNewUserMsg) {
            listState.scrollToItem(totalItems - 1)
        }
    }

    // Exact bottom inset handling:
    // - When MainActivity NavigationBar is visible, Scaffold already applied & consumed nav bar height, so apply imePadding() once.
    // - When MainActivity NavigationBar is hidden (IME open or standalone), apply ime.union(navigationBars) once to prevent double padding.
    val imeContainerModifier = if (isBottomBarVisible) {
        Modifier.imePadding()
    } else {
        Modifier.windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianVoid)
            .then(imeContainerModifier)
            .testTag("conversation_screen_root")
    ) {
        // Compact Top Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = "HUMERA CHAT",
                    style = MaterialTheme.typography.titleLarge,
                    color = StarlightWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = activeModelSubtitle.ifBlank { "English • Hindi • Bengali • Multi-Model Failover" },
                    style = MaterialTheme.typography.labelSmall,
                    color = NeonCyan,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("chat_active_model_subtitle")
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        searchExpanded = !searchExpanded
                        if (!searchExpanded) searchQuery = ""
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (searchExpanded) NeonCyan.copy(alpha = 0.2f) else DeepGlassSurface)
                        .border(1.dp, if (searchExpanded) NeonCyan else GlassBorderSubtle, CircleShape)
                        .testTag("toggle_chat_search_button")
                ) {
                    Icon(
                        imageVector = if (searchExpanded) Icons.Default.Close else Icons.Default.Search,
                        contentDescription = if (searchExpanded) "Close search" else "Search conversations",
                        tint = NeonCyan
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
                    Icon(
                        imageVector = Icons.Default.DeleteSweep,
                        contentDescription = "Clear conversation history",
                        tint = AlertCrimson
                    )
                }
            }
        }

        // Collapsible Search Bar
        AnimatedVisibility(
            visible = searchExpanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search dialogue memory...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = NeonCyan) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear search query", tint = MutedSlate)
                        }
                    }
                },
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
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag("conversation_search_input")
            )
        }

        // Uncluttered Live Model Failover Status Strip
        if (liveFailoverStatus != null && liveFailoverStatus.message.isNotBlank()) {
            LiveFailoverStatusPill(
                status = liveFailoverStatus,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }

        // Error Banner with Retry
        if (!errorBanner.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(AlertCrimson.copy(alpha = 0.16f))
                    .border(1.dp, AlertCrimson.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("chat_error_banner"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = AlertCrimson,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = errorBanner,
                    style = MaterialTheme.typography.bodySmall,
                    color = StarlightWhite,
                    modifier = Modifier.weight(1f)
                )
                if (canRetryLastPrompt) {
                    TextButton(
                        onClick = onRetryLastPrompt,
                        modifier = Modifier.testTag("chat_retry_button")
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, tint = SolarGold, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Retry", color = SolarGold)
                    }
                }
                IconButton(
                    onClick = onDismissError,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Dismiss error", tint = MutedSlate, modifier = Modifier.size(16.dp))
                }
            }
        }

        // Message List + Floating "Jump to latest" pill
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (filtered.isEmpty() && streamingResponse.isBlank() && !showThinkingCard) {
                EmptyChatHero(
                    isSearchFiltered = searchQuery.isNotBlank(),
                    onPromptSelected = { prompt ->
                        onSendMessage(prompt)
                    }
                )
            } else {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .imeNestedScroll()
                        .testTag("chat_messages_list")
                ) {
                    items(filtered, key = { it.id }) { item ->
                        MessageBubbleCard(item)
                    }
                    if (showThinkingCard) {
                        item(key = "thinking_placeholder") {
                            ThinkingPlaceholderBubble(
                                label = liveFailoverStatus?.message ?: "Humera is thinking..."
                            )
                        }
                    }
                    if (streamingResponse.isNotBlank()) {
                        item(key = "streaming_live") {
                            StreamingAssistantBubble(
                                text = streamingResponse,
                                candidateModel = liveFailoverStatus?.candidateModelId
                            )
                        }
                    }
                }

                // Jump to latest button when scrolled up
                androidx.compose.animation.AnimatedVisibility(
                    visible = !isNearBottom && filtered.isNotEmpty(),
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 12.dp)
                ) {
                    Surface(
                        onClick = {
                            scope.launch {
                                val lastIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                listState.animateScrollToItem(lastIdx)
                            }
                        },
                        shape = CircleShape,
                        color = DeepGlassSurface,
                        border = androidx.compose.foundation.BorderStroke(1.dp, NeonCyan.copy(alpha = 0.7f)),
                        shadowElevation = 6.dp,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("jump_to_latest_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = "Jump to latest message",
                                tint = NeonCyan
                            )
                        }
                    }
                }
            }
        }

        // Modern Dark Glassmorphism Multiline Chat Composer
        ChatComposerBar(
            draftMessage = draftMessage,
            onDraftChange = { draftMessage = it },
            assistantState = assistantState,
            isBusy = isBusy,
            isFocused = composerFocused,
            onFocusChanged = { composerFocused = it },
            onSend = {
                val trimmed = draftMessage.trim()
                if (trimmed.isNotEmpty()) {
                    draftMessage = ""
                    onSendMessage(trimmed)
                }
            },
            onVoiceInput = onVoiceInput,
            onStop = onStopSpeech
        )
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
private fun ChatComposerBar(
    draftMessage: String,
    onDraftChange: (String) -> Unit,
    assistantState: AssistantState,
    isBusy: Boolean,
    isFocused: Boolean,
    onFocusChanged: (Boolean) -> Unit,
    onSend: () -> Unit,
    onVoiceInput: () -> Unit,
    onStop: () -> Unit
) {
    val borderColor by animateColorAsState(
        targetValue = when {
            assistantState == AssistantState.LISTENING -> HoloMint
            isFocused -> NeonCyan
            isBusy -> SolarGold.copy(alpha = 0.7f)
            else -> GlassBorderSubtle
        },
        animationSpec = tween(220),
        label = "composerBorderColor"
    )
    val canSend = draftMessage.trim().isNotEmpty()

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    colors = listOf(ObsidianVoid.copy(alpha = 0.92f), AbyssalNavy)
                )
            )
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("chat_composer_bar")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 720.dp)
                .align(Alignment.Center)
                .clip(RoundedCornerShape(24.dp))
                .background(DeepGlassSurface.copy(alpha = 0.95f))
                .border(1.2.dp, borderColor, RoundedCornerShape(24.dp))
                .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 40.dp)
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (draftMessage.isEmpty()) {
                    Text(
                        text = "Ask Humera anything (EN / HI / BN)...",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MutedSlate,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = draftMessage,
                    onValueChange = onDraftChange,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = StarlightWhite),
                    cursorBrush = SolidColor(NeonCyan),
                    minLines = 1,
                    maxLines = 5,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Default
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { onFocusChanged(it.isFocused) }
                        .testTag("chat_message_input")
                )
            }

            if (isBusy) {
                IconButton(
                    onClick = onStop,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(AlertCrimson.copy(alpha = 0.22f))
                        .border(1.dp, AlertCrimson, CircleShape)
                        .testTag("chat_interrupt_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = "Stop generating or speaking",
                        tint = AlertCrimson
                    )
                }
            }

            if (canSend) {
                IconButton(
                    onClick = onSend,
                    enabled = !isBusy,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (isBusy) MutedSlate.copy(alpha = 0.4f) else NeonCyan)
                        .testTag("chat_send_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Send message",
                        tint = ObsidianVoid
                    )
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
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = "Voice input",
                        tint = ObsidianVoid
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveFailoverStatusPill(
    status: FailoverStatusUpdate,
    modifier: Modifier = Modifier
) {
    val isSwitching = status.stage == FailoverStage.SWITCHING_MODEL || status.stage == FailoverStage.SWITCHING_KEY
    val isInProgress = status.stage == FailoverStage.CONNECTING ||
        status.stage == FailoverStage.CHECKING_MODEL ||
        status.stage == FailoverStage.TRYING_PRIMARY ||
        status.stage == FailoverStage.GENERATING ||
        isSwitching
    val accent = when (status.stage) {
        FailoverStage.COMPLETED -> HoloMint
        FailoverStage.FAILED -> AlertCrimson
        FailoverStage.SWITCHING_MODEL, FailoverStage.SWITCHING_KEY -> AmberWarning
        else -> NeonCyan
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(accent.copy(alpha = 0.12f))
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("chat_failover_status_pill"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        when {
            isInProgress -> CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = accent
            )
            status.stage == FailoverStage.COMPLETED -> Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = HoloMint,
                modifier = Modifier.size(15.dp)
            )
            else -> Icon(
                imageVector = Icons.Default.Sync,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(15.dp)
            )
        }
        Text(
            text = status.message,
            style = MaterialTheme.typography.labelSmall,
            color = StarlightWhite,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun EmptyChatHero(
    isSearchFiltered: Boolean,
    onPromptSelected: (String) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.widthIn(max = 460.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(60.dp)
                    .clip(CircleShape)
                    .background(NeonCyan.copy(alpha = 0.14f))
                    .border(1.dp, NeonCyan.copy(alpha = 0.5f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = NeonCyan,
                    modifier = Modifier.size(30.dp)
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = if (isSearchFiltered) "No Matching Messages" else "Start a Conversation",
                style = MaterialTheme.typography.titleLarge,
                color = StarlightWhite,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (isSearchFiltered) {
                    "Try a different keyword to search local dialogue memory."
                } else {
                    "Ask Humera in English, Hindi, Hinglish, or Bengali with live Gemini multi-model failover."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (!isSearchFiltered) {
                Spacer(Modifier.height(16.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    STARTER_PROMPTS.forEachIndexed { idx, prompt ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(DeepGlassSurface)
                                .border(1.dp, GlassBorderSubtle, RoundedCornerShape(14.dp))
                                .clickable { onPromptSelected(prompt) }
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                .testTag("starter_prompt_$idx")
                        ) {
                            Text(
                                text = prompt,
                                style = MaterialTheme.typography.bodyMedium,
                                color = StarlightWhite
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThinkingPlaceholderBubble(label: String) {
    val transition = rememberInfiniteTransition(label = "thinkingPulse")
    val alpha by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
        label = "thinkingAlpha"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth(0.82f)
            .clip(RoundedCornerShape(18.dp))
            .background(AbyssalNavy)
            .border(1.dp, NeonCyan.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .padding(14.dp)
            .testTag("chat_thinking_bubble"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = NeonCyan
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = StarlightWhite,
            modifier = Modifier.alpha(alpha)
        )
    }
}

@Composable
private fun StreamingAssistantBubble(
    text: String,
    candidateModel: String?
) {
    val transition = rememberInfiniteTransition(label = "streamCursor")
    val cursorAlpha by transition.animateFloat(
        initialValue = 0.15f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse),
        label = "cursorAlpha"
    )
    Column(
        modifier = Modifier
            .fillMaxWidth(0.92f)
            .clip(RoundedCornerShape(18.dp))
            .background(DeepGlassSurface)
            .border(1.dp, PlasmaViolet.copy(alpha = 0.7f), RoundedCornerShape(18.dp))
            .padding(14.dp)
            .testTag("chat_streaming_bubble")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "HUMERA • STREAMING",
                style = MaterialTheme.typography.labelSmall,
                color = PlasmaViolet
            )
            if (!candidateModel.isNullOrBlank()) {
                Text(
                    text = candidateModel,
                    style = MaterialTheme.typography.labelSmall,
                    color = SolarGold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = text + if (cursorAlpha > 0.5f) " ▍" else "",
            style = MaterialTheme.typography.bodyLarge,
            color = StarlightWhite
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
                .widthIn(max = 560.dp)
                .fillMaxWidth(if (isUser) 0.84f else 0.90f)
                .clip(
                    RoundedCornerShape(
                        topStart = 18.dp,
                        topEnd = 18.dp,
                        bottomStart = if (isUser) 18.dp else 6.dp,
                        bottomEnd = if (isUser) 6.dp else 18.dp
                    )
                )
                .background(
                    if (isUser) ElectricBlue.copy(alpha = 0.22f)
                    else AbyssalNavy
                )
                .border(
                    1.dp,
                    if (isUser) ElectricBlue.copy(alpha = 0.58f) else GlassBorderCyan.copy(alpha = 0.45f),
                    RoundedCornerShape(
                        topStart = 18.dp,
                        topEnd = 18.dp,
                        bottomStart = if (isUser) 18.dp else 6.dp,
                        bottomEnd = if (isUser) 6.dp else 18.dp
                    )
                )
                .padding(horizontal = 14.dp, vertical = 12.dp)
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
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = message.taskSummary,
                        style = MaterialTheme.typography.labelSmall,
                        color = HoloMint.copy(alpha = 0.9f)
                    )
                }
            }
        }
    }
}

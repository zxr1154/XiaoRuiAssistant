package io.github.mangi.eta.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.AgentModelPickerUiState
import io.github.mangi.eta.ui.model.AgentHomeAction
import io.github.mangi.eta.ui.model.ConversationHistoryLoadState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.eta.agent.roleplay.ConversationModePreference
import io.github.mangi.eta.ui.components.HomeModuleTabs
import io.github.mangi.eta.ui.components.LocalRoleplayChat
import io.github.mangi.eta.ui.model.AppModule
import io.github.mangi.eta.ui.screens.prompts.PromptTemplateBar

/** Assistant workspace: ordinary and direct-response styles, with a separate roleplay entry. */
@Composable
internal fun AgentHomeScreen(
    state: AgentChatHomeUiState,
    modelPickerState: AgentModelPickerUiState,
    conversationKey: String?,
    onAction: (AgentHomeAction) -> Unit,
    isLoadingConversation: Boolean = false,
    conversationLoadFailed: Boolean = false,
    historyLoadState: ConversationHistoryLoadState = ConversationHistoryLoadState.Idle,
    isDrawerOpen: Boolean = false,
    isBranching: Boolean = false,
    topInset: Dp = 0.dp,
    modifier: Modifier = Modifier,
    onManageTemplates: () -> Unit = {},
) {
    val context = LocalContext.current
    var selectedMode by remember(conversationKey) {
        mutableStateOf(ConversationModePreference.getMode(context, conversationKey).let {
            if (it == ConversationModePreference.ROLEPLAY) ConversationModePreference.NORMAL else it
        })
    }
    Column(modifier.fillMaxSize()) {
        HomeModuleTabs(AppModule.Assistant, onAssistant = {}, onRoleplay = { onAction(AgentHomeAction.OpenCharacters) })
        ConversationModeBar(
            selectedMode = selectedMode,
            enabled = state.isConversationLoaded && !state.isStreaming && !state.isCompacting,
            disabledReason = when {
                isLoadingConversation || !state.isConversationLoaded -> "正在加载会话，加载完成后可切换对话风格。"
                state.isCompacting -> "正在压缩上下文，结束后可切换对话风格。"
                state.isStreaming -> "正在生成回复，结束后可切换对话风格。"
                else -> null
            },
            onModeSelected = { mode ->
                selectedMode = mode
                ConversationModePreference.setMode(context, conversationKey, mode)
            },
        )
        if (selectedMode == ConversationModePreference.FREEDOM) {
            PromptTemplateBar(
                conversationId = conversationKey,
                enabled = state.isConversationLoaded && !state.isStreaming && !state.isCompacting,
                onManage = onManageTemplates,
                providerId = modelPickerState.selectedModel?.providerId,
                modelId = modelPickerState.selectedModel?.modelId?.trim(),
            )
        }
        CompositionLocalProvider(LocalRoleplayChat provides null) {
            ConversationChatContent(
                state = state,
                modelPickerState = modelPickerState,
                conversationKey = conversationKey,
                onAction = onAction,
                isLoadingConversation = isLoadingConversation,
                conversationLoadFailed = conversationLoadFailed,
                historyLoadState = historyLoadState,
                isDrawerOpen = isDrawerOpen,
                isBranching = isBranching,
                topInset = topInset,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/*
 *
 * ******************************************************************
 * *  *  * AssistantBridgeViewModel.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.ui

import androidx.lifecycle.ViewModel
import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import com.himyjan.kizzy.assistant.rpc.RpcCommandDispatcher
import com.himyjan.kizzy.domain.rpc.ConversationHistoryManager
import com.himyjan.kizzy.feature_home.feature_home.DiagnosticLogViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * Small Hilt ViewModel that exposes the shared model/streaming [bridge], validated RPC
 * [dispatcher], conversation history, and diagnostic log controller to Compose screens
 * without coupling them to Hilt graph construction details.
 */
@HiltViewModel
class AssistantBridgeViewModel @Inject constructor(
    val bridge: KizzyAssistantBridge,
    val dispatcher: RpcCommandDispatcher,
    val diagnosticLogViewModel: DiagnosticLogViewModel,
    val conversationHistoryManager: ConversationHistoryManager,
) : ViewModel()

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
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * Small Hilt ViewModel that exposes the shared model/streaming [bridge] and validated RPC
 * [dispatcher] to Compose screens without coupling them to Hilt graph construction details.
 */
@HiltViewModel
class AssistantBridgeViewModel @Inject constructor(
    val bridge: KizzyAssistantBridge,
    val dispatcher: RpcCommandDispatcher,
) : ViewModel()

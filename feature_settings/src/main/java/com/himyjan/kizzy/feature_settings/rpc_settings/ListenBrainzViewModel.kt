package com.himyjan.kizzy.feature_settings.rpc_settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.ListenBrainzAuthRepository
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.TokenValidationResult
import jakarta.inject.Inject

data class ListenBrainzAuthUiState(
    val tokenInput: String = "",
    val isValidating: Boolean = false,
    val verifiedUsername: String? = null,
    val errorMessage: String? = null,
)

@HiltViewModel
class ListenBrainzViewModel @Inject constructor(
    private val authRepository: ListenBrainzAuthRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ListenBrainzAuthUiState())
    val uiState: StateFlow<ListenBrainzAuthUiState> = _uiState.asStateFlow()

    fun onTokenChanged(value: String) {
        _uiState.update {
            it.copy(
                tokenInput = value,
                errorMessage = null,
            )
        }
    }

    fun submitAndValidateToken(onTokenSaved: (token: String, username: String) -> Unit) {
        val candidate = _uiState.value.tokenInput.trim()
        if (candidate.isEmpty() || _uiState.value.isValidating) return

        _uiState.update {
            it.copy(
                isValidating = true,
                errorMessage = null,
            )
        }

        viewModelScope.launch {
            when (val result = authRepository.validateToken(candidate)) {
                is TokenValidationResult.Valid -> {
                    onTokenSaved(candidate, result.username)
                    _uiState.update {
                        it.copy(
                            isValidating = false,
                            verifiedUsername = result.username,
                            errorMessage = null,
                        )
                    }
                }
                is TokenValidationResult.Invalid -> {
                    _uiState.update {
                        it.copy(
                            isValidating = false,
                            verifiedUsername = null,
                            errorMessage = result.reason,
                        )
                    }
                }
            }
        }
    }
}

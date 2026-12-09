package com.himyjan.kizzy.feature_settings.rpc_settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.ListenBrainzAuthRepository
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.TokenValidationResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** UI state for validating and saving a ListenBrainz user token. */
data class ListenBrainzAuthUiState(
    val tokenInput: String = "",
    val isValidating: Boolean = false,
    val verifiedUsername: String? = null,
    val errorMessage: String? = null,
)

/** ViewModel managing ListenBrainz token input and network validation. */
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
            try {
                when (val result = authRepository.validateToken(candidate)) {
                    is TokenValidationResult.Valid -> {
                        if (_uiState.value.tokenInput.trim() == candidate) {
                            onTokenSaved(candidate, result.username)
                        }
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isValidating = false,
                        verifiedUsername = null,
                        errorMessage = e.message ?: "Token validation failed",
                    )
                }
            }
        }
    }
}
package com.obdiitools.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.obdiitools.data.DiagnosticsBundleService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    private val bundleService: DiagnosticsBundleService,
) : ViewModel() {

    data class UiState(
        val building: Boolean = false,
        val shareIntent: Intent? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun shareDiagnostics() {
        if (_state.value.building) return
        _state.value = UiState(building = true)
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { bundleService.buildShareIntent() }
            _state.value = UiState(
                building = false,
                shareIntent = result.getOrNull(),
                error = result.exceptionOrNull()?.message,
            )
        }
    }

    fun consumeShareIntent() {
        _state.value = _state.value.copy(shareIntent = null)
    }
}

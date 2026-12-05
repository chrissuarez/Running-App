package com.example.runningapp.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.runningapp.snapshot.HistoryExportOutcome
import com.example.runningapp.snapshot.HistoryExporter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Drives the "Export full running history" row in Prefs (#568). One export at a time. */
class HistoryExportViewModel(private val exporter: HistoryExporter) : ViewModel() {
    private val _exporting = MutableStateFlow(false)
    val exporting = _exporting.asStateFlow()

    private val _outcome = MutableStateFlow<HistoryExportOutcome?>(null)
    val outcome = _outcome.asStateFlow()

    fun export() {
        if (_exporting.value) return
        _exporting.value = true
        _outcome.value = null
        viewModelScope.launch {
            try {
                _outcome.value = exporter.export()
            } finally {
                _exporting.value = false
            }
        }
    }

    fun resultShown() {
        _outcome.value = null
    }
}

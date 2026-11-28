package com.codetech.binaryoptionstradingsignalapp.presentation.viewmodel

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.CurrencyPair
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.PairStatus
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo.TradingRepository
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import java.time.ZoneId
import javax.inject.Inject

data class TradingUiState(
    val selectedPairs: Set<CurrencyPair> = emptySet(),
    val pairStatuses: Map<CurrencyPair, PairStatus> = emptyMap(),
    val currentSignal: TradingSignal? = null,
    val signalHistory: List<TradingSignal> = emptyList(),
    val isMonitoring: Boolean = false,
    val error: String? = null,
    val wins: Int = 0,
    val losses: Int = 0,
    val draws: Int = 0,
    val pendingResults: Int = 0,
    val minimumConfidence: Int? = 70,
    val bullxStatus: String = "Desconectado",
    val isBullxConnected: Boolean = false
)

@HiltViewModel
class TradingViewModel @Inject constructor(
    private val repository: TradingRepository,
    @ApplicationContext private val appContext: Context
) : ViewModel() {
    
    private val _uiState = MutableStateFlow(TradingUiState())
    val uiState: StateFlow<TradingUiState> = _uiState.asStateFlow()
    
    private val monitoringJobs = mutableMapOf<CurrencyPair, Job>()
    private val maxSignalHistory = 20
    private val statsPrefs = appContext.getSharedPreferences("simulated_signal_stats", Context.MODE_PRIVATE)
    private val settingsPrefs = appContext.getSharedPreferences("signal_settings", Context.MODE_PRIVATE)
    private val trackedSignals = mutableSetOf<String>()
    private val resultJobs = mutableMapOf<String, Job>()

    init {
        _uiState.update { it.copy(
            wins = statsPrefs.getInt("wins", 0),
            losses = statsPrefs.getInt("losses", 0),
            draws = statsPrefs.getInt("draws", 0),
            minimumConfidence = if (settingsPrefs.contains("minimum_confidence")) settingsPrefs.getInt("minimum_confidence", 70).takeIf { it >= 0 } else 70
        ) }
        repository.setMinimumConfidence(_uiState.value.minimumConfidence)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun trackSignalResult(signal: TradingSignal) {
        val key = "${signal.pair.name}-${signal.type}-${signal.entryTime}"
        if (!trackedSignals.add(key)) return
        _uiState.update { it.copy(pendingResults = it.pendingResults + 1) }
        val job = viewModelScope.launch {
            try {
                val entryMillis = signal.entryTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val expiryMillis = entryMillis + signal.expiryMinutes * 60_000L
                val wait = expiryMillis - System.currentTimeMillis()
                if (wait > 0) delay(wait)
                val closingPrice = repository.getCandles(signal.pair).lastOrNull()?.close ?: return@launch
                val result = when {
                    closingPrice == signal.price -> "draw"
                    signal.type == SignalType.BUY && closingPrice > signal.price -> "win"
                    signal.type == SignalType.SELL && closingPrice < signal.price -> "win"
                    else -> "loss"
                }
                when (result) {
                    "win" -> statsPrefs.edit().putInt("wins", _uiState.value.wins + 1).apply()
                    "loss" -> statsPrefs.edit().putInt("losses", _uiState.value.losses + 1).apply()
                    else -> statsPrefs.edit().putInt("draws", _uiState.value.draws + 1).apply()
                }
                _uiState.update { state -> when (result) {
                    "win" -> state.copy(wins = state.wins + 1)
                    "loss" -> state.copy(losses = state.losses + 1)
                    else -> state.copy(draws = state.draws + 1)
                } }
            } finally {
                _uiState.update { it.copy(pendingResults = (it.pendingResults - 1).coerceAtLeast(0)) }
                resultJobs.remove(key)
            }
        }
        resultJobs[key] = job
    }
    
    fun setMinimumConfidence(value: Int?) {
        val normalized = value?.coerceIn(0, 100)
        settingsPrefs.edit().putInt("minimum_confidence", normalized ?: -1).apply()
        repository.setMinimumConfidence(normalized)
        _uiState.update { it.copy(minimumConfidence = normalized) }
    }

    // Toggle pair selection
    fun togglePairSelection(pair: CurrencyPair) {
        if (_uiState.value.isBullxConnected) {
            disconnectBullx()
            _uiState.update { it.copy(error = "Lista de ativos alterada. Conecte novamente à Bullx para atualizar as assinaturas.") }
        }
        val currentPairs = _uiState.value.selectedPairs.toMutableSet()
        
        if (currentPairs.contains(pair)) {
            currentPairs.remove(pair)
            stopMonitoringPair(pair)
        } else {
            currentPairs.add(pair)
        }
        
        _uiState.update { it.copy(selectedPairs = currentPairs) }
    }
    
    fun connectBullx(email: String, password: String) {
        val pairs = _uiState.value.selectedPairs
        if (pairs.isEmpty()) {
            _uiState.update { it.copy(error = "Selecione pelo menos um ativo OTC.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(bullxStatus = "Conectando à Bullx...", error = null) }
            runCatching { withContext(Dispatchers.IO) { repository.connectBullx(email.trim(), password, pairs) } }
                .onSuccess {
                    _uiState.update { it.copy(isBullxConnected = true, bullxStatus = "Conectado à Bullx") }
                }
                .onFailure { error ->
                    _uiState.update { it.copy(isBullxConnected = false, bullxStatus = "Falha na conexão", error = error.message ?: "Não foi possível conectar à Bullx.") }
                }
        }
    }

    fun disconnectBullx() {
        stopMonitoring()
        repository.disconnectBullx()
        _uiState.update { it.copy(isBullxConnected = false, bullxStatus = "Desconectado") }
    }

    // Start monitoring all selected pairs
    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun startMonitoring() {
        val pairs = _uiState.value.selectedPairs
        
        if (pairs.isEmpty()) {
            _uiState.update { it.copy(error = "Selecione pelo menos um ativo OTC.") }
            return
        }
        if (!_uiState.value.isBullxConnected) {
            _uiState.update { it.copy(error = "Conecte à Bullx e aguarde a chegada dos candles antes de iniciar.") }
            return
        }

        _uiState.update { it.copy(isMonitoring = true, error = null) }
        
        pairs.forEach { pair ->
            startMonitoringPair(pair)
        }
    }
    
    // Stop monitoring all pairs
    fun stopMonitoring() {
        monitoringJobs.values.forEach { it.cancel() }
        monitoringJobs.clear()
        _uiState.update { it.copy(isMonitoring = false) }
    }
    
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun startMonitoringPair(pair: CurrencyPair) {
        if (monitoringJobs.containsKey(pair)) return
        
        repository.initializePair(pair)
        
        val job = viewModelScope.launch {
            repository.monitorPair(pair)
                .catch { e ->
                    _uiState.update { it.copy(error = "Error monitoring $pair: ${e.message}") }
                }
                .collect { signal ->
                    handleNewSignal(signal)
                }
        }
        
        monitoringJobs[pair] = job
        updatePairStatus(pair, true)
    }
    
    private fun stopMonitoringPair(pair: CurrencyPair) {
        monitoringJobs[pair]?.cancel()
        monitoringJobs.remove(pair)
        updatePairStatus(pair, false)
    }
    
    private fun updatePairStatus(pair: CurrencyPair, isMonitoring: Boolean) {
        val candles = repository.getCandles(pair)
        val indicators = repository.getLatestIndicators(pair)
        
        val status = PairStatus(
            pair = pair,
            isMonitoring = isMonitoring,
            lastCandle = candles.lastOrNull(),
            lastIndicators = indicators
        )
        
        _uiState.update {
            it.copy(
                pairStatuses = it.pairStatuses + (pair to status)
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun handleNewSignal(signal: TradingSignal) {
        _uiState.update {
            val newStatuses = it.pairStatuses.toMutableMap()
            val old = newStatuses[signal.pair] ?: PairStatus(signal.pair)
            newStatuses[signal.pair] = old.copy(
                lastCandle = repository.getCandles(signal.pair).lastOrNull(),
                lastIndicators = repository.getLatestIndicators(signal.pair),
                lastSignal = signal
            )
            it.copy(
                pairStatuses = newStatuses,
                currentSignal = signal.takeIf { it.type != SignalType.NONE && it.isValid() }
            )
        }
        addToHistory(signal)
        if (signal.type != SignalType.NONE && signal.isValid()) trackSignalResult(signal)
    }
    
    private fun addToHistory(signal: TradingSignal) {
        _uiState.update {
            val history = (listOf(signal) + it.signalHistory).take(maxSignalHistory)
            it.copy(signalHistory = history)
        }
    }
    
    // Dismiss current signal
    fun dismissSignal() {
        _uiState.update { it.copy(currentSignal = null) }
    }
    
    // Clear error
    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }
    
    // Clear history
    fun clearHistory() {
        _uiState.update { it.copy(signalHistory = emptyList()) }
        repository.clearHistory()
    }
    
    override fun onCleared() {
        super.onCleared()
        stopMonitoring()
    }
}
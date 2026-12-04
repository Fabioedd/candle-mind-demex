package com.codetech.binaryoptionstradingsignalapp.presentation.viewmodel

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.CurrencyPair
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.PairStatus
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.BacktestRankingItem
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo.TradingRepository
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxDiagnostics
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxReadOnlyClient
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.AppSettingsStore
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.TelegramNotifier
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.MonitoringForegroundService
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaStrategyEngine
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.TradingTimeframe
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
import kotlinx.coroutines.ensureActive
import java.time.ZoneId
import java.util.Locale
import javax.inject.Inject

data class TradingUiState(
    val openPairs: List<CurrencyPair> = emptyList(),
    val closedPairs: List<CurrencyPair> = emptyList(),
    val pairStatuses: Map<CurrencyPair, PairStatus> = emptyMap(),
    val currentSignal: TradingSignal? = null,
    val previousSignal: TradingSignal? = null,
    val activeSignals: List<TradingSignal> = emptyList(),
    val signalHistory: List<TradingSignal> = emptyList(),
    val isMonitoring: Boolean = false,
    val error: String? = null,
    val wins: Int = 0,
    val losses: Int = 0,
    val pendingResults: Int = 0,
    val completedBacktests: Int = 0,
    val startedBacktests: Int = 0,
    val preSignalAssetsAnalyzed: Int = 0,
    val preSignalsFound: Int = 0,
    val backtestRanking: List<BacktestRankingItem> = emptyList(),
    val historicalCollectionProgress: Int = 0,
    val historicalAssetsCollected: Int = 0,
    val historicalAssetsTotal: Int = 0,
    val historicalCollectionReady: Boolean = false,
    val historicalCollectionStatus: String = "Aguardando conexão com a BullX",
    val historicalExportText: String = "",
    val bullxStatus: String = "Desconectado",
    val isBullxConnected: Boolean = false,
    val isConnecting: Boolean = false,
    val selectedTimeframe: TradingTimeframe = TradingTimeframe.M5,
    val primaryScript: String = "",
    val primaryScriptEnabled: Boolean = false,
    val secondaryScript: String = "",
    val secondaryScriptEnabled: Boolean = false,
    val telegramToken: String = "",
    val telegramChatId: String = "",
    val telegramStatus: String = "Telegram ainda não configurado"
)

@HiltViewModel
class TradingViewModel @Inject constructor(
    private val repository: TradingRepository,
    @ApplicationContext private val appContext: Context,
    private val settingsStore: AppSettingsStore,
    private val telegramNotifier: TelegramNotifier
) : ViewModel() {
    
    private val _uiState = MutableStateFlow(TradingUiState())
    val uiState: StateFlow<TradingUiState> = _uiState.asStateFlow()
    
    private var monitoringJob: Job? = null
    private var catalogSyncJob: Job? = null
    private var reconnectJob: Job? = null
    private var connectionJob: Job? = null
    private var historicalCollectionJob: Job? = null
    // Mantém a intenção de análise ativa durante quedas temporárias da conexão.
    @Volatile private var resumeMonitoringAfterReconnect: Boolean = false
    @Volatile private var savedBullxEmail: String? = null
    @Volatile private var savedBullxPassword: String? = null
    private val maxSignalHistory = 20
    private val statsPrefs = appContext.getSharedPreferences("simulated_signal_stats", Context.MODE_PRIVATE)
    private val trackedSignals = mutableSetOf<String>()
    private val resultJobs = mutableMapOf<String, Job>()
    // Results from signals created before a manual reconnect must not affect the new scoreboard.
    private var scoreboardSessionId: Long = 0L

    init {
        val primary = settingsStore.loadPrimaryScript()
        val primaryEnabled = settingsStore.isPrimaryEnabled()
        val selectedTimeframe = TradingTimeframe.M5
        settingsStore.saveTimeframe(TradingTimeframe.M5)
        repository.configureTimeframe(selectedTimeframe)
        repository.configureStrategies(primary, primaryEnabled, "", false)
        viewModelScope.launch {
            repository.completedBacktests.collect { count ->
                _uiState.update { it.copy(completedBacktests = count) }
            }
        }
        viewModelScope.launch {
            repository.startedBacktests.collect { count ->
                _uiState.update { it.copy(startedBacktests = count) }
            }
        }
        viewModelScope.launch {
            repository.preSignalAssetsAnalyzed.collect { count ->
                _uiState.update { it.copy(preSignalAssetsAnalyzed = count) }
            }
        }
        viewModelScope.launch {
            repository.preSignalsFound.collect { count ->
                _uiState.update { it.copy(preSignalsFound = count) }
            }
        }
        viewModelScope.launch {
            repository.backtestRanking.collect { ranking ->
                _uiState.update { it.copy(backtestRanking = ranking) }
            }
        }
        _uiState.update { it.copy(
            primaryScript = primary,
            primaryScriptEnabled = primaryEnabled,
            secondaryScript = "",
            secondaryScriptEnabled = false,
            selectedTimeframe = selectedTimeframe,
            telegramToken = settingsStore.telegramToken(),
            telegramChatId = settingsStore.telegramChatId(),
            wins = statsPrefs.getInt("wins", 0),
            losses = statsPrefs.getInt("losses", 0),
        ) }
    }

    fun updatePrimaryScript(value: String) { _uiState.update { it.copy(primaryScript = value) } }
    fun updatePrimaryEnabled(value: Boolean) { _uiState.update { it.copy(primaryScriptEnabled = value) } }
    fun updateSecondaryScript(value: String) { _uiState.update { it.copy(secondaryScript = value) } }
    fun updateSecondaryEnabled(value: Boolean) { _uiState.update { it.copy(secondaryScriptEnabled = value) } }
    fun updateTimeframe(value: TradingTimeframe) {
        settingsStore.saveTimeframe(TradingTimeframe.M5)
        repository.configureTimeframe(TradingTimeframe.M5)
        _uiState.update { it.copy(selectedTimeframe = TradingTimeframe.M5) }
    }
    fun updateTelegramToken(value: String) { _uiState.update { it.copy(telegramToken = value) } }
    fun updateTelegramChatId(value: String) { _uiState.update { it.copy(telegramChatId = value) } }

    fun saveSettings() {
        val state = _uiState.value
        if (state.primaryScriptEnabled && state.primaryScript.isBlank()) {
            _uiState.update { it.copy(error = "O script está ativo, mas o código Lua está vazio.") }
            return
        }
        settingsStore.saveScripts(state.primaryScript, state.primaryScriptEnabled, "", false)
        settingsStore.saveTelegram(state.telegramToken, state.telegramChatId)
        repository.configureStrategies(state.primaryScript, state.primaryScriptEnabled, "", false)
        _uiState.update {
            it.copy(
                telegramStatus = if (state.telegramToken.isBlank() || state.telegramChatId.isBlank())
                    "Telegram não configurado" else "Configurações salvas; token protegido neste aparelho",
                error = null
            )
        }
    }

    fun testTelegram() {
        val state = _uiState.value
        settingsStore.saveTelegram(state.telegramToken, state.telegramChatId)
        viewModelScope.launch {
            _uiState.update { it.copy(telegramStatus = "Testando envio...") }
            val result = telegramNotifier.send(
                state.telegramToken, state.telegramChatId,
                "DEMEX conectado ao Telegram. Sinais e resultados M5 serão enviados aqui."
            )
            _uiState.update {
                it.copy(telegramStatus = result.fold(
                    { "Telegram conectado e mensagem de teste enviada." },
                    { error -> "Falha no Telegram: " + (error.message ?: "erro desconhecido") }
                ))
            }
        }
    }

    private fun telegramHtml(value: String): String =
        value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun sendTelegramSignal(signal: TradingSignal) {
        val state = _uiState.value
        if (state.telegramToken.isBlank() || state.telegramChatId.isBlank()) return
        val direction = if (signal.type == SignalType.BUY) "🟢 <b>COMPRA</b>" else "🔴 <b>VENDA</b>"
        val formatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
        val nowMillis = System.currentTimeMillis()
        val entryMillis = signal.entryTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val secondsToEntry = ((entryMillis - nowMillis + 999L) / 1000L).coerceAtLeast(0L)
        val entryCountdown = String.format(java.util.Locale.US, "%02d:%02d", secondsToEntry / 60L, secondsToEntry % 60L)
        val expiry = signal.entryTime.plusMinutes(5).format(formatter)
        val accuracy = signal.backtestAccuracy?.let { String.format(java.util.Locale.US, "%.1f%%", it) } ?: "—"
        val message = "<b>DEMEX • SINAL M5</b>\n\n" + direction +
            "\n<b>Ativo:</b> " + telegramHtml(signal.pair.displayName) +
            "\n<b>Assertividade:</b> " + accuracy +
            "\n<b>Operações no backtest:</b> " + signal.backtestTrades +
            "\n🟢 <b>Vitórias:</b> " + signal.backtestWins +
            "\n🔴 <b>Derrotas:</b> " + signal.backtestLosses +
            "\n\n<b>Entrada em:</b> " + entryCountdown +
            "\n<b>Horário da entrada:</b> " + signal.entryTime.format(formatter) +
            "\n<b>Expiração M5:</b> 05:00" +
            "\n<b>Encerramento previsto:</b> " + expiry
        viewModelScope.launch {
            telegramNotifier.send(state.telegramToken, state.telegramChatId, message).onFailure { error ->
                _uiState.update { current -> current.copy(telegramStatus = "Falha ao enviar sinal: " + (error.message ?: "erro")) }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun trackSignalResult(signal: TradingSignal) {
        val key = "${signal.pair.name}-${signal.type}-${signal.entryTime}"
        if (!trackedSignals.add(key)) return
        val signalSessionId = scoreboardSessionId
        _uiState.update { it.copy(pendingResults = it.pendingResults + 1) }

        val job = viewModelScope.launch {
            try {
                val entryMillis = signal.entryTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val periodMillis = signal.expiryMinutes * 60_000L
                val expiryMillis = entryMillis + periodMillis

                // Wait for the full digital expiry window to close.
                while (System.currentTimeMillis() < expiryMillis) {
                    delay((expiryMillis - System.currentTimeMillis()).coerceAtLeast(1L).coerceAtMost(2_000L))
                }
                // A interface só manda o sinal para o histórico quando sua expiração termina.
                archiveExpiredSignal(signal)

                // Accept candles from the selected timeframe or smaller feed updates
                // that compose the same expiry interval. This avoids losing results on timestamp
                // precision differences between Bullx candle feeds.
                fun expiryCandles() = repository.getCandles(signal.pair)
                    .filter { it.timestamp >= entryMillis && it.timestamp < expiryMillis }
                    .sortedBy { it.timestamp }

                var candles = expiryCandles()
                val resultDeadline = expiryMillis + 90_000L
                while (candles.isEmpty() && System.currentTimeMillis() <= resultDeadline) {
                    delay(2_000L)
                    candles = expiryCandles()
                }

                if (candles.isEmpty()) {
                    BullxDiagnostics.log(
                        "RESULTADO NÃO APURADO: não chegaram candles do período de entrada/expiração para ${signal.pair.displayName}, entrada=${signal.entryTime}."
                    )
                    _uiState.update {
                        it.copy(error = "Não foi possível confirmar o resultado de ${signal.pair.displayName}: a Bullx não enviou os candles do vencimento.")
                    }
                    return@launch
                }

                val entryPrice = candles.first().open
                val expiryPrice = candles.last().close
                // Digital outcome: only a profitable direction is WIN; an unchanged
                // expiry quote is not a winning trade and is counted as LOSS.
                val isWin = when (signal.type) {
                    SignalType.BUY -> expiryPrice > entryPrice
                    SignalType.SELL -> expiryPrice < entryPrice
                    SignalType.NONE -> false
                }

                if (signalSessionId == scoreboardSessionId) {
                    if (isWin) {
                        val total = statsPrefs.getInt("wins", 0) + 1
                        statsPrefs.edit().putInt("wins", total).apply()
                        _uiState.update { it.copy(wins = total) }
                    } else {
                        val total = statsPrefs.getInt("losses", 0) + 1
                        statsPrefs.edit().putInt("losses", total).apply()
                        _uiState.update { it.copy(losses = total) }
                    }
                }
                repository.completePendingSignal(signal)
                val currentWins = statsPrefs.getInt("wins", 0)
                val currentLosses = statsPrefs.getInt("losses", 0)
                val settled = currentWins + currentLosses
                val accuracy = if (settled > 0) currentWins * 100.0 / settled else 0.0
                val resultText = if (isWin) "🟢 <b>VITÓRIA</b>" else "🔴 <b>DERROTA</b>"
                val direction = if (signal.type == SignalType.BUY) "COMPRA" else "VENDA"
                val resultMessage = resultText + "\n\n<b>📊 DEMEX • RESULTADO " + signal.timeframe.label + "</b>" +
                    "\n<b>Ativo:</b> " + telegramHtml(signal.pair.displayName) +
                    "\n<b>Direção:</b> " + direction +
                    "\n<b>Expiração:</b> " + signal.expiryMinutes + " minutos" +
                    "\n<b>Preço de entrada:</b> " + entryPrice + "\n<b>Preço final:</b> " + expiryPrice +
                    "\n\n<b>PLACAR GERAL</b>\nVitórias: " + currentWins + " | Derrotas: " + currentLosses +
                    "\n<b>Assertividade:</b> " + String.format(java.util.Locale.US, "%.1f", accuracy) + "%"
                val telegram = _uiState.value
                if (telegram.telegramToken.isNotBlank() && telegram.telegramChatId.isNotBlank()) {
                    telegramNotifier.send(telegram.telegramToken, telegram.telegramChatId, resultMessage)
                }
                BullxDiagnostics.log(
                    "RESULTADO DIGITAL ${signal.timeframe.label}: " + signal.pair.displayName + " " + signal.type +
                        "; entrada=" + entryPrice + "; vencimento=" + expiryPrice + "; resultado=" + resultText + "."
                )
            } finally {
                _uiState.update { it.copy(pendingResults = (it.pendingResults - 1).coerceAtLeast(0)) }
                resultJobs.remove(key)
            }
        }
        resultJobs[key] = job
    }

    fun loadRememberedBullxCredentials(): Pair<String, String>? =
        if (settingsStore.hasSavedBullxCredentials()) {
            settingsStore.loadBullxEmail() to settingsStore.loadBullxPassword()
        } else null

    fun clearRememberedBullxCredentials() = settingsStore.clearBullxCredentials()

    fun connectBullx(
        email: String,
        password: String,
        rememberCredentials: Boolean = false,
        requestedTimeframe: TradingTimeframe = TradingTimeframe.M5
    ) {
        val timeframe = TradingTimeframe.M5
        if (rememberCredentials) settingsStore.saveBullxCredentials(email, password)
        else settingsStore.clearBullxCredentials()
        savedBullxEmail = email.trim()
        savedBullxPassword = password
        settingsStore.saveTimeframe(timeframe)
        repository.configureTimeframe(timeframe)
        reconnectJob?.cancel()
        reconnectJob = null
        connectionJob?.cancel()
        connectionJob = viewModelScope.launch {
            var retryDelay = 5_000L
            _uiState.update { it.copy(
                selectedTimeframe = timeframe,
                isConnecting = true,
                bullxStatus = "Conectando à BullX...",
                error = null,
                isBullxConnected = false
            ) }
            while (true) {
                try {
                    withContext(Dispatchers.IO) {
                        repository.connectBullx(email.trim(), password, timeframe)
                    }
                    _uiState.update { it.copy(
                        isBullxConnected = true,
                        isConnecting = false,
                        bullxStatus = "BullX conectada • análise ${timeframe.label} ativa",
                        openPairs = repository.getOpenPairs(),
                        closedPairs = repository.getClosedPairs(),
                        error = null
                    ) }
                    BullxDiagnostics.log("BullX conectada; iniciando coleta histórica OTC em paralelo à análise existente.")
                    startHistoricalCollection()
                    BullxDiagnostics.log("BullX conectada; iniciando a análise ${timeframe.label} automaticamente.")
                    startAutomaticReconnect(email.trim(), password, timeframe)
                    startMonitoring(resetSession = true)
                    return@launch
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    BullxDiagnostics.log("Conexão inicial falhou; nova tentativa em ${retryDelay / 1000}s: ${error.message ?: error.javaClass.simpleName}")
                    _uiState.update { it.copy(
                        isBullxConnected = false,
                        isConnecting = true,
                        bullxStatus = "Sem conexão • tentando novamente em ${retryDelay / 1000}s",
                        error = "Não foi possível conectar. O DEMEX continuará tentando automaticamente."
                    ) }
                    delay(retryDelay)
                    retryDelay = (retryDelay * 2).coerceAtMost(60_000L)
                }
            }
        }
    }

    private fun startAutomaticReconnect(email: String, password: String, timeframe: TradingTimeframe) {
        reconnectJob?.cancel()
        reconnectJob = viewModelScope.launch {
            var retryDelay = 5_000L
            while (true) {
                delay(2_000L)
                if (repository.getBullxStatus() == BullxReadOnlyClient.Status.CONNECTED &&
                    _uiState.value.isBullxConnected) {
                    retryDelay = 5_000L
                    continue
                }
                _uiState.update { it.copy(
                    isBullxConnected = false,
                    isConnecting = true,
                    bullxStatus = "Conexão perdida • reconectando...",
                    error = null
                ) }
                try {
                    BullxDiagnostics.log("Reconexão automática BullX iniciada; tentativa em andamento.")
                    withContext(Dispatchers.IO) { repository.connectBullx(email, password, timeframe) }
                    _uiState.update { it.copy(
                        isBullxConnected = true,
                        isConnecting = false,
                        bullxStatus = "BullX reconectada • análise ${timeframe.label} retomada",
                        openPairs = repository.getOpenPairs(),
                        closedPairs = repository.getClosedPairs(),
                        error = null
                    ) }
                    BullxDiagnostics.log("BullX reconectada; histórico e sinais da sessão preservados.")
                    startHistoricalCollection()
                    if (resumeMonitoringAfterReconnect && monitoringJob?.isActive != true) {
                        BullxDiagnostics.log("Retomando análise automaticamente após a reconexão BullX.")
                        startMonitoring(resetSession = false)
                    }
                    retryDelay = 5_000L
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    BullxDiagnostics.log("Reconexão BullX falhou; próxima tentativa em ${retryDelay / 1000}s: ${error.message ?: error.javaClass.simpleName}")
                    _uiState.update { it.copy(
                        isBullxConnected = false,
                        isConnecting = true,
                        bullxStatus = "Sem conexão • nova tentativa em ${retryDelay / 1000}s",
                        error = null
                    ) }
                    delay(retryDelay)
                    retryDelay = (retryDelay * 2).coerceAtMost(60_000L)
                }
            }
        }
    }

    /**
     * Coleta independente da estratégia: captura somente candles M5 já fechados.
     * A vela em formação é excluída pelo início do bucket M5 atual.
     */
    private fun startHistoricalCollection() {
        if (_uiState.value.historicalCollectionReady) return
        if (historicalCollectionJob?.isActive == true) return

        // Snapshot the catalog quickly; all repeated history reads happen on IO,
        // never on the Compose/main thread.
        val otcPairs = repository.getOpenPairs()
            .filter { pair ->
                pair.name.contains("OTC", ignoreCase = true) ||
                    pair.displayName.contains("OTC", ignoreCase = true)
            }
            .distinctBy { it.name }

        if (otcPairs.isEmpty()) {
            _uiState.update {
                it.copy(
                    historicalCollectionProgress = 0,
                    historicalAssetsCollected = 0,
                    historicalAssetsTotal = 0,
                    historicalCollectionReady = false,
                    historicalCollectionStatus = "Nenhum ativo OTC disponível no catálogo atual.",
                    historicalExportText = ""
                )
            }
            BullxDiagnostics.log("COLETA HISTÓRICA: nenhum ativo OTC disponível para leitura.")
            return
        }

        historicalCollectionJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val collected = linkedMapOf<String, List<Candle>>()
                    val startedAt = System.currentTimeMillis()
                    val maxWaitMs = 180_000L

                    _uiState.update {
                        it.copy(
                            historicalCollectionProgress = 0,
                            historicalAssetsCollected = 0,
                            historicalAssetsTotal = otcPairs.size,
                            historicalCollectionReady = false,
                            historicalCollectionStatus = "Lendo 210 velas M5 fechadas de ${otcPairs.size} ativos OTC...",
                            historicalExportText = ""
                        )
                    }
                    BullxDiagnostics.log("COLETA HISTÓRICA INICIADA: ${otcPairs.size} ativos OTC; 210 candles M5 fechados por ativo; leitura em segundo plano; vela atual excluída.")

                    var lastWaitingLogAt = 0L
                    while (collected.size < otcPairs.size &&
                        System.currentTimeMillis() - startedAt < maxWaitMs
                    ) {
                        ensureActive()
                        val now = System.currentTimeMillis()
                        val currentM5BucketStart = (now / 300_000L) * 300_000L

                        otcPairs.forEach { pair ->
                            ensureActive()
                            if (collected.containsKey(pair.name)) return@forEach

                            val closedCandles = repository.getCandles(pair)
                                .asSequence()
                                .filter { candle -> candle.timestamp < currentM5BucketStart }
                                .distinctBy { candle -> candle.timestamp }
                                .sortedBy { candle -> candle.timestamp }
                                .toList()
                                .takeLast(210)

                            if (closedCandles.size == 210) {
                                collected[pair.name] = closedCandles
                                BullxDiagnostics.log("COLETA HISTÓRICA: ${pair.displayName} concluído; 210/210 velas fechadas.")
                            }
                        }

                        val completed = collected.size
                        val progress = (completed * 100 / otcPairs.size).coerceIn(0, 99)
                        _uiState.update {
                            it.copy(
                                historicalCollectionProgress = progress,
                                historicalAssetsCollected = completed,
                                historicalAssetsTotal = otcPairs.size,
                                historicalCollectionReady = false,
                                historicalCollectionStatus = "Coletando: $completed/${otcPairs.size} ativos com 210 velas completas."
                            )
                        }

                        if (completed < otcPairs.size) {
                            if (now - lastWaitingLogAt >= 10_000L) {
                                BullxDiagnostics.log("COLETA HISTÓRICA AGUARDANDO: ${otcPairs.size - completed} ativo(s) ainda sem 210 candles fechados.")
                                lastWaitingLogAt = now
                            }
                            delay(1_000L)
                        }
                    }

                    if (collected.size != otcPairs.size) {
                        val missing = otcPairs.filterNot { collected.containsKey(it.name) }
                            .joinToString(", ") { it.displayName }
                        _uiState.update {
                            it.copy(
                                historicalCollectionReady = false,
                                historicalCollectionStatus = "Leitura parcial: ${collected.size}/${otcPairs.size} ativos completos. Faltam: $missing. Reconecte para tentar novamente."
                            )
                        }
                        BullxDiagnostics.log("COLETA HISTÓRICA PARCIAL: ${collected.size}/${otcPairs.size}; tempo limite de 180s atingido; não habilitando cópia incompleta.")
                        return@withContext
                    }

                    val export = buildHistoricalCsv(collected)
                    _uiState.update {
                        it.copy(
                            historicalCollectionProgress = 100,
                            historicalAssetsCollected = otcPairs.size,
                            historicalAssetsTotal = otcPairs.size,
                            historicalCollectionReady = true,
                            historicalCollectionStatus = "Concluído: ${otcPairs.size} ativos • 210 velas fechadas por ativo.",
                            historicalExportText = export
                        )
                    }
                    BullxDiagnostics.log("COLETA HISTÓRICA CONCLUÍDA: 100%; ${otcPairs.size} ativos OTC; ${otcPairs.size * 210} candles fechados; vela atual excluída. Botão COPIAR HISTÓRICO liberado.")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                BullxDiagnostics.log("ERRO NA COLETA HISTÓRICA (sem interromper a conexão): ${error.message ?: error.javaClass.simpleName}")
                _uiState.update {
                    it.copy(
                        historicalCollectionReady = false,
                        historicalCollectionStatus = "Falha na leitura histórica: ${error.message ?: error.javaClass.simpleName}. A conexão e a análise continuam."
                    )
                }
            }
        }
    }

    private fun buildHistoricalCsv(data: Map<String, List<Candle>>): String {
        val output = StringBuilder()
        output.append("# DEMEX HISTORICO OTC,M5,210 candles fechados por ativo,vela atual excluida\n")
        output.append("asset,timestamp_epoch_ms,open,high,low,close,body,upper_wick,lower_wick,range,direction,volume\n")
        data.toSortedMap().forEach { (asset, candles) ->
            candles.forEach { candle ->
                val direction = when {
                    candle.close > candle.open -> "BULLISH"
                    candle.close < candle.open -> "BEARISH"
                    else -> "DOJI"
                }
                output.append(asset).append(',')
                    .append(candle.timestamp).append(',')
                    .append(String.format(Locale.US, "%.10f", candle.open)).append(',')
                    .append(String.format(Locale.US, "%.10f", candle.high)).append(',')
                    .append(String.format(Locale.US, "%.10f", candle.low)).append(',')
                    .append(String.format(Locale.US, "%.10f", candle.close)).append(',')
                    .append(String.format(Locale.US, "%.10f", candle.body)).append(',')
                    .append(String.format(Locale.US, "%.10f", candle.upperWick)).append(',')
                    .append(String.format(Locale.US, "%.10f", candle.lowerWick)).append(',')
                    .append(String.format(Locale.US, "%.10f", candle.totalRange)).append(',')
                    .append(direction).append(',')
                    .append(if (candle.volume > 0.0) String.format(Locale.US, "%.4f", candle.volume) else "")
                    .append('\n')
            }
        }
        return output.toString()
    }

    fun disconnectBullx() {
        historicalCollectionJob?.cancel()
        historicalCollectionJob = null
        connectionJob?.cancel()
        connectionJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        savedBullxEmail = null
        savedBullxPassword = null
        resumeMonitoringAfterReconnect = false
        stopMonitoring()
        repository.disconnectBullx()
        _uiState.update { it.copy(historicalCollectionProgress = 0, historicalAssetsCollected = 0, historicalAssetsTotal = 0, historicalCollectionReady = false, historicalCollectionStatus = "Aguardando conexão com a BullX", historicalExportText = "") }
        _uiState.update { it.copy(isBullxConnected = false, isConnecting = false, isMonitoring = false, openPairs = emptyList(), closedPairs = emptyList(), pairStatuses = emptyMap(), bullxStatus = "Desconectado") }
    }

    // Start monitoring in a guarded ViewModel coroutine.
    @RequiresApi(Build.VERSION_CODES.O)
    fun startMonitoring(resetSession: Boolean = false) {
        resumeMonitoringAfterReconnect = true
        if (resetSession) resetAnalysisSession()
        monitoringJob?.cancel()
        monitoringJob = viewModelScope.launch {
            try {
                if (!_uiState.value.isBullxConnected) {
                    _uiState.update {
                        it.copy(
                            isMonitoring = false,
                            error = "Conecte à Bullx antes de iniciar a análise."
                        )
                    }
                    return@launch
                }

                // Keep the process in foreground while the user-requested monitor runs.
                MonitoringForegroundService.start(appContext, _uiState.value.selectedTimeframe)

                // Não bloquear a tela se o catálogo ainda não chegou ou se,
                // neste instante, não houver ativos abertos. O repositório
                // atualiza o conjunto dinamicamente e ignora ativos sem feed ${_uiState.value.selectedTimeframe.label}.
                val pairs = repository.getOpenPairs()
                _uiState.update {
                    it.copy(
                        openPairs = pairs,
                        closedPairs = repository.getClosedPairs(),
                        isMonitoring = true,
                        error = null
                    )
                }
                pairs.forEach { pair ->
                    repository.initializePair(pair)
                    updatePairStatus(pair, true)
                }
                BullxDiagnostics.log("Monitoramento ${_uiState.value.selectedTimeframe.label} iniciado; ${pairs.size} ativo(s) Digital(is) aberto(s) no primeiro ciclo. A varredura do catálogo Digital continuará em segundo plano.")

                // Keep the screen's open/closed lists synchronized with each
                // Digital catalog refresh, and initialize newly-opened assets.
                catalogSyncJob?.cancel()
                catalogSyncJob = viewModelScope.launch {
                    val initialized = mutableSetOf<CurrencyPair>()
                    while (true) {
                        val currentOpen = repository.getOpenPairs()
                        val currentClosed = repository.getClosedPairs()
                        currentOpen.filter { initialized.add(it) }.forEach { pair ->
                            repository.initializePair(pair)
                            BullxDiagnostics.log("Ativo disponível e adicionado à análise ${_uiState.value.selectedTimeframe.label}: ${pair.displayName}.")
                        }
                        // Atualiza os valores do painel Lua durante o monitoramento.
                        currentOpen.forEach { pair -> updatePairStatus(pair, true) }
                        _uiState.update { state ->
                            val statuses = state.pairStatuses.toMutableMap()
                            currentClosed.forEach { pair ->
                                statuses[pair]?.let { statuses[pair] = it.copy(isMonitoring = false) }
                            }
                            state.copy(
                                openPairs = currentOpen,
                                closedPairs = currentClosed,
                                pairStatuses = statuses
                            )
                        }
                        delay(3_000L)
                    }
                }

                repository.monitorOpenPairs()
                    .catch { error ->
                        BullxDiagnostics.log(
                            "ERRO tratado no monitoramento: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}."
                        )
                        MonitoringForegroundService.stop(appContext)
                        _uiState.update {
                            it.copy(
                                isMonitoring = false,
                                error = "A análise foi pausada: ${error.message ?: "falha no feed Bullx"}"
                            )
                        }
                    }
                    .collect { signal -> handleNewSignal(signal) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                BullxDiagnostics.log(
                    "ERRO ao iniciar monitoramento: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}."
                )
                MonitoringForegroundService.stop(appContext)
                _uiState.update {
                    it.copy(
                        isMonitoring = false,
                        error = "Não foi possível iniciar a análise: ${error.message ?: "erro inesperado"}"
                    )
                }
            }
        }
    }

    private fun resetAnalysisSession() {
        // Reset only the scoreboard. Live signal cards and their expiry jobs survive reconnects.
        scoreboardSessionId += 1L
        statsPrefs.edit().putInt("wins", 0).putInt("losses", 0).apply()
        _uiState.update { it.copy(
            wins = 0,
            losses = 0,
            pairStatuses = emptyMap(),
            error = null
        ) }
        BullxDiagnostics.log("NOVA SESSÃO: placar zerado; sinais ativos continuam até a própria expiração.")
    }

    // Stop monitoring all pairs
    fun stopMonitoring() {
        MonitoringForegroundService.stop(appContext)
        resumeMonitoringAfterReconnect = false
        monitoringJob?.cancel()
        monitoringJob = null
        catalogSyncJob?.cancel()
        catalogSyncJob = null
        _uiState.update { state ->
            state.copy(
                isMonitoring = false,
                pairStatuses = state.pairStatuses.mapValues { (_, status) -> status.copy(isMonitoring = false) }
            )
        }
    }
    
    private fun updatePairStatus(pair: CurrencyPair, isMonitoring: Boolean) {
        val candles = repository.getCandles(pair)
        val panel = repository.getLatestStrategyPanel(pair)
        _uiState.update { state ->
            val existing = state.pairStatuses[pair] ?: PairStatus(pair)
            val status = existing.copy(
                isMonitoring = isMonitoring,
                lastCandle = candles.lastOrNull(),
                lastStrategyPanel = panel
            )
            state.copy(pairStatuses = state.pairStatuses + (pair to status))
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun handleNewSignal(signal: TradingSignal) {
        val validSignal = signal.type != SignalType.NONE && signal.isValid()
        _uiState.update { state ->
            val newStatuses = state.pairStatuses.toMutableMap()
            val old = newStatuses[signal.pair] ?: PairStatus(signal.pair)
            newStatuses[signal.pair] = old.copy(
                lastCandle = repository.getCandles(signal.pair).lastOrNull(),
                lastStrategyPanel = repository.getLatestStrategyPanel(signal.pair),
                lastSignal = signal
            )
            if (validSignal) {
                // A card has its own identity, even if two signals share the same M5 entry window.
                val signalKey = "${signal.pair.name}-${signal.type}-${signal.entryTime}-${signal.timestamp}"
                val alreadyVisible = state.activeSignals.any {
                    "${it.pair.name}-${it.type}-${it.entryTime}-${it.timestamp}" == signalKey
                }
                val active = if (alreadyVisible) state.activeSignals else listOf(signal) + state.activeSignals
                state.copy(
                    pairStatuses = newStatuses,
                    activeSignals = active,
                    currentSignal = active.firstOrNull(),
                    previousSignal = active.getOrNull(1)
                )
            } else {
                state.copy(pairStatuses = newStatuses)
            }
        }
        if (validSignal) {
            sendTelegramSignal(signal)
            trackSignalResult(signal)
        }
    }

    private fun archiveExpiredSignal(signal: TradingSignal) {
        val key = "${signal.pair.name}-${signal.type}-${signal.entryTime}-${signal.timestamp}"
        _uiState.update { state ->
            val history = if (state.signalHistory.any {
                    "${it.pair.name}-${it.type}-${it.entryTime}-${it.timestamp}" == key
                }) state.signalHistory else (listOf(signal) + state.signalHistory).take(maxSignalHistory)

            // Expire only this exact signal card; never remove another signal from the same asset.
            val active = state.activeSignals.filterNot {
                "${it.pair.name}-${it.type}-${it.entryTime}-${it.timestamp}" == key
            }
            state.copy(
                activeSignals = active,
                currentSignal = active.firstOrNull(),
                previousSignal = active.getOrNull(1),
                signalHistory = history
            )
        }
    }
    
    // Dismiss current signal
    fun dismissSignal() {
        // Sinais ativos só saem da tela quando o prazo de expiração termina.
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
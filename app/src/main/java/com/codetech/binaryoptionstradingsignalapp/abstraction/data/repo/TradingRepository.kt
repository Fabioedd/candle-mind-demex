package com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaStrategyEngine
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.MarketCondition
import java.time.LocalDateTime
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.CurrencyPair
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.TradingTimeframe
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.AlphaVantageService
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxReadOnlyClient
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxDiagnostics
import com.codetech.binaryoptionstradingsignalapp.abstraction.simulator.MarketDataSimulator
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TradingRepository @Inject constructor(
    private val apiService: AlphaVantageService,
    private val simulator: MarketDataSimulator,
    private val luaStrategyEngine: LuaStrategyEngine
) {
    private val candleHistory = mutableMapOf<CurrencyPair, MutableList<Candle>>()
    @Volatile private var openPairs: List<CurrencyPair> = emptyList()
    @Volatile private var closedPairs: List<CurrencyPair> = emptyList()
    @Volatile private var pairByAssetCode: Map<String, CurrencyPair> = emptyMap()
    private val lastLiveUpdateByPair = mutableMapOf<CurrencyPair, Long>()
    private val latestCandleTimestampByPair = java.util.concurrent.ConcurrentHashMap<CurrencyPair, Long>()
    private val dirtyPairs = mutableSetOf<CurrencyPair>()
    private val liveFeedMaxAgeMs: Long get() = maxOf(360_000L, timeframe.intervalMillis + 60_000L)

    fun getOpenPairs(): List<CurrencyPair> = openPairs
    fun getClosedPairs(): List<CurrencyPair> = closedPairs

    /** Refresh only the Digital-options catalog; no Binary catalog is requested. */
    fun refreshDigitalCatalog() {
        if (bullxConnected) bullxClient?.refreshDigitalCatalog()
    }
    @Volatile private var lastGlobalSignalBucket: Long? = null
    // Cada sinal mantém seu próprio vencimento; uma nova entrada é liberada
    // o sinal anterior precisa expirar antes de uma nova entrada no mesmo ativo.
    private val pendingSignalExpiries = mutableMapOf<String, Long>()
    @Volatile private var primaryScript: String = ""
    @Volatile private var primaryScriptEnabled: Boolean = false
    @Volatile private var secondaryScript: String = ""
    @Volatile private var secondaryScriptEnabled: Boolean = false

    fun configureStrategies(primary: String, primaryEnabled: Boolean, secondary: String, secondaryEnabled: Boolean) {
        primaryScript = primary
        primaryScriptEnabled = primaryEnabled
        secondaryScript = secondary
        secondaryScriptEnabled = secondaryEnabled
    }

    fun completePendingSignal(signal: TradingSignal) {
        val key = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
        synchronized(pendingSignalExpiries) { pendingSignalExpiries.remove(key) }
    }
    @Volatile private var timeframe: TradingTimeframe = TradingTimeframe.M5
    private val maxHistorySize = 420
    @Volatile private var bullxClient: BullxReadOnlyClient? = null
    @Volatile private var bullxConnected = false
    @Volatile private var bullxStatus: BullxReadOnlyClient.Status = BullxReadOnlyClient.Status.DISCONNECTED

    fun getBullxStatus(): BullxReadOnlyClient.Status = bullxStatus

    fun configureTimeframe(value: TradingTimeframe) { timeframe = value }

    suspend fun connectBullx(email: String, password: String, selectedTimeframe: TradingTimeframe = timeframe) {
        timeframe = selectedTimeframe
        BullxDiagnostics.log("Repositório: iniciando conexão e descoberta automática dos ativos disponíveis.")
        // Replace only the transport connection. Preserve candle history and pending
        // signal expiries so an automatic reconnect can resume the same session.
        bullxClient?.close()
        bullxClient = null
        bullxConnected = false
        val firstMarketData = CompletableDeferred<Unit>()
        val assetsDiscovered = CompletableDeferred<Unit>()
        val client = BullxReadOnlyClient(
            timeframe = timeframe,
            onStatus = { status ->
                BullxDiagnostics.log("Estado do cliente: $status.")
                bullxStatus = status
                if (status == BullxReadOnlyClient.Status.DISCONNECTED ||
                    status == BullxReadOnlyClient.Status.ERROR) bullxConnected = false
            },
            onCandles = { assetCode, received, isLiveUpdate ->
                val pair = pairByAssetCode[assetCode] ?: run {
                    BullxDiagnostics.log("Candles recebidos para código '$assetCode', mas o ativo ainda não tem mapeamento no catálogo; lote ignorado.")
                    return@BullxReadOnlyClient
                }
                val converted = received.map { item ->
                    Candle(item.open, item.high, item.low, item.close, item.timestampSeconds * 1000L)
                }.sortedBy { it.timestamp }
                if (converted.isNotEmpty() && isLiveUpdate) {
                    synchronized(lastLiveUpdateByPair) {
                        lastLiveUpdateByPair[pair] = System.currentTimeMillis()
                    }
                    if (!firstMarketData.isCompleted) {
                        BullxDiagnostics.log("Feed AO VIVO confirmado: $pair com ${converted.size} candle(s) gerados em tempo real.")
                        firstMarketData.complete(Unit)
                    }
                }
                synchronized(candleHistory) {
                    val history = candleHistory.getOrPut(pair) { mutableListOf() }
                    converted.forEach { candle ->
                        val index = history.indexOfFirst { it.timestamp == candle.timestamp }
                        if (index >= 0) history[index] = candle
                        else if (history.lastOrNull()?.timestamp?.let { candle.timestamp > it } != false) history.add(candle)
                    }
                    while (history.size > maxHistorySize) history.removeAt(0)
                    if (converted.isNotEmpty()) {
                        BullxDiagnostics.log(
                            "Candles armazenados: ativo=$pair; lote=${converted.size}; histórico local=${history.size}; origem=${if (isLiveUpdate) "AO VIVO" else "HISTÓRICO"}."
                        )
                    }
                    converted.maxOfOrNull { it.timestamp }?.let { timestamp ->
                        latestCandleTimestampByPair.merge(pair, timestamp, ::maxOf)
                    }
                    if (converted.isNotEmpty()) synchronized(dirtyPairs) { dirtyPairs.add(pair) }
                }
            },
            onAssets = { open, closed ->
                val openMarkets = open.map { CurrencyPair.fromBroker(it.code, it.displayName, it.activeId) }
                val closedMarkets = closed.map { CurrencyPair.fromBroker(it.code, it.displayName, it.activeId) }
                pairByAssetCode = open.zip(openMarkets).associate { it.first.code to it.second } +
                    closed.zip(closedMarkets).associate { it.first.code to it.second }
                openPairs = openMarkets
                closedPairs = closedMarkets
                BullxDiagnostics.log("Repositório: catálogo processado; ${openMarkets.size} abertos e ${closedMarkets.size} fechados.")
                if (!assetsDiscovered.isCompleted) assetsDiscovered.complete(Unit)
            }
        )
        bullxClient = client
        try {
            client.connect(email, password)
            // A conexão só fica habilitada quando o catálogo e o primeiro candle
            // ao vivo forem confirmados. O handshake do WebSocket, sozinho, não basta.
            withTimeout(10_000L) { assetsDiscovered.await() }
            if (openPairs.isEmpty()) {
                throw IllegalStateException("A Bullx respondeu, mas não há ativos abertos no catálogo Digital/Turbo.")
            }
            BullxDiagnostics.log("Catálogo confirmado; aguardando o primeiro candle real ao vivo (limite de 25 segundos).")
            withTimeout(25_000L) { firstMarketData.await() }
            bullxConnected = true
            bullxStatus = BullxReadOnlyClient.Status.CONNECTED
            BullxDiagnostics.log("SUCESSO: feed de candles confirmado. Bullx habilitada para análise ${timeframe.label}.")
        } catch (e: Exception) {
            BullxDiagnostics.log("FALHA no repositório: ${e.javaClass.simpleName}: ${e.message ?: "sem detalhes"}.")
            bullxStatus = BullxReadOnlyClient.Status.ERROR
            bullxConnected = false
            client.close()
            bullxClient = null
            throw e
        }
    }

    @Synchronized
    fun disconnectBullx() {
        bullxConnected = false
        bullxClient?.close()
        bullxClient = null
        bullxStatus = BullxReadOnlyClient.Status.DISCONNECTED
        candleHistory.clear()
        lastGlobalSignalBucket = null
        synchronized(pendingSignalExpiries) { pendingSignalExpiries.clear() }
        openPairs = emptyList()
        closedPairs = emptyList()
        pairByAssetCode = emptyMap()
        synchronized(lastLiveUpdateByPair) { lastLiveUpdateByPair.clear() }
        latestCandleTimestampByPair.clear()
        synchronized(dirtyPairs) { dirtyPairs.clear() }
    }

    private fun hasFreshLiveFeed(pair: CurrencyPair, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(lastLiveUpdateByPair) {
            lastLiveUpdateByPair[pair]?.let { now - it in 0..liveFeedMaxAgeMs } == true
        }

    private val minCandlesForSignal = 1
    private val updateIntervalMs = 1_000L
    private val digitalCatalogRefreshIntervalMs = 300_000L
    private val tag = "TradingRepo"

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun initializePair(pair: CurrencyPair) {
        if (!bullxConnected) throw IllegalStateException("Conecte-se à Bullx antes de iniciar os sinais.")
        synchronized(candleHistory) {
            candleHistory.getOrPut(pair) { mutableListOf() }
        }
    }

    fun getCandles(pair: CurrencyPair): List<Candle> = synchronized(candleHistory) { candleHistory[pair]?.toList() ?: emptyList() }

    /**
     * Repeated selected-timeframe cycle:
     * - pre-analyse changing candles during the whole candle (no signal is sent);
     * - collect confirmed Lua candidates throughout the final 60 seconds;
     * - shortlist up to ten candidates and backtest when the 60-second window opens;
     * - emit the best validated signal only if comparison finishes with more than 30 seconds remaining before candle close.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorOpenPairs(): Flow<TradingSignal> = flow {
    coroutineScope {
        synchronized(dirtyPairs) { dirtyPairs.addAll(openPairs) }
        var lastCatalogRefresh = 0L
        var activeBucket: Long? = null
        var backtestBucket: Long? = null
        var backtestJob: Job? = null
        var signalSentBucket: Long? = null
        val scoredByPair = java.util.concurrent.ConcurrentHashMap<CurrencyPair, Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.StrategyBacktest>>()
        val candidateFingerprints = mutableMapOf<CurrencyPair, String>()
        val candidates = linkedMapOf<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision>()

        while (true) {
            try {
                if (!bullxConnected) throw IllegalStateException("Conexão BullX perdida.")
                val now = System.currentTimeMillis()
                if (now - lastCatalogRefresh >= digitalCatalogRefreshIntervalMs) {
                    refreshDigitalCatalog()
                    lastCatalogRefresh = now
                }

                val intervalMs = timeframe.intervalMillis
                val availablePairs = openPairs.filter { hasFreshLiveFeed(it, now) }
                val latestMarketCandleTime = availablePairs.mapNotNull { latestCandleTimestampByPair[it] }.maxOrNull()
                val currentBucket = latestMarketCandleTime?.let { (it / intervalMs) * intervalMs }
                val millisToClose = currentBucket?.let { it + intervalMs - now } ?: -1L
                val changedPairs = synchronized(dirtyPairs) {
                    dirtyPairs.toList().also { dirtyPairs.removeAll(it.toSet()) }
                }

                if (currentBucket != null && currentBucket != activeBucket) {
                    activeBucket = currentBucket
                    backtestJob?.cancel()
                    backtestJob = null
                    backtestBucket = null
                    signalSentBucket = null
                    scoredByPair.clear()
                    candidateFingerprints.clear()
                    candidates.clear()
                    BullxDiagnostics.log("NOVO CICLO ${timeframe.label}: pré-análise iniciada para ${availablePairs.size} ativo(s) com feed recente.")
                }

                // Atualiza a lista de candidatos sempre que um candle muda. Um NONE
                // remove o candidato; assim não enviamos um gatilho que já foi invalidado.
                if (currentBucket != null) {
                    for (pair in changedPairs) {
                        if (pair !in availablePairs) continue
                        val history = getCandles(pair)
                        val activeCandle = history.lastOrNull() ?: continue
                        val pairBucket = (activeCandle.timestamp / intervalMs) * intervalMs
                        if (pairBucket != currentBucket) continue
                        val fingerprint = "${activeCandle.timestamp}:${activeCandle.open}:${activeCandle.high}:${activeCandle.low}:${activeCandle.close}"
                        if (candidateFingerprints[pair] == fingerprint) continue
                        candidateFingerprints[pair] = fingerprint

                        val decision = withContext(Dispatchers.Default) {
                            runCatching {
                                luaStrategyEngine.analyze(primaryScript, history)
                            }.getOrNull()
                        }
                        if (decision == null) {
                            candidates.remove(pair)
                        } else {
                            candidates[pair] = decision
                            BullxDiagnostics.log("CANDIDATO ${timeframe.label}: ${pair.displayName} ${decision.type}; confiança técnica usada apenas para pré-seleção.")
                        }
                    }
                }

                // Até dez pré-candidatos entram numa fila progressiva. O monitor
                // não bloqueia aguardando todos: cada backtest concluído fica disponível
                // para a escolha do melhor entre 30 e 20 segundos antes do fechamento.
                if (currentBucket != null && millisToClose in 1L..60_000L && backtestBucket != currentBucket) {
                    val shortlist = candidates.entries
                        .filter { (pair, _) ->
                            pair in availablePairs && getCandles(pair).lastOrNull()?.let { candle ->
                                (candle.timestamp / intervalMs) * intervalMs == currentBucket
                            } == true
                        }
                        .sortedByDescending { it.value.confidence }
                        .take(10)
                        .toList()

                    backtestBucket = currentBucket
                    scoredByPair.clear()
                    if (shortlist.isNotEmpty()) {
                        BullxDiagnostics.log("BACKTEST PROGRESSIVO ${timeframe.label}: ${shortlist.size} candidato(s), máximo=10; cada resultado será liberado assim que terminar.")
                        backtestJob = launch(Dispatchers.Default) {
                            // Processamento sequencial para evitar sobrecarregar o aparelho;
                            // o monitor principal continua livre para acompanhar o prazo.
                            for ((pair, decision) in shortlist) {
                                if (!bullxConnected || activeBucket != currentBucket) break
                                val closedHistory = getCandles(pair).dropLast(1)
                                val result = runCatching {
                                    luaStrategyEngine.backtest(
                                        closedCandles = closedHistory,
                                        targetType = decision.type,
                                        primaryScript = primaryScript,
                                        primaryEnabled = primaryScriptEnabled,
                                        secondaryScript = "",
                                        secondaryEnabled = false,
                                        minimumTrades = 1,
                                        maximumSamples = 210
                                    )
                                }.getOrElse { error ->
                                    BullxDiagnostics.log("ERRO BACKTEST: ${pair.displayName} ${decision.type}; ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}.")
                                    null
                                }
                                if (result == null) {
                                    BullxDiagnostics.log("BACKTEST SEM AMOSTRA: ${pair.displayName} ${decision.type}; histórico insuficiente ou nenhum sinal histórico correspondente.")
                                } else {
                                    scoredByPair[pair] = Triple(pair, decision, result)
                                    BullxDiagnostics.log("BACKTEST CONCLUÍDO: ${pair.displayName} ${decision.type}; assertividade=${"%.1f".format(java.util.Locale.US, result.accuracy)}%; amostra=${result.trades}.")
                                }
                            }
                            BullxDiagnostics.log("FILA DE BACKTEST FINALIZADA: ${scoredByPair.size}/${shortlist.size} resultado(s) válido(s).")
                        }
                    } else {
                        BullxDiagnostics.log("BACKTEST ${timeframe.label}: nenhum pré-candidato válido neste ciclo.")
                    }
                }

                // Entre 30 e 20 segundos, envia o melhor backtest já concluído.
                // Não espera a fila terminar; depois de 20 segundos, não envia atrasado.
                if (currentBucket != null && millisToClose in 20_000L..30_000L &&
                    signalSentBucket != currentBucket) {
                    val best = scoredByPair.values.maxWithOrNull(
                        compareBy<Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.StrategyBacktest>> { it.third.accuracy }
                            .thenBy { it.third.trades }
                            .thenBy { it.second.confidence }
                    )

                    if (best == null) {
                        BullxDiagnostics.log("JANELA DE SINAL: ainda não há backtest válido concluído; aguardando até o limite de 20 segundos.")
                    } else {
                        val (pair, decision, result) = best
                        val candle = getCandles(pair).lastOrNull()
                        val signalTime = LocalDateTime.now()
                        val entryEpochMillis = currentBucket + intervalMs
                        val entry = LocalDateTime.ofInstant(
                            java.time.Instant.ofEpochMilli(entryEpochMillis),
                            java.time.ZoneId.systemDefault()
                        )
                        val recent = getCandles(pair).takeLast(10)
                        val avgBody = recent.map { it.body }.average()
                        val avgRange = recent.map { it.totalRange }.average()
                        val condition = if (avgRange > 0 && avgBody / avgRange < 0.3) MarketCondition.CHOPPY else MarketCondition.RANGING
                        val signal = TradingSignal(
                            pair = pair,
                            type = decision.type,
                            confidence = result.accuracy.toInt().coerceIn(0, 100),
                            price = candle?.close ?: 0.0,
                            timestamp = signalTime,
                            strategyPanel = decision.panel,
                            marketCondition = condition,
                            reason = decision.reason + " | Assertividade do backtest: ${"%.1f".format(java.util.Locale.US, result.accuracy)}% (${result.trades} operações; WIN ${result.wins}/LOSS ${result.losses}).",
                            expiryMinutes = timeframe.minutes,
                            entryTime = entry,
                            backtestAccuracy = result.accuracy,
                            backtestTrades = result.trades
                        )
                        val signalKey = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
                        val expiryMillis = entryEpochMillis + timeframe.minutes * 60_000L
                        synchronized(pendingSignalExpiries) { pendingSignalExpiries[signalKey] = expiryMillis }
                        lastGlobalSignalBucket = currentBucket
                        signalSentBucket = currentBucket
                        BullxDiagnostics.log("MELHOR SINAL PROGRESSIVO ${timeframe.label}: ${pair.displayName} ${decision.type}; assertividade=${"%.1f".format(java.util.Locale.US, result.accuracy)}%; amostra=${result.trades}; candidatos avaliados até agora=${scoredByPair.size}; expiração=${timeframe.minutes} min.")
                        emit(signal)
                        backtestJob?.cancel()
                    }
                }

                if (currentBucket != null && millisToClose < 20_000L && signalSentBucket != currentBucket &&
                    backtestBucket == currentBucket) {
                    BullxDiagnostics.log("CICLO SEM SINAL: nenhum backtest válido ficou pronto até o limite de 20 segundos.")
                    signalSentBucket = currentBucket
                    backtestJob?.cancel()
                }
            } catch (error: Exception) {
                Log.e(tag, "Global market scan error", error)
                BullxDiagnostics.log("ERRO NA VARREDURA ${timeframe.label}: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}.")
                if (!bullxConnected) throw error
            }
            delay(updateIntervalMs)
        }
    }
    }

    fun getLatestStrategyPanel(pair: CurrencyPair) = luaStrategyEngine.inspectConfigured(
        getCandles(pair), primaryScript, primaryScriptEnabled, "", false
    )

    /** Reset anti-repeat/pending signal state for a fresh analysis, keeping live candle history. */
    fun resetSessionSignals() {
        lastGlobalSignalBucket = null
        synchronized(pendingSignalExpiries) { pendingSignalExpiries.clear() }
        Log.i(tag, "Signal session state reset; candle history preserved")
    }

    fun clearHistory() {
        synchronized(candleHistory) { candleHistory.clear() }
        lastGlobalSignalBucket = null
        Log.i(tag, "History cleared")
    }
}

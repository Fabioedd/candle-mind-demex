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
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.AlphaVantageService
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxReadOnlyClient
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxDiagnostics
import com.codetech.binaryoptionstradingsignalapp.abstraction.simulator.MarketDataSimulator
import kotlinx.coroutines.delay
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
    private val liveFeedMaxAgeMs = 360_000L

    fun getOpenPairs(): List<CurrencyPair> = openPairs
    fun getClosedPairs(): List<CurrencyPair> = closedPairs

    /** Refresh only the Digital-options catalog; no Binary catalog is requested. */
    fun refreshDigitalCatalog() {
        if (bullxConnected) bullxClient?.refreshDigitalCatalog()
    }
    @Volatile private var lastGlobalSignalBucket: Long? = null
    // Cada sinal mantém seu próprio vencimento; uma nova entrada é liberada
    // quando todos os sinais ativos estiverem a 60 segundos ou menos do fim.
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
    private val maxHistorySize = 250
    @Volatile private var bullxClient: BullxReadOnlyClient? = null
    @Volatile private var bullxConnected = false
    @Volatile private var bullxStatus: BullxReadOnlyClient.Status = BullxReadOnlyClient.Status.DISCONNECTED

    fun getBullxStatus(): BullxReadOnlyClient.Status = bullxStatus

    suspend fun connectBullx(email: String, password: String) {
        BullxDiagnostics.log("Repositório: iniciando conexão e descoberta automática dos ativos disponíveis.")
        // Replace only the transport connection. Preserve candle history and pending
        // signal expiries so an automatic reconnect can resume the same session.
        bullxClient?.close()
        bullxClient = null
        bullxConnected = false
        val firstMarketData = CompletableDeferred<Unit>()
        val assetsDiscovered = CompletableDeferred<Unit>()
        val client = BullxReadOnlyClient(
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
                throw IllegalStateException("A Bullx respondeu, mas não há ativos abertos no catálogo Digital/Binary/Turbo.")
            }
            BullxDiagnostics.log("Catálogo confirmado; aguardando o primeiro candle real ao vivo (limite de 25 segundos).")
            withTimeout(25_000L) { firstMarketData.await() }
            bullxConnected = true
            bullxStatus = BullxReadOnlyClient.Status.CONNECTED
            BullxDiagnostics.log("SUCESSO: feed de candles confirmado. Bullx habilitada para análise M5.")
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
     * Repeated M5 cycle:
     * - pre-analyse changing candles during the whole candle (no signal is sent);
     * - collect confirmed Lua candidates throughout the final 60 seconds;
     * - start the candidate backtest immediately when that final-minute window opens;
     * - emit the best validated signal as soon as the comparison finishes, before candle close when processing completes in time.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorOpenPairs(): Flow<TradingSignal> = flow {
        // Prime the event queue once; afterwards analysis runs only for assets whose candles changed.
        synchronized(dirtyPairs) { dirtyPairs.addAll(openPairs) }
        var lastDigitalCatalogRefresh = 0L
        var activeBucket: Long? = null
        var backtestBucket: Long? = null
        val preAnalysisFingerprints = mutableMapOf<CurrencyPair, String>()
        val preAnalysisDirections = mutableMapOf<CurrencyPair, SignalType>()
        val candidateFingerprints = mutableMapOf<CurrencyPair, String>()
        val candidateDecisions = linkedMapOf<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision>()

        while (true) {
            try {
                if (!bullxConnected) throw IllegalStateException("Conexão Bullx perdida.")
                val now = System.currentTimeMillis()
                if (now - lastDigitalCatalogRefresh >= digitalCatalogRefreshIntervalMs) {
                    refreshDigitalCatalog()
                    lastDigitalCatalogRefresh = now
                }

                val availablePairs = openPairs.filter { pair -> hasFreshLiveFeed(pair, now) }
                val latestMarketCandleTime = availablePairs.mapNotNull { pair ->
                    latestCandleTimestampByPair[pair]
                }.maxOrNull()
                val changedPairs = synchronized(dirtyPairs) {
                    dirtyPairs.toList().also { dirtyPairs.removeAll(it.toSet()) }
                }
                val currentBucket = latestMarketCandleTime?.let { (it / 300_000L) * 300_000L }
                val millisToClose = latestMarketCandleTime?.let { it + 300_000L - now } ?: -1L

                if (currentBucket != null && currentBucket != activeBucket) {
                    activeBucket = currentBucket
                    backtestBucket = null
                    preAnalysisFingerprints.clear()
                    preAnalysisDirections.clear()
                    candidateFingerprints.clear()
                    candidateDecisions.clear()
                    BullxDiagnostics.log("NOVO CICLO M5: pré-análise contínua iniciada para ${availablePairs.size} ativo(s) com feed recente.")
                }

                fun fingerprint(pair: CurrencyPair): String? {
                    val candle = getCandles(pair).lastOrNull() ?: return null
                    return "${candle.timestamp}:${candle.open}:${candle.high}:${candle.low}:${candle.close}"
                }

                // Pré-análise durante a vela inteira: acompanha quais ativos estão
                // se aproximando de um sinal. Isso nunca envia uma entrada antecipada.
                if (currentBucket != null && millisToClose > 60_000L) {
                    val pairsToAnalyze = changedPairs.filter { pair ->
                        if (pair !in availablePairs) return@filter false
                        val key = fingerprint(pair) ?: return@filter false
                        if (preAnalysisFingerprints[pair] == key) false
                        else {
                            preAnalysisFingerprints[pair] = key
                            true
                        }
                    }
                    for (pair in pairsToAnalyze) {
                        val history = getCandles(pair)
                        if (history.isEmpty()) continue
                        val decision = withContext(Dispatchers.Default) {
                            runCatching {
                                luaStrategyEngine.combine(
                                    history, primaryScript, primaryScriptEnabled,
                                    secondaryScript, secondaryScriptEnabled
                                )
                            }.getOrNull()
                        }
                        if (decision == null) preAnalysisDirections.remove(pair)
                        else {
                            preAnalysisDirections[pair] = decision.type
                            BullxDiagnostics.log("PRÉ-ANÁLISE M5: ${pair.displayName} aproximando-se de ${decision.type}; aguardando janela final para confirmação.")
                        }
                    }
                }

                // Janela final completa: assim que faltarem até 30 segundos,
                // reavalia os ativos e guarda apenas decisões Lua atuais.
                if (currentBucket != null && millisToClose in 30_001L..60_000L) {
                    val orderedPairs = changedPairs.filter { it in availablePairs }.sortedByDescending { it in preAnalysisDirections }
                    for (pair in orderedPairs) {
                        val history = getCandles(pair)
                        val activeCandle = history.lastOrNull() ?: continue
                        val pairMillisToClose = activeCandle.timestamp + 300_000L - now
                        if (pairMillisToClose !in 30_001L..60_000L) continue
                        val key = fingerprint(pair) ?: continue
                        if (candidateFingerprints[pair] == key) continue
                        candidateFingerprints[pair] = key

                        val decision = withContext(Dispatchers.Default) {
                            runCatching {
                                luaStrategyEngine.combine(
                                    history, primaryScript, primaryScriptEnabled,
                                    secondaryScript, secondaryScriptEnabled
                                )
                            }.getOrNull()
                        }
                        if (decision == null) candidateDecisions.remove(pair)
                        else {
                            candidateDecisions[pair] = decision
                            BullxDiagnostics.log("CANDIDATO M5: ${pair.displayName} ${decision.type}; pontuação técnica=${decision.confidence}/100.")
                        }
                    }
                }

                // Assim que a janela dos últimos 60 segundos abrir, congela os
                // candidatos atuais e inicia o backtest sem esperar os últimos 30s.
                if (currentBucket != null && millisToClose in 1L..30_000L && backtestBucket != currentBucket) {
                    backtestBucket = currentBucket
                    val candidates = candidateDecisions
                        .filter { (pair, _) ->
                            pair in availablePairs && getCandles(pair).lastOrNull()?.let { candle ->
                                candle.timestamp + 300_000L - now in 30_001L..60_000L
                            } == true
                        }
                        .entries
                        .sortedByDescending { it.value.confidence }
                        .take(8)
                        .associate { it.key to it.value }
                    BullxDiagnostics.log("BACKTEST M5 iniciado imediatamente na janela final de 30s: ${candidates.size} candidato(s) priorizados por confiança técnica; histórico fechado, mínimo=20 operações por ativo.")

                    val scored = withContext(Dispatchers.Default) {
                        candidates.mapNotNull { (pair, decision) ->
                            // O último candle ainda está em formação; nunca entra no backtest.
                            val closedHistory = getCandles(pair).dropLast(1)
                            val result = luaStrategyEngine.backtest(
                                closedCandles = closedHistory,
                                targetType = decision.type,
                                primaryScript = primaryScript,
                                primaryEnabled = primaryScriptEnabled,
                                secondaryScript = secondaryScript,
                                secondaryEnabled = secondaryScriptEnabled,
                                minimumTrades = 20,
                                maximumSamples = 120
                            )
                            if (result == null) {
                                BullxDiagnostics.log("BACKTEST INSUFICIENTE: ${pair.displayName} ${decision.type}; necessário mínimo de 20 sinais históricos válidos na mesma direção.")
                                null
                            } else {
                                BullxDiagnostics.log("BACKTEST: ${pair.displayName} ${decision.type}; WIN=${result.wins}; LOSS=${result.losses}; assertividade=${"%.1f".format(java.util.Locale.US, result.accuracy)}%.")
                                Triple(pair, decision, result)
                            }
                        }
                    }

                    val best = scored.maxWithOrNull(
                        compareBy<Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.StrategyBacktest>> { it.third.accuracy }
                            .thenBy { it.third.trades }
                            .thenBy { it.second.confidence }
                    )

                    if (best == null) {
                        BullxDiagnostics.log("CICLO M5 SEM SINAL: nenhum candidato atingiu o mínimo de 20 operações no backtest.")
                    } else {
                        val (pair, decision, result) = best
                        val candle = getCandles(pair).lastOrNull()
                        val nowLocal = LocalDateTime.now()
                        val nextMinute = ((nowLocal.minute / 5) + 1) * 5
                        val entry = nowLocal.withSecond(0).withNano(0).withMinute(0).plusMinutes(nextMinute.toLong())
                        val recent = getCandles(pair).takeLast(10)
                        val avgBody = recent.map { it.body }.average()
                        val avgRange = recent.map { it.totalRange }.average()
                        val condition = if (avgRange > 0 && avgBody / avgRange < 0.3) MarketCondition.CHOPPY else MarketCondition.RANGING
                        val signal = TradingSignal(
                            pair = pair,
                            type = decision.type,
                            confidence = decision.confidence,
                            price = candle?.close ?: 0.0,
                            timestamp = nowLocal,
                            strategyPanel = decision.panel,
                            marketCondition = condition,
                            reason = decision.reason + " | Backtest histórico: ${"%.1f".format(java.util.Locale.US, result.accuracy)}% (${result.trades} operações; WIN ${result.wins}/LOSS ${result.losses}).",
                            expiryMinutes = 5,
                            entryTime = entry,
                            backtestAccuracy = result.accuracy,
                            backtestTrades = result.trades
                        )
                        val signalKey = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
                        val expiryMillis = signal.entryTime.atZone(java.time.ZoneId.systemDefault())
                            .toInstant().toEpochMilli() + signal.expiryMinutes * 60_000L
                        synchronized(pendingSignalExpiries) { pendingSignalExpiries[signalKey] = expiryMillis }
                        lastGlobalSignalBucket = currentBucket
                        Log.i(tag, "MELHOR SINAL DO BACKTEST: ${pair.name} ${signal.type}; assertividade=${"%.1f".format(java.util.Locale.US, result.accuracy)}%; amostra=${result.trades}.")
                        BullxDiagnostics.log("SINAL ESCOLHIDO E ENVIADO: ${pair.displayName} ${signal.type}; backtest=${"%.1f".format(java.util.Locale.US, result.accuracy)}%; operações=${result.trades}.")
                        emit(signal)
                    }
                }
            } catch (e: Exception) {
                Log.e(tag, "Global market scan error", e)
                BullxDiagnostics.log("ERRO NA VARREDURA M5: ${e.javaClass.simpleName}: ${e.message ?: "sem detalhes"}.")
                if (!bullxConnected) throw e
            }
            delay(updateIntervalMs)
        }
    }

    fun getLatestStrategyPanel(pair: CurrencyPair) = luaStrategyEngine.inspectConfigured(
        getCandles(pair), primaryScript, primaryScriptEnabled, secondaryScript, secondaryScriptEnabled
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

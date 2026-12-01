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

    fun configureStrategy(script: String, enabled: Boolean) {
        primaryScript = script
        primaryScriptEnabled = enabled
    }

    fun completePendingSignal(signal: TradingSignal) {
        val key = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
        synchronized(pendingSignalExpiries) { pendingSignalExpiries.remove(key) }
    }
    private val maxHistorySize = 500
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
    }

    private fun hasFreshLiveFeed(pair: CurrencyPair, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(lastLiveUpdateByPair) {
            lastLiveUpdateByPair[pair]?.let { now - it in 0..liveFeedMaxAgeMs } == true
        }

    private val minCandlesForSignal = 1
    private val updateIntervalMs = 1_000L
    private val digitalCatalogRefreshIntervalMs = 60_000L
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
     * - collect confirmed Lua candidates during the first 30 seconds of the final minute;
     * - backtest only those candidates during the last 30 seconds;
     * - emit the best historical hit-rate as soon as all candidate tests finish.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorOpenPairs(): Flow<TradingSignal> = flow {
        var lastDigitalCatalogRefresh = 0L
        var activeBucket: Long? = null
        var backtestBucket: Long? = null
        val preAnalysisFingerprints = mutableMapOf<CurrencyPair, String>()
        val preAnalysisDirections = mutableMapOf<CurrencyPair, SignalType>()
        val preAnalysisDecisions = mutableMapOf<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision>()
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
                    getCandles(pair).lastOrNull()?.timestamp
                }.maxOrNull()
                val currentBucket = latestMarketCandleTime?.let { (it / 300_000L) * 300_000L }
                val millisToClose = latestMarketCandleTime?.let { it + 300_000L - now } ?: -1L

                if (currentBucket != null && currentBucket != activeBucket) {
                    activeBucket = currentBucket
                    backtestBucket = null
                    preAnalysisFingerprints.clear()
                    preAnalysisDirections.clear()
                    preAnalysisDecisions.clear()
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
                    val changedPairs = availablePairs.filter { pair ->
                        val key = fingerprint(pair) ?: return@filter false
                        if (preAnalysisFingerprints[pair] == key) false
                        else {
                            preAnalysisFingerprints[pair] = key
                            true
                        }
                    }
                    for (pair in changedPairs) {
                        val history = getCandles(pair)
                        if (history.isEmpty()) continue
                        val decision = withContext(Dispatchers.Default) {
                            runCatching {
                                luaStrategyEngine.combine(
                                    candles = history,
                                    script = primaryScript,
                                    enabled = primaryScriptEnabled,
                                    previewMode = true
                                )
                            }.getOrNull()
                        }
                        if (decision != null) {
                            // Guarda o último gatilho Lua válido durante a vela inteira.
                            // Uma oscilação posterior para NONE não apaga esse candidato.
                            preAnalysisDirections[pair] = decision.type
                            preAnalysisDecisions[pair] = decision
                            BullxDiagnostics.log("PRÉ-ANÁLISE M5: ${pair.displayName} aproximando-se de ${decision.type}; candidato provisório guardado para confirmação final.")
                        }
                    }
                }

                // Primeira metade da janela final: 60s até 30s. Reavalia os
                // ativos a cada atualização real do candle e guarda só sinais atuais.
                if (currentBucket != null && millisToClose in 30_001L..60_000L) {
                    val orderedPairs = availablePairs.sortedByDescending { it in preAnalysisDirections }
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
                                    candles = history,
                                    script = primaryScript,
                                    enabled = primaryScriptEnabled,
                                    previewMode = true
                                )
                            }.getOrNull()
                        }
                        if (decision != null) {
                            // Um gatilho mais recente e válido substitui o anterior.
                            candidateDecisions[pair] = decision
                            BullxDiagnostics.log("CANDIDATO M5: ${pair.displayName} ${decision.type}; gatilho Lua identificado na vela em formação.")
                        } else {
                            // Se o gatilho apareceu antes da janela final e depois oscilou
                            // para NONE, recupera a última pré-análise válida deste candle.
                            preAnalysisDecisions[pair]?.let { earlierDecision ->
                                candidateDecisions.putIfAbsent(pair, earlierDecision)
                                BullxDiagnostics.log("CANDIDATO M5 PRESERVADO: ${pair.displayName} ${earlierDecision.type}; gatilho capturado durante a pré-análise da vela.")
                            }
                        }
                    }
                }

                // Segunda metade: congela os candidatos, testa o histórico fechado
                // de cada um e envia assim que a comparação terminar.
                if (currentBucket != null && millisToClose in 1L..30_000L && backtestBucket != currentBucket) {
                    backtestBucket = currentBucket
                    val candidates = candidateDecisions.filter { (pair, _) ->
                        pair in availablePairs && getCandles(pair).lastOrNull()?.let { candle ->
                            candle.timestamp + 300_000L - now in 1L..30_000L
                        } == true
                    }
                    BullxDiagnostics.log("BACKTEST M5 iniciado: ${candidates.size} ativo(s) candidato(s); histórico disponível de até 500 candles; amostra flexível.")

                    val scored = withContext(Dispatchers.Default) {
                        candidates.map { (pair, decision) ->
                            // O candle atual está em formação e fica fora do backtest.
                            val closedHistory = getCandles(pair).dropLast(1)
                            val result = luaStrategyEngine.backtest(
                                closedCandles = closedHistory,
                                targetType = decision.type,
                                script = primaryScript,
                                enabled = primaryScriptEnabled,
                                minimumTrades = 1,
                                maximumSamples = 250
                            )
                            if (result == null) {
                                BullxDiagnostics.log("BACKTEST SEM AMOSTRA SUFICIENTE: ${pair.displayName} ${decision.type}; candidato mantido para não bloquear o sinal do Script 1.")
                            } else {
                                BullxDiagnostics.log("BACKTEST: ${pair.displayName} ${decision.type}; WIN=${result.wins}; LOSS=${result.losses}; assertividade=${"%.1f".format(java.util.Locale.US, result.accuracy)}%; amostra=${result.trades}.")
                            }
                            Triple(pair, decision, result)
                        }
                    }

                    val best = scored.maxWithOrNull(
                        compareBy<Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.StrategyBacktest?>> { it.third?.accuracy ?: -1.0 }
                            .thenBy { it.third?.trades ?: 0 }
                            .thenBy { it.second.confidence }
                    )

                    if (best == null) {
                        BullxDiagnostics.log("CICLO M5 SEM SINAL: o Script 1 não identificou candidato válido na janela de confirmação.")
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
                            reason = decision.reason + " | " + (result?.let { "Backtest histórico: ${"%.1f".format(java.util.Locale.US, it.accuracy)}% (${it.trades} operações; WIN ${it.wins}/LOSS ${it.losses})." } ?: "Backtest histórico: amostra insuficiente para calcular assertividade; sinal mantido pelo Script 1."),
                            expiryMinutes = 5,
                            entryTime = entry,
                            backtestAccuracy = result?.accuracy,
                            backtestTrades = result?.trades ?: 0
                        )
                        val signalKey = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
                        val expiryMillis = signal.entryTime.atZone(java.time.ZoneId.systemDefault())
                            .toInstant().toEpochMilli() + signal.expiryMinutes * 60_000L
                        synchronized(pendingSignalExpiries) { pendingSignalExpiries[signalKey] = expiryMillis }
                        lastGlobalSignalBucket = currentBucket
                        val backtestLog = result?.let { "backtest=${"%.1f".format(java.util.Locale.US, it.accuracy)}%; operações=${it.trades}" } ?: "backtest sem amostra suficiente"
                        Log.i(tag, "MELHOR SINAL DO SCRIPT 1: ${pair.name} ${signal.type}; $backtestLog.")
                        BullxDiagnostics.log("SINAL ESCOLHIDO E ENVIADO: ${pair.displayName} ${signal.type}; $backtestLog.")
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
        getCandles(pair), primaryScript, primaryScriptEnabled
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

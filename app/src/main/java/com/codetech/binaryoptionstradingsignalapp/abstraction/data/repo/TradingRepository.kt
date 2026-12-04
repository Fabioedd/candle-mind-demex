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
     * Universal M5 pre-signal cycle:
     * - scan Lua strategies from 03:30 elapsed (90s to candle close) until 04:20 (40s remaining);
     * - backtest each newly discovered pre-signal candidate on CLOSED historical candles;
     * - at 40s remaining, stop accepting candidates and revalidate them in descending backtest order;
     * - emit the first candidate whose Lua pre-signal is still active.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorOpenPairs(): Flow<TradingSignal> = flow {
        data class ScoredCandidate(
            val decision: com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision,
            val backtest: com.codetech.binaryoptionstradingsignalapp.abstraction.domain.StrategyBacktest
        )

        synchronized(dirtyPairs) { dirtyPairs.addAll(openPairs) }
        var lastDigitalCatalogRefresh = 0L
        var activeBucket: Long? = null
        var selectedBucket: Long? = null
        val analyzedFingerprints = mutableMapOf<CurrencyPair, String>()
        val candidates = linkedMapOf<CurrencyPair, ScoredCandidate>()

        while (true) {
            try {
                if (!bullxConnected) throw IllegalStateException("Conexão BullX perdida.")
                val now = System.currentTimeMillis()
                if (now - lastDigitalCatalogRefresh >= digitalCatalogRefreshIntervalMs) {
                    refreshDigitalCatalog()
                    lastDigitalCatalogRefresh = now
                }

                val availablePairs = openPairs.filter { hasFreshLiveFeed(it, now) }
                val latestMarketCandleTime = availablePairs.mapNotNull { latestCandleTimestampByPair[it] }.maxOrNull()
                val changedPairs = synchronized(dirtyPairs) {
                    dirtyPairs.toList().also { dirtyPairs.removeAll(it.toSet()) }
                }
                val currentBucket = latestMarketCandleTime?.let { (it / 300_000L) * 300_000L }
                val millisToClose = latestMarketCandleTime?.let { it + 300_000L - now } ?: -1L

                if (currentBucket != null && currentBucket != activeBucket) {
                    activeBucket = currentBucket
                    selectedBucket = null
                    analyzedFingerprints.clear()
                    candidates.clear()
                    BullxDiagnostics.log("NOVO CICLO M5: aguardando início da varredura antecipada aos 03:30.")
                }

                fun fingerprint(pair: CurrencyPair): String? {
                    val candle = getCandles(pair).lastOrNull() ?: return null
                    return "${candle.timestamp}:${candle.open}:${candle.high}:${candle.low}:${candle.close}"
                }

                // Varredura: 03:30 decorridos até 04:20 decorridos (faltando 90s até 40s).
                // Só resultados explicitamente marcados pelo Lua como PRE_SIGNAL entram na fila.
                if (currentBucket != null && millisToClose in 40_001L..90_000L && selectedBucket != currentBucket) {
                    val pairsToAnalyze = changedPairs.filter { pair ->
                        if (pair !in availablePairs) return@filter false
                        val key = fingerprint(pair) ?: return@filter false
                        if (analyzedFingerprints[pair] == key) false else {
                            analyzedFingerprints[pair] = key
                            true
                        }
                    }

                    for (pair in pairsToAnalyze) {
                        val history = getCandles(pair)
                        if (history.size < minCandlesForSignal) continue
                        val decision = withContext(Dispatchers.Default) {
                            runCatching {
                                luaStrategyEngine.combine(
                                    history, primaryScript, primaryScriptEnabled,
                                    secondaryScript, secondaryScriptEnabled
                                )
                            }.getOrNull()
                        } ?: continue

                        if (!decision.isPreSignal || decision.type == SignalType.NONE) {
                            BullxDiagnostics.log("VARREDURA M5: ${pair.displayName} sem pré-sinal antecipado válido neste candle.")
                            continue
                        }

                        // Mantém a pontuação já calculada caso o mesmo ativo atualize seu pré-sinal.
                        if (candidates.containsKey(pair)) {
                            candidates[pair] = candidates.getValue(pair).copy(decision = decision)
                            BullxDiagnostics.log("PRÉ-SINAL ATUALIZADO: ${pair.displayName} ${decision.type}; candidato permanece na classificação.")
                            continue
                        }

                        val closedHistory = history.dropLast(1)
                        val backtest = withContext(Dispatchers.Default) {
                            luaStrategyEngine.backtest(
                                closedCandles = closedHistory,
                                targetType = decision.type,
                                primaryScript = primaryScript,
                                primaryEnabled = primaryScriptEnabled,
                                secondaryScript = secondaryScript,
                                secondaryEnabled = secondaryScriptEnabled,
                                minimumTrades = 20,
                                maximumSamples = 120
                            )
                        }

                        if (backtest == null) {
                            BullxDiagnostics.log("CANDIDATO DESCARTADO: ${pair.displayName} ${decision.type}; backtest sem 20 operações históricas válidas.")
                        } else {
                            candidates[pair] = ScoredCandidate(decision, backtest)
                            BullxDiagnostics.log(
                                "PRÉ-SINAL NA FILA: ${pair.displayName} ${decision.type}; backtest=${"%.1f".format(java.util.Locale.US, backtest.accuracy)}%; operações=${backtest.trades}."
                            )
                        }
                    }
                }

                // Aos 40 segundos: congela a lista e tenta do maior backtest para o menor.
                // Cada candidato é reexecutado com os candles mais recentes antes de ser enviado.
                if (currentBucket != null && millisToClose in 1L..40_000L && selectedBucket != currentBucket) {
                    selectedBucket = currentBucket
                    val ranked = candidates.entries
                        .filter { it.key in availablePairs }
                        .sortedWith(
                            compareByDescending<Map.Entry<CurrencyPair, ScoredCandidate>> { it.value.backtest.accuracy }
                                .thenByDescending { it.value.backtest.trades }
                        )
                    BullxDiagnostics.log(
                        "SELEÇÃO M5: faltam 40s ou menos; ${ranked.size} candidato(s) ordenados pelo backtest, maior percentual primeiro."
                    )

                    var selected: Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision, ScoredCandidate>? = null
                    for ((pair, scored) in ranked) {
                        val latestHistory = getCandles(pair)
                        if (latestHistory.isEmpty() || !hasFreshLiveFeed(pair)) {
                            BullxDiagnostics.log("REVALIDAÇÃO: ${pair.displayName} descartado; feed/candles indisponíveis.")
                            continue
                        }
                        val currentDecision = withContext(Dispatchers.Default) {
                            runCatching {
                                luaStrategyEngine.combine(
                                    latestHistory, primaryScript, primaryScriptEnabled,
                                    secondaryScript, secondaryScriptEnabled
                                )
                            }.getOrNull()
                        }
                        if (currentDecision == null ||
                            !currentDecision.isPreSignal ||
                            currentDecision.type != scored.decision.type
                        ) {
                            BullxDiagnostics.log("REVALIDAÇÃO: ${pair.displayName} descartado; pré-sinal desapareceu ou mudou de direção. Testando próximo.")
                            continue
                        }
                        selected = Triple(pair, currentDecision, scored)
                        break
                    }

                    if (selected == null) {
                        BullxDiagnostics.log("CICLO M5 SEM SINAL: nenhum pré-sinal da classificação permaneceu válido na revalidação.")
                    } else {
                        val (pair, decision, scored) = selected
                        val candle = getCandles(pair).lastOrNull()
                        val nowLocal = LocalDateTime.now()
                        val recent = getCandles(pair).takeLast(10)
                        val avgBody = recent.map { it.body }.average()
                        val avgRange = recent.map { it.totalRange }.average()
                        val condition = if (avgRange > 0 && avgBody / avgRange < 0.3) MarketCondition.CHOPPY else MarketCondition.RANGING
                        val accuracy = scored.backtest.accuracy
                        val signal = TradingSignal(
                            pair = pair,
                            type = decision.type,
                            confidence = decision.confidence,
                            price = candle?.close ?: 0.0,
                            timestamp = nowLocal,
                            strategyPanel = decision.panel,
                            marketCondition = condition,
                            reason = "PRÉ-SINAL ANTECIPADO | ${decision.reason} | Backtest: ${"%.1f".format(java.util.Locale.US, accuracy)}% (${scored.backtest.trades} operações; WIN ${scored.backtest.wins}/LOSS ${scored.backtest.losses}).",
                            expiryMinutes = 5,
                            entryTime = nowLocal,
                            backtestAccuracy = accuracy,
                            backtestTrades = scored.backtest.trades
                        )
                        val signalKey = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
                        val expiryMillis = signal.entryTime.atZone(java.time.ZoneId.systemDefault())
                            .toInstant().toEpochMilli() + signal.expiryMinutes * 60_000L
                        synchronized(pendingSignalExpiries) { pendingSignalExpiries[signalKey] = expiryMillis }
                        lastGlobalSignalBucket = currentBucket
                        BullxDiagnostics.log(
                            "PRÉ-SINAL ENVIADO: ${pair.displayName} ${decision.type}; backtest=${"%.1f".format(java.util.Locale.US, accuracy)}%; ${scored.backtest.trades} operações; entrada imediata."
                        )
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

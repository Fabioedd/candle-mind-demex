package com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.PythonStrategyEngine
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.PreSignalDetector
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TradingRepository @Inject constructor(
    private val apiService: AlphaVantageService,
    private val simulator: MarketDataSimulator,
    private val pythonStrategyEngine: PythonStrategyEngine,
    private val preSignalDetector: PreSignalDetector,
    private val backtestMemory: BacktestMemoryStore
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

    fun validateStrategy(script: String): String? = runCatching {
        pythonStrategyEngine.validate(script)
        null
    }.getOrElse { error ->
        error.message ?: "O script Python não passou na validação."
    }

    fun completePendingSignal(signal: TradingSignal) {
        val key = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
        synchronized(pendingSignalExpiries) { pendingSignalExpiries.remove(key) }
    }
    @Volatile private var timeframe: TradingTimeframe = TradingTimeframe.M5
    private val maxHistorySize = 250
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
    private val _completedBacktests = MutableStateFlow(0)
    val completedBacktests: StateFlow<Int> = _completedBacktests.asStateFlow()
    private val _startedBacktests = MutableStateFlow(0)
    val startedBacktests: StateFlow<Int> = _startedBacktests.asStateFlow()
    private val _preSignalAssetsAnalyzed = MutableStateFlow(0)
    val preSignalAssetsAnalyzed: StateFlow<Int> = _preSignalAssetsAnalyzed.asStateFlow()
    private val _preSignalsFound = MutableStateFlow(0)
    val preSignalsFound: StateFlow<Int> = _preSignalsFound.asStateFlow()
    private val _backtestRanking = MutableStateFlow<List<com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.BacktestRankingItem>>(emptyList())
    val backtestRanking: StateFlow<List<com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.BacktestRankingItem>> = _backtestRanking.asStateFlow()

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun initializePair(pair: CurrencyPair) {
        if (!bullxConnected) throw IllegalStateException("Conecte-se à Bullx antes de iniciar os sinais.")
        synchronized(candleHistory) {
            candleHistory.getOrPut(pair) { mutableListOf() }
        }
    }

    fun getCandles(pair: CurrencyPair): List<Candle> = synchronized(candleHistory) { candleHistory[pair]?.toList() ?: emptyList() }

    /**
     * DEMEX pre-signal-first cycle exclusivo para M5:
     * Scan every available asset from 3m30s to 40s before close. The Python script is evaluated
     * against nearby hypothetical closing prices to detect an approaching trigger, then its
     * directional backtest starts immediately. At 40s, revalidate and rank the candidates.
     * Only currently open assets with a fresh live feed are eligible.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorOpenPairs(): Flow<TradingSignal> = flow {
        coroutineScope {
            backtestMemory.load()
            synchronized(dirtyPairs) { dirtyPairs.addAll(openPairs) }
            var lastCatalogRefresh = 0L
            var activeBucket: Long? = null
            var signalSentBucket: Long? = null
            var lastNoCandidateLogBucket: Long? = null
            var cacheFlushBucket: Long? = null
            val candidateFingerprints = mutableMapOf<CurrencyPair, String>()
            val lastProbeAtByPair = mutableMapOf<CurrencyPair, Long>()
            val candidates = linkedMapOf<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.StrategyDecision>()
            val scannedPairs = mutableSetOf<CurrencyPair>()
            val attemptedBacktestKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            val completedBacktests = java.util.concurrent.ConcurrentHashMap<String, BacktestMemoryStore.Entry>()
            val backtestJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
            val backtestCounterLock = Any()
            fun backtestKey(pair: CurrencyPair, direction: SignalType) = "${pair.name}|${direction.name}"

            fun startBacktest(
                pair: CurrencyPair,
                decision: com.codetech.binaryoptionstradingsignalapp.abstraction.domain.StrategyDecision,
                scriptSnapshot: String,
                scriptEnabledSnapshot: Boolean,
                strategyKey: String,
                currentBucket: Long,
                intervalMs: Long
            ) {
                val key = backtestKey(pair, decision.type)
                if (!attemptedBacktestKeys.add(key)) return
                synchronized(backtestCounterLock) {
                    _startedBacktests.value = _startedBacktests.value + 1
                }
                BullxDiagnostics.log(
                    "BACKTEST ENFILEIRADO IMEDIATAMENTE: ${pair.displayName} ${decision.type}; pré-sinal detectado durante a varredura."
                )
                val job = launch(Dispatchers.Default) {
                    try {
                        // Backtest usa exatamente até 210 candles fechados por ativo.
                        // Os primeiros 100 dão aquecimento aos indicadores; os demais formam a amostra testada.
                        val closedHistory = getCandles(pair).dropLast(1).takeLast(210)
                        if (closedHistory.size < 210) {
                            BullxDiagnostics.log("BACKTEST NÃO EXECUTADO: são necessários 210 candles fechados para ${pair.displayName}; disponíveis=${closedHistory.size}.")
                            return@launch
                        }
                        val outcome = runCatching {
                            pythonStrategyEngine.backtest(
                                closedCandles = closedHistory,
                                targetType = decision.type,
                                script = scriptSnapshot,
                                // Any real historical sample can be ranked; trade count
                                // remains visible so a small sample is not mistaken for certainty.
                                minimumTrades = 1,
                                maximumSamples = 109,
                                shouldContinue = {
                                    bullxConnected && activeBucket == currentBucket &&
                                        currentBucket + intervalMs - System.currentTimeMillis() > 0L
                                }
                            )
                        }
                        val result = outcome.getOrElse { error ->
                            BullxDiagnostics.log(
                                "ERRO BACKTEST ${pair.displayName} ${decision.type}: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}."
                            )
                            null
                        }
                        if (outcome.isSuccess && bullxConnected && activeBucket == currentBucket &&
                            currentBucket + intervalMs - System.currentTimeMillis() > 0L
                        ) {
                            synchronized(backtestCounterLock) {
                                _completedBacktests.value = _completedBacktests.value + 1
                            }
                            if (result != null && result.trades == 0) {
                                BullxDiagnostics.log(
                                    "BACKTEST FINALIZADO SEM OPERAÇÕES: ${pair.displayName} ${decision.type}; contabilizado no progresso, mas fora da classificação."
                                )
                            }
                        }
                        if (result != null && result.trades > 0 && bullxConnected && activeBucket == currentBucket &&
                            currentBucket + intervalMs - System.currentTimeMillis() > 0L
                        ) {
                            val entry = BacktestMemoryStore.Entry(
                                pairName = pair.name,
                                direction = decision.type.name,
                                timeframe = timeframe.label,
                                strategyKey = strategyKey,
                                accuracy = result.accuracy,
                                trades = result.trades,
                                wins = result.wins,
                                losses = result.losses,
                                updatedAt = System.currentTimeMillis()
                            )
                            completedBacktests[key] = entry
                            backtestMemory.put(entry)
                            // The Python runtime, not Kotlin, owns the candidate ranking.
                            val pythonRanking = pythonStrategyEngine.recordBacktestResult(
                                cycle = currentBucket.toString(),
                                asset = pair.name,
                                direction = decision.type,
                                result = result
                            )
                            _backtestRanking.value = pythonRanking.map { item ->
                                com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.BacktestRankingItem(
                                    pairName = item.asset,
                                    direction = item.direction,
                                    accuracy = item.accuracy,
                                    trades = item.trades,
                                    wins = item.wins,
                                    losses = item.losses
                                )
                            }
                            BullxDiagnostics.log(
                                "BACKTEST CONCLUÍDO: ${pair.displayName} ${decision.type}; assertividade=${"%.1f".format(java.util.Locale.US, result.accuracy)}%; amostra=${result.trades}."
                            )
                        }
                    } finally {
                        backtestJobs.remove(key)
                    }
                }
                backtestJobs[key] = job
            }

            while (true) {
                try {
                    currentCoroutineContext().ensureActive()
                    if (!bullxConnected) throw IllegalStateException("Conexão BullX perdida.")
                    val now = System.currentTimeMillis()
                    if (now - lastCatalogRefresh >= digitalCatalogRefreshIntervalMs) {
                        refreshDigitalCatalog()
                        lastCatalogRefresh = now
                    }

                    val intervalMs = timeframe.intervalMillis
                    // M5 exclusivo: busca de pré-sinal de 3min30s até 40s restantes.
                    // O backtest é executado durante a busca e deve estar pronto no limite de entrega.
                    val scanStartRemainingMs = 210_000L
                    val scanStopRemainingMs = 40_000L
                    val deliveryWindowMs = 40_000L
                    val availablePairs = openPairs.filter { hasFreshLiveFeed(it, now) }
                    val latestMarketCandleTime = availablePairs.mapNotNull { latestCandleTimestampByPair[it] }.maxOrNull()
                    val currentBucket = latestMarketCandleTime?.let { (it / intervalMs) * intervalMs }
                    val millisToClose = currentBucket?.let { it + intervalMs - now } ?: -1L
                    val inScanWindow = currentBucket != null &&
                        millisToClose in (scanStopRemainingMs + 1)..scanStartRemainingMs
                    val inDeliveryWindow = currentBucket != null && millisToClose in 1L..deliveryWindowMs
                    val changedPairs = synchronized(dirtyPairs) {
                        dirtyPairs.toList().also { dirtyPairs.removeAll(it.toSet()) }
                    }
                    val scriptSnapshot = primaryScript
                    val scriptEnabledSnapshot = primaryScriptEnabled
                    val scriptDigest = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(scriptSnapshot.toByteArray(Charsets.UTF_8))
                        .take(8).joinToString("") { "%02x".format(it) }
                    val strategyKey = "${scriptDigest}_${scriptEnabledSnapshot}_${timeframe.label}"

                    if (currentBucket != null && currentBucket != activeBucket) {
                        backtestJobs.values.toList().forEach { it.cancel() }
                        backtestJobs.clear()
                        activeBucket = currentBucket
                        _completedBacktests.value = 0
                        _startedBacktests.value = 0
                        _preSignalAssetsAnalyzed.value = 0
                        _preSignalsFound.value = 0
                        _backtestRanking.value = emptyList()
                        pythonStrategyEngine.clearRanking(currentBucket.toString())
                        signalSentBucket = null
                        lastNoCandidateLogBucket = null
                        cacheFlushBucket = null
                        candidateFingerprints.clear()
                        lastProbeAtByPair.clear()
                        candidates.clear()
                        scannedPairs.clear()
                        attemptedBacktestKeys.clear()
                        completedBacktests.clear()
                        BullxDiagnostics.log(
                            "NOVO CICLO M5: busca inicia faltando 3min30s; cada pré-sinal inicia backtest imediatamente; confirmação e entrega aos 40 segundos restantes."
                        )
                    }

                    // Scan all available assets in the configured window.
                    // Each pre-signal starts its own backtest immediately.
                    // A busca M5 permanece ativa até restarem 40 segundos para o fechamento.
                    if (inScanWindow && currentBucket != null) {
                        val scanPairs = (changedPairs + availablePairs).distinct()
                        for (pair in scanPairs) {
                            currentCoroutineContext().ensureActive()
                            if (currentBucket + intervalMs - System.currentTimeMillis() <= deliveryWindowMs) {
                                BullxDiagnostics.log("M5: limite da busca atingido aos 40 segundos restantes; encerrando a varredura.")
                                break
                            }
                            if (pair !in availablePairs) continue
                            val history = getCandles(pair)
                            val activeCandle = history.lastOrNull() ?: continue
                            if ((activeCandle.timestamp / intervalMs) * intervalMs != currentBucket) continue
                            if (now - (lastProbeAtByPair[pair] ?: 0L) < 2_000L) continue
                            lastProbeAtByPair[pair] = now
                            val fingerprint = "${activeCandle.timestamp}:${activeCandle.open}:${activeCandle.high}:${activeCandle.low}:${activeCandle.close}"
                            if (candidateFingerprints[pair] == fingerprint) continue
                            candidateFingerprints[pair] = fingerprint
                            if (scannedPairs.add(pair)) {
                                _preSignalAssetsAnalyzed.value = scannedPairs.size
                            }

                            val decision = withContext(Dispatchers.Default) {
                                runCatching { preSignalDetector.detect(scriptSnapshot, history) }.getOrNull()
                            }
                            if (decision == null) {
                                candidates.remove(pair)
                                _preSignalsFound.value = candidates.size
                                continue
                            }

                            candidates[pair] = decision
                            _preSignalsFound.value = candidates.size
                            BullxDiagnostics.log(
                                "PRÉ-SINAL REGISTRADO ${timeframe.label}: ${pair.displayName} ${decision.type}; enviando imediatamente para a fila de backtest."
                            )
                            startBacktest(
                                pair, decision, scriptSnapshot, scriptEnabledSnapshot,
                                strategyKey, currentBucket, intervalMs
                            )
                        }
                    }

                    // A busca permanece ativa até 40 segundos antes do fechamento.
                    // Aos 40 segundos restantes, seleciona o maior backtest com pré-sinal ainda válido.
                    if (inDeliveryWindow && currentBucket != null && signalSentBucket != currentBucket) {
                        // Do not mark this cycle as delivered until a candidate survives
                        // ranking and the final Python pre-signal revalidation. If none is
                        // ready yet, the next polling pass can try the same top five again.
                        // Backtests remain alive through the 40-second selection point.
                        // Stale jobs are cancelled only when the next M5 candle begins.
                        // Python returns its own top-five ranking. Kotlin only resolves
                        // those ranked names to current live candidates and their backtests.
                        val rankedCandidates = pythonStrategyEngine.getTopCandidates(
                            cycle = currentBucket.toString(),
                            limit = 5
                        ).mapNotNull { ranked ->
                            val pair = availablePairs.firstOrNull { it.name == ranked.asset }
                                ?: return@mapNotNull null
                            val decision = candidates[pair] ?: return@mapNotNull null
                            val rankedType = when (ranked.direction.uppercase()) {
                                "CALL", "BUY", "COMPRA" -> SignalType.BUY.name
                                "PUT", "SELL", "VENDA" -> SignalType.SELL.name
                                else -> ranked.direction.uppercase()
                            }
                            if (decision.type.name != rankedType) return@mapNotNull null
                            val entry = completedBacktests[backtestKey(pair, decision.type)]
                                ?: return@mapNotNull null
                            Triple(pair, decision, entry)
                        }

                        var best: Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.StrategyDecision, BacktestMemoryStore.Entry>? = null
                        for ((pair, originalDecision, entry) in rankedCandidates) {
                            if (pair !in availablePairs || !hasFreshLiveFeed(pair)) continue
                            val history = getCandles(pair)
                            val candle = history.lastOrNull() ?: continue
                            if ((candle.timestamp / intervalMs) * intervalMs != currentBucket) continue
                            val freshDecision = withContext(Dispatchers.Default) {
                                runCatching { preSignalDetector.detect(scriptSnapshot, history) }.getOrNull()
                            }
                            if (freshDecision == null || freshDecision.type != originalDecision.type) {
                                BullxDiagnostics.log(
                                    "PRÉ-SINAL DESCARTADO NA CONFIRMAÇÃO: ${pair.displayName}; pré-sinal ausente ou direção alterada. Verificando próximo classificado."
                                )
                                continue
                            }
                            best = Triple(pair, freshDecision, entry)
                            break
                        }

                        if (best != null) {
                            // Lock the M5 cycle only after a valid, revalidated signal exists.
                            signalSentBucket = currentBucket
                            val (pair, decision, cached) = best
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
                                confidence = cached.accuracy.toInt().coerceIn(0, 100),
                                price = candle?.close ?: 0.0,
                                timestamp = signalTime,
                                strategyPanel = decision.panel,
                                marketCondition = condition,
                                reason = decision.reason + " | Backtest histórico: ${"%.1f".format(java.util.Locale.US, cached.accuracy)}% (${cached.trades} operações; ${cached.wins} vitórias/${cached.losses} derrotas).",
                                expiryMinutes = timeframe.minutes,
                                entryTime = entry,
                                backtestAccuracy = cached.accuracy,
                                backtestTrades = cached.trades,
                                backtestWins = cached.wins,
                                backtestLosses = cached.losses
                            )
                            val signalKey = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
                            val expiryMillis = entryEpochMillis + timeframe.minutes * 60_000L
                            synchronized(pendingSignalExpiries) { pendingSignalExpiries[signalKey] = expiryMillis }
                            lastGlobalSignalBucket = currentBucket
                            BullxDiagnostics.log(
                                "SINAL ${timeframe.label} ENTREGUE: ${pair.displayName} ${decision.type}; backtest=${"%.1f".format(java.util.Locale.US, cached.accuracy)}%; amostra=${cached.trades}; pré-sinal revalidado aos 40 segundos finais."
                            )
                            emit(signal)
                        } else if (lastNoCandidateLogBucket != currentBucket) {
                            lastNoCandidateLogBucket = currentBucket
                            BullxDiagnostics.log(
                                "AGUARDANDO CANDIDATO ${timeframe.label}: ranking ainda sem ativo com backtest concluído e pré-sinal válido; a seleção será tentada novamente enquanto houver tempo na janela final."
                            )
                        }
                        if (cacheFlushBucket != currentBucket) {
                            backtestMemory.flush()
                            cacheFlushBucket = currentBucket
                        }
                    }

                    if (currentBucket != null && millisToClose in 1L..20_000L && cacheFlushBucket != currentBucket) {
                        backtestMemory.flush()
                        cacheFlushBucket = currentBucket
                    }
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    Log.e(tag, "Global market scan error", error)
                    BullxDiagnostics.log("ERRO NA VARREDURA ${timeframe.label}: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}.")
                    if (!bullxConnected) throw error
                }
                delay(updateIntervalMs)
            }
        }
    }

    fun getLatestStrategyPanel(pair: CurrencyPair) = pythonStrategyEngine.inspectConfigured(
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

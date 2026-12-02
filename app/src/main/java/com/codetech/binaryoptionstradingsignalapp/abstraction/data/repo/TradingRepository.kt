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
    private val luaStrategyEngine: LuaStrategyEngine,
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
    private val _completedBacktests = MutableStateFlow(0)
    val completedBacktests: StateFlow<Int> = _completedBacktests.asStateFlow()
    private val _preSignalAssetsAnalyzed = MutableStateFlow(0)
    val preSignalAssetsAnalyzed: StateFlow<Int> = _preSignalAssetsAnalyzed.asStateFlow()
    private val _preSignalsFound = MutableStateFlow(0)
    val preSignalsFound: StateFlow<Int> = _preSignalsFound.asStateFlow()

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun initializePair(pair: CurrencyPair) {
        if (!bullxConnected) throw IllegalStateException("Conecte-se à Bullx antes de iniciar os sinais.")
        synchronized(candleHistory) {
            candleHistory.getOrPut(pair) { mutableListOf() }
        }
    }

    fun getCandles(pair: CurrencyPair): List<Candle> = synchronized(candleHistory) { candleHistory[pair]?.toList() ?: emptyList() }

    /**
     * DEMEX two-stage selection:
     * M5 = 3 min pre-signal scan + 1 min selective backtest + final 1 min confirmation/delivery.
     * M15 = 10 min pre-signal scan + 3 min selective backtest + final 2 min confirmation/delivery.
     * Only currently open assets with a live feed are scanned; only assets with a preview signal are backtested.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorOpenPairs(): Flow<TradingSignal> = flow {
        coroutineScope {
            backtestMemory.load()
            synchronized(dirtyPairs) { dirtyPairs.addAll(openPairs) }
            var lastCatalogRefresh = 0L
            var activeBucket: Long? = null
            var backtestBucket: Long? = null
            var backtestJob: Job? = null
            var signalSentBucket: Long? = null
            var cacheFlushBucket: Long? = null
            val candidateFingerprints = mutableMapOf<CurrencyPair, String>()
            val candidates = linkedMapOf<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision>()
            val scannedPairs = mutableSetOf<CurrencyPair>()
            val completedBacktestKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            fun backtestKey(pair: CurrencyPair, direction: SignalType) = "${pair.name}|${direction.name}"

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
                    val scanWindowMs = if (timeframe == TradingTimeframe.M5) 3 * 60_000L else 10 * 60_000L
                    val finalWindowMs = if (timeframe == TradingTimeframe.M5) 60_000L else 2 * 60_000L
                    val backtestWindowMs = if (timeframe == TradingTimeframe.M5) 60_000L else 3 * 60_000L
                    val backtestStartRemainingMs = finalWindowMs + backtestWindowMs
                    val availablePairs = openPairs.filter { hasFreshLiveFeed(it, now) }
                    val latestMarketCandleTime = availablePairs.mapNotNull { latestCandleTimestampByPair[it] }.maxOrNull()
                    val currentBucket = latestMarketCandleTime?.let { (it / intervalMs) * intervalMs }
                    val millisToClose = currentBucket?.let { it + intervalMs - now } ?: -1L
                    val elapsedInCandle = if (currentBucket != null) intervalMs - millisToClose else -1L
                    val inScanWindow = currentBucket != null && elapsedInCandle >= 0L && elapsedInCandle < scanWindowMs
                    val inBacktestWindow = currentBucket != null &&
                        elapsedInCandle >= scanWindowMs && millisToClose > finalWindowMs &&
                        millisToClose <= backtestStartRemainingMs
                    val inDeliveryWindow = currentBucket != null && millisToClose in 1L..finalWindowMs
                    val changedPairs = synchronized(dirtyPairs) {
                        dirtyPairs.toList().also { dirtyPairs.removeAll(it.toSet()) }
                    }
                    val scriptDigest = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(primaryScript.toByteArray(Charsets.UTF_8))
                        .take(8).joinToString("") { "%02x".format(it) }
                    val strategyKey = "${scriptDigest}_${primaryScriptEnabled}_${timeframe.label}"

                    if (currentBucket != null && currentBucket != activeBucket) {
                        backtestJob?.cancel()
                        activeBucket = currentBucket
                        _completedBacktests.value = 0
                        _preSignalAssetsAnalyzed.value = 0
                        _preSignalsFound.value = 0
                        backtestBucket = null
                        signalSentBucket = null
                        cacheFlushBucket = null
                        candidateFingerprints.clear()
                        candidates.clear()
                        scannedPairs.clear()
                        completedBacktestKeys.clear()
                        BullxDiagnostics.log(
                            "NOVO CICLO ${timeframe.label}: varredura inicial de pré-sinais; somente candidatos encontrados irão para o backtest."
                        )
                    }

                    // Phase 1: scan every currently available/live asset for a Lua preview.
                    // Re-evaluate an asset when its live candle changes; count each asset once per candle.
                    if (inScanWindow) {
                        val scanPairs = (changedPairs + availablePairs).distinct()
                        for (pair in scanPairs) {
                            currentCoroutineContext().ensureActive()
                            if (pair !in availablePairs) continue
                            val history = getCandles(pair)
                            val activeCandle = history.lastOrNull() ?: continue
                            if ((activeCandle.timestamp / intervalMs) * intervalMs != currentBucket) continue
                            val fingerprint = "${activeCandle.timestamp}:${activeCandle.open}:${activeCandle.high}:${activeCandle.low}:${activeCandle.close}"
                            if (candidateFingerprints[pair] == fingerprint) continue
                            candidateFingerprints[pair] = fingerprint
                            if (scannedPairs.add(pair)) {
                                _preSignalAssetsAnalyzed.value = scannedPairs.size
                            }

                            val decision = withContext(Dispatchers.Default) {
                                runCatching { luaStrategyEngine.preview(primaryScript, history) }.getOrNull()
                            }
                            if (decision == null) {
                                candidates.remove(pair)
                            } else {
                                candidates[pair] = decision
                                BullxDiagnostics.log(
                                    "PRÉ-SINAL ENCONTRADO ${timeframe.label}: ${pair.displayName} ${decision.type}; candidato encaminhado para backtest seletivo."
                                )
                            }
                            _preSignalsFound.value = candidates.size
                        }
                    }

                    // Phase 2: after the scan window, backtest only the assets/directions
                    // that produced a pre-signal. No full-catalog CALL/PUT backtest is run.
                    if (inBacktestWindow && currentBucket != null && backtestBucket != currentBucket) {
                        backtestBucket = currentBucket
                        val work = candidates.entries.mapNotNull { (pair, decision) ->
                            if (pair !in availablePairs) return@mapNotNull null
                            val candle = getCandles(pair).lastOrNull() ?: return@mapNotNull null
                            if ((candle.timestamp / intervalMs) * intervalMs != currentBucket) return@mapNotNull null
                            Triple(pair, decision.type, backtestMemory.get(pair.name, decision.type.name, timeframe.label, strategyKey))
                        }.sortedBy { (_, _, cached) -> cached?.updatedAt ?: 0L }

                        backtestJob = launch(Dispatchers.Default) {
                            BullxDiagnostics.log(
                                "BACKTEST SELETIVO ${timeframe.label}: ${scannedPairs.size} ativo(s) varridos; ${candidates.size} pré-sinal(is); ${work.size} teste(s) direcionais na janela de ${backtestWindowMs / 60_000L} minuto(s)."
                            )
                            for ((pair, direction, _) in work) {
                                currentCoroutineContext().ensureActive()
                                val remaining = currentBucket + intervalMs - System.currentTimeMillis()
                                if (remaining <= finalWindowMs || !bullxConnected) break
                                val closedHistory = getCandles(pair).dropLast(1)
                                if (closedHistory.size < 321) {
                                    BullxDiagnostics.log("BACKTEST IGNORADO: histórico insuficiente para ${pair.displayName}.")
                                    continue
                                }

                                val backtestOutcome = runCatching {
                                    luaStrategyEngine.backtest(
                                        closedCandles = closedHistory,
                                        targetType = direction,
                                        primaryScript = primaryScript,
                                        primaryEnabled = primaryScriptEnabled,
                                        secondaryScript = "",
                                        secondaryEnabled = false,
                                        minimumTrades = 10,
                                        maximumSamples = 120,
                                        shouldContinue = {
                                            bullxConnected &&
                                                currentBucket + intervalMs - System.currentTimeMillis() > finalWindowMs
                                        }
                                    )
                                }
                                val result = backtestOutcome.getOrElse { error ->
                                    BullxDiagnostics.log(
                                        "ERRO BACKTEST SELETIVO ${pair.displayName} ${direction.name}: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}."
                                    )
                                    null
                                }

                                if (backtestOutcome.isSuccess &&
                                    currentBucket + intervalMs - System.currentTimeMillis() > finalWindowMs
                                ) {
                                    _completedBacktests.value = _completedBacktests.value + 1
                                    BullxDiagnostics.log("CONTADOR BACKTEST SELETIVO: ${_completedBacktests.value}/${work.size} concluído(s).")
                                }
                                if (result != null && result.trades > 0) {
                                    completedBacktestKeys.add(backtestKey(pair, direction))
                                    backtestMemory.put(
                                        BacktestMemoryStore.Entry(
                                            pairName = pair.name,
                                            direction = direction.name,
                                            timeframe = timeframe.label,
                                            strategyKey = strategyKey,
                                            accuracy = result.accuracy,
                                            trades = result.trades,
                                            wins = result.wins,
                                            losses = result.losses,
                                            updatedAt = System.currentTimeMillis()
                                        )
                                    )
                                    BullxDiagnostics.log(
                                        "BACKTEST SELETIVO SALVO: ${pair.displayName} ${direction.name}; assertividade=${"%.1f".format(java.util.Locale.US, result.accuracy)}%; amostra=${result.trades}."
                                    )
                                }
                                yield()
                            }
                            backtestMemory.flush()
                            BullxDiagnostics.log("JANELA DE BACKTEST SELETIVO ENCERRADA; resultados classificados para confirmação final.")
                        }
                    }

                    // Hard cutoff: cancel backtests as soon as the final confirmation window starts.
                    if (currentBucket != null && millisToClose in 1L..finalWindowMs && backtestBucket == currentBucket) {
                        backtestJob?.cancel()
                    }

                    // Phase 3: rank by historical accuracy, then re-run Lua preview on current
                    // live candles immediately before delivery. A stale preview is never sent.
                    if (inDeliveryWindow && currentBucket != null && signalSentBucket != currentBucket) {
                        val confirmedCandidates = mutableListOf<Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision, BacktestMemoryStore.Entry>>()
                        for ((pair, originalDecision) in candidates) {
                            if (pair !in availablePairs) continue
                            val history = getCandles(pair)
                            val candle = history.lastOrNull() ?: continue
                            if ((candle.timestamp / intervalMs) * intervalMs != currentBucket) continue
                            val key = backtestKey(pair, originalDecision.type)
                            if (key !in completedBacktestKeys) continue
                            val cached = backtestMemory.get(pair.name, originalDecision.type.name, timeframe.label, strategyKey) ?: continue
                            val freshDecision = withContext(Dispatchers.Default) {
                                runCatching { luaStrategyEngine.preview(primaryScript, history) }.getOrNull()
                            }
                            if (freshDecision == null || freshDecision.type != originalDecision.type) {
                                BullxDiagnostics.log("PRÉ-SINAL DESCARTADO NA CONFIRMAÇÃO: ${pair.displayName}; condição não permanece válida.")
                                continue
                            }
                            confirmedCandidates.add(Triple(pair, freshDecision, cached))
                        }
                        val rankedCandidates = confirmedCandidates.sortedWith(
                            compareByDescending<Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision, BacktestMemoryStore.Entry>> { it.third.accuracy }
                                .thenByDescending { it.third.trades }
                        )

                        val best = rankedCandidates.firstOrNull()
                        if (best != null) {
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
                                reason = decision.reason + " | Backtest histórico: ${"%.1f".format(java.util.Locale.US, cached.accuracy)}% (${cached.trades} operações; WIN ${cached.wins}/LOSS ${cached.losses}).",
                                expiryMinutes = timeframe.minutes,
                                entryTime = entry,
                                backtestAccuracy = cached.accuracy,
                                backtestTrades = cached.trades
                            )
                            val signalKey = "${signal.pair.name}|${signal.type}|${signal.entryTime}"
                            val expiryMillis = entryEpochMillis + timeframe.minutes * 60_000L
                            synchronized(pendingSignalExpiries) { pendingSignalExpiries[signalKey] = expiryMillis }
                            lastGlobalSignalBucket = currentBucket
                            BullxDiagnostics.log(
                                "SINAL ${timeframe.label} ENVIADO: ${pair.displayName} ${decision.type}; backtest=${"%.1f".format(java.util.Locale.US, cached.accuracy)}%; amostra=${cached.trades}; pré-sinal revalidado no instante da entrega."
                            )
                            emit(signal)
                        } else if (millisToClose <= 2_000L) {
                            signalSentBucket = currentBucket
                            BullxDiagnostics.log("SEM SINAL: nenhum pré-sinal permaneceu válido após confirmação final.")
                        }
                        if (cacheFlushBucket != currentBucket) {
                            backtestMemory.flush()
                            cacheFlushBucket = currentBucket
                        }
                    }

                    // Keep the cache ready for the next cycle without changing the sealed repository backup.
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

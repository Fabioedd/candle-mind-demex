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

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun initializePair(pair: CurrencyPair) {
        if (!bullxConnected) throw IllegalStateException("Conecte-se à Bullx antes de iniciar os sinais.")
        synchronized(candleHistory) {
            candleHistory.getOrPut(pair) { mutableListOf() }
        }
    }

    fun getCandles(pair: CurrencyPair): List<Candle> = synchronized(candleHistory) { candleHistory[pair]?.toList() ?: emptyList() }

    /**
     * Timeframe-specific cycle:
     * - M5: first 4 minutes backtest; during the final 60 seconds scan in descending backtest accuracy and emit immediately on the first valid pre-signal.
     * - M15: first 14 minutes backtest; during the final 60 seconds scan in descending backtest accuracy and emit immediately on the first valid pre-signal.
     * - persist each completed result in the app-private JSON cache and keep the in-memory copy warm.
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
            val completedBacktestKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            fun backtestKey(pair: CurrencyPair, direction: SignalType) = "${pair.name}|${direction.name}"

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
                    val backtestCutoffMs = 60_000L
                    val preSignalStartMs = 60_000L
                    val preSignalEndMs = 0L
                    val inPreSignalWindow = currentBucket != null &&
                        millisToClose <= preSignalStartMs && millisToClose > preSignalEndMs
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
                        backtestBucket = null
                        signalSentBucket = null
                        cacheFlushBucket = null
                        candidateFingerprints.clear()
                        candidates.clear()
                        completedBacktestKeys.clear()
                        BullxDiagnostics.log("NOVO CICLO ${timeframe.label}: memória carregada; iniciando backtests incrementais para os ativos disponíveis.")
                    }

                    // Keep the Lua preview current as candles change. A NONE removes
                    // a previous pre-signal so a stale candidate cannot be sent.
                    if (currentBucket != null && inPreSignalWindow) {
                        // Re-evaluate every live asset on entry and whenever its candle changes,
                        // so the M15 four-minute preview window cannot miss an earlier update.
                        val previewPairs = (changedPairs + availablePairs).distinct()
                        for (pair in previewPairs) {
                            if (pair !in availablePairs) continue
                            val history = getCandles(pair)
                            val activeCandle = history.lastOrNull() ?: continue
                            val pairBucket = (activeCandle.timestamp / intervalMs) * intervalMs
                            if (pairBucket != currentBucket) continue
                            val fingerprint = "${activeCandle.timestamp}:${activeCandle.open}:${activeCandle.high}:${activeCandle.low}:${activeCandle.close}"
                            if (candidateFingerprints[pair] == fingerprint) continue
                            candidateFingerprints[pair] = fingerprint

                            val decision = withContext(Dispatchers.Default) {
                                runCatching { luaStrategyEngine.preview(primaryScript, history) }.getOrNull()
                            }
                            if (decision == null) {
                                candidates.remove(pair)
                            } else {
                                candidates[pair] = decision
                                BullxDiagnostics.log("PRÉ-SINAL ${timeframe.label}: ${pair.displayName} ${decision.type}; aguardando confirmação no corte final.")
                            }
                        }
                    }

                    // Run historical tests for all catalog assets, not just current
                    // pre-signals. Missing/old cache entries are prioritized first.
                    // Each direction has its own result because CALL and PUT accuracy differ.
                    if (currentBucket != null && millisToClose > backtestCutoffMs && backtestBucket != currentBucket) {
                        backtestBucket = currentBucket
                        val testablePairs = availablePairs.filter { pair ->
                            getCandles(pair).lastOrNull()?.let { candle ->
                                (candle.timestamp / intervalMs) * intervalMs == currentBucket
                            } == true
                        }
                        val work = testablePairs.flatMap { pair ->
                            listOf(SignalType.BUY, SignalType.SELL).map { direction ->
                                Triple(pair, direction, backtestMemory.get(pair.name, direction.name, timeframe.label, strategyKey))
                            }
                        }.sortedBy { (_, _, cached) -> cached?.updatedAt ?: 0L }

                        backtestJob = launch(Dispatchers.Default) {
                            val backtestWindowMinutes = if (timeframe == TradingTimeframe.M15) 14 else 4
                            BullxDiagnostics.log("BACKTEST CICLO: ${openPairs.size} ativo(s) catalogados; até ${work.size} testes (CALL/PUT), janela de ${backtestWindowMinutes} minutos.")
                            for ((pair, direction, _) in work) {
                                currentCoroutineContext().ensureActive()
                                val remaining = currentBucket + intervalMs - System.currentTimeMillis()
                                if (remaining <= backtestCutoffMs || !bullxConnected) break
                                val closedHistory = getCandles(pair).dropLast(1)
                                if (closedHistory.size < 321) continue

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
                                                currentBucket + intervalMs - System.currentTimeMillis() > backtestCutoffMs
                                        }
                                    )
                                }
                                val result = backtestOutcome.getOrElse { error ->
                                    BullxDiagnostics.log("ERRO BACKTEST ${pair.displayName} ${direction.name}: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}.")
                                    null
                                }

                                // Count every successfully completed backtest execution, even
                                // when it produced fewer than the minimum trades for ranking.
                                if (backtestOutcome.isSuccess &&
                                    currentBucket + intervalMs - System.currentTimeMillis() > backtestCutoffMs
                                ) {
                                    _completedBacktests.value = _completedBacktests.value + 1
                                    BullxDiagnostics.log("CONTADOR BACKTEST: ${_completedBacktests.value} concluído(s) nesta vela.")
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
                                    BullxDiagnostics.log("BACKTEST SALVO: ${pair.displayName} ${direction.name}; assertividade=${"%.1f".format(java.util.Locale.US, result.accuracy)}%; amostra=${result.trades}.")
                                }
                                yield()
                            }
                            backtestMemory.flush()
                            BullxDiagnostics.log("JANELA DE BACKTEST ENCERRADA: memória atualizada; resultados prontos para a próxima seleção.")
                        }
                    }

                    // Hard cutoff: at 60 seconds remaining no new backtest work may start.
                    if (currentBucket != null && millisToClose in 1L..backtestCutoffMs && backtestBucket == currentBucket) {
                        backtestJob?.cancel()
                    }

                    // During the pre-signal window, inspect only completed backtests and current Lua
                    // pre-signals. There is deliberately no arbitrary 10-candidate cap.
                    if (currentBucket != null && inPreSignalWindow) {
                        val eligibleCount = candidates.count { (pair, decision) ->
                            pair in availablePairs &&
                                backtestKey(pair, decision.type) in completedBacktestKeys &&
                                backtestMemory.get(pair.name, decision.type.name, timeframe.label, strategyKey) != null
                        }
                        if (eligibleCount > 0) {
                            BullxDiagnostics.log("PRÉ-SELEÇÃO: ${eligibleCount} ativo(s) com pré-sinal e backtest concluído; ordenação pela maior assertividade, sem limite fixo de candidatos.")
                        }
                    }

                    // M5: as soon as the first valid pre-signal is found during the
                    // final 60 seconds, deliver it immediately after ranking by accuracy.
                    // M5 and M15: deliver immediately when the first ranked valid pre-signal
                    // is found anywhere in the final 60 seconds of the candle.
                    val deliveryWindow = millisToClose in 1L..60_000L
                    if (currentBucket != null && deliveryWindow && signalSentBucket != currentBucket) {
                        // Rank the already-backtested assets from highest accuracy to lowest.
                        // The first asset in this order with a live Lua pre-signal is selected.
                        val rankedCandidates = candidates.entries.mapNotNull { (pair, decision) ->
                            if (pair !in availablePairs) return@mapNotNull null
                            val candle = getCandles(pair).lastOrNull() ?: return@mapNotNull null
                            if ((candle.timestamp / intervalMs) * intervalMs != currentBucket) return@mapNotNull null
                            if (backtestKey(pair, decision.type) !in completedBacktestKeys) return@mapNotNull null
                            val cached = backtestMemory.get(pair.name, decision.type.name, timeframe.label, strategyKey)
                                ?: return@mapNotNull null
                            if (System.currentTimeMillis() - cached.updatedAt > intervalMs * 3L) return@mapNotNull null
                            Triple(pair, decision, cached)
                        }.sortedWith(
                            compareByDescending<Triple<CurrencyPair, com.codetech.binaryoptionstradingsignalapp.abstraction.domain.LuaDecision, BacktestMemoryStore.Entry>> { it.third.accuracy }
                                .thenByDescending { it.third.trades }
                        )
                        val best = rankedCandidates.firstOrNull()

                        if (best != null) {
                            signalSentBucket = currentBucket
                            BullxDiagnostics.log("PRÉ-SINAL CONFIRMADO: primeiro ativo válido na ordem decrescente de assertividade; entrega imediata com ${if (timeframe == TradingTimeframe.M5) "M5" else "M15"}.")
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
                            BullxDiagnostics.log("MELHOR SINAL ${timeframe.label}: ${pair.displayName} ${decision.type}; backtest=${"%.1f".format(java.util.Locale.US, cached.accuracy)}%; amostra=${cached.trades}; candidatos válidos=${candidates.size}.")
                            emit(signal)
                        } else if (millisToClose <= 2_000L) {
                            signalSentBucket = currentBucket
                            BullxDiagnostics.log("SEM SINAL: terminou a vela sem encontrar pré-sinal Lua válido entre os ativos com backtest concluído.")
                        }
                        // Persist the latest snapshot after the signal decision; all
                        // completed tests have already been committed incrementally.
                        backtestMemory.flush()
                        cacheFlushBucket = currentBucket
                    }

                    // Keep the same file current during the final 20 seconds and
                    // have it ready before the next candle begins.
                    if (currentBucket != null && millisToClose in 1L..20_000L && cacheFlushBucket != currentBucket) {
                        backtestMemory.flush()
                        cacheFlushBucket = currentBucket
                        BullxDiagnostics.log("MEMÓRIA DEMEX: arquivo privado demex/demex_backtest.json atualizado para o próximo ciclo.")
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

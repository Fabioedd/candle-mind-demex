package com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TechnicalIndicators
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.SignalGenerator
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
    private val signalGenerator: SignalGenerator,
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
    @Volatile private var primaryScript: String = LuaStrategyEngine.DEFAULT_SCRIPT
    @Volatile private var primaryScriptEnabled: Boolean = true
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
    private val maxHistorySize = 300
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

    private val minCandlesForSignal = 210
    private val updateIntervalMs = 10_000L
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
     * One global M5 scan: evaluate every currently-open Bullx asset first,
     * then emit only the highest-confidence candidate for that M5 bucket.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorOpenPairs(): Flow<TradingSignal> = flow {
        var lastDigitalCatalogRefresh = 0L
        while (true) {
            try {
                if (!bullxConnected) throw IllegalStateException("Conexão Bullx perdida.")
                val now = System.currentTimeMillis()
                if (now - lastDigitalCatalogRefresh >= digitalCatalogRefreshIntervalMs) {
                    refreshDigitalCatalog()
                    lastDigitalCatalogRefresh = now
                }
                val clockBucket = (now / 300_000L) * 300_000L
                val millisToClose = clockBucket + 300_000L - now
                val availablePairs = openPairs.filter { pair -> hasFreshLiveFeed(pair, now) }
                // The anti-repeat key comes from the latest M5 candle timestamp, not
                // the handset clock. The clock is used only to enforce the final-40s window.
                val latestMarketCandleTime = availablePairs.mapNotNull { pair ->
                    getCandles(pair).lastOrNull()?.timestamp
                }.maxOrNull()
                val candleBucket = latestMarketCandleTime?.let { (it / 300_000L) * 300_000L }
                val currentBucket = candleBucket ?: clockBucket

                // Uma nova entrada pode ser emitida quando não há sinal pendente
                // ou quando todos os sinais ativos estão nos últimos 60 segundos.
                val anotherEntryAllowed = synchronized(pendingSignalExpiries) {
                    pendingSignalExpiries.values.none { expiry -> expiry - now > 60_000L }
                }
                // A janela de análise acompanha os últimos 60 segundos da vela M5.
                if (anotherEntryAllowed && millisToClose in 1L..60_000L && candleBucket != null &&
                    lastGlobalSignalBucket != currentBucket) {
                    val withoutFreshFeed = openPairs.size - availablePairs.size
                    val insufficientHistory = mutableListOf<String>()
                    val rejectionReasons = linkedMapOf<String, Int>()
                    var evaluated = 0
                    BullxDiagnostics.log(
                        "Varredura M5: candleBucket=$currentBucket; faltam ${millisToClose / 1000}s; " +
                            "abertos=${openPairs.size}; feed ao vivo recente=${availablePairs.size}; sem feed recente=$withoutFreshFeed."
                    )
                    val candidates = availablePairs.mapNotNull { pair ->
                        val history = getCandles(pair)
                        if (history.size < minCandlesForSignal) {
                            insufficientHistory += "${pair.name}=${history.size}"
                            null
                        } else {
                            evaluated++
                            runCatching {
                                val decision = luaStrategyEngine.combine(
                                    history, primaryScript, primaryScriptEnabled,
                                    secondaryScript, secondaryScriptEnabled
                                ) { reason ->
                                    rejectionReasons[reason] = (rejectionReasons[reason] ?: 0) + 1
                                    BullxDiagnostics.log("SINAL REJEITADO: ativo=${pair.displayName}; candles=${history.size}; motivo=$reason")
                                } ?: return@runCatching null
                                val indicators = signalGenerator.calculator.calculateIndicators(history)
                                    ?: return@runCatching null
                                val candle = history.last()
                                val recent = history.takeLast(10)
                                val avgBody = recent.map { it.body }.average()
                                val avgRange = recent.map { it.totalRange }.average()
                                val condition = when {
                                    indicators.rsi > 80 || indicators.rsi < 20 -> MarketCondition.EXTREME
                                    indicators.adx < 18 -> MarketCondition.RANGING
                                    avgRange > 0 && avgBody / avgRange < 0.3 -> MarketCondition.CHOPPY
                                    indicators.adx > 25 -> MarketCondition.TRENDING
                                    else -> MarketCondition.RANGING
                                }
                                val nowLocal = LocalDateTime.now()
                                val nextMinute = ((nowLocal.minute / 5) + 1) * 5
                                val entry = nowLocal.withSecond(0).withNano(0).withMinute(0).plusMinutes(nextMinute.toLong())
                                TradingSignal(
                                    pair = pair, type = decision.type, confidence = decision.confidence,
                                    price = candle.close, timestamp = nowLocal, indicators = indicators,
                                    marketCondition = condition, reason = decision.reason,
                                    expiryMinutes = 5, entryTime = entry
                                )
                            }.getOrElse { error ->
                                BullxDiagnostics.log("Falha no script Lua de " + pair.displayName + ": " + (error.message ?: error.javaClass.simpleName))
                                null
                            }
                        }
                    }
                    BullxDiagnostics.log(
                        "Diagnóstico M5: avaliados=$evaluated; histórico insuficiente=${insufficientHistory.size}" +
                            (if (insufficientHistory.isEmpty()) "" else " [${insufficientHistory.take(8).joinToString()}]") +
                            "; bloqueios=${if (rejectionReasons.isEmpty()) "nenhum" else rejectionReasons.entries.joinToString("; ") { "${it.key}: ${it.value}" }}; sinais candidatos=${candidates.size}."
                    )
                    if (candidates.isEmpty()) {
                        BullxDiagnostics.log("CICLO SEM SINAL: nenhum ativo passou pelos filtros Lua. Consulte os motivos SINAL REJEITADO acima.")
                    }

                    val bestSignal = candidates.maxByOrNull { it.confidence }
                    if (bestSignal != null) {
                        val signalKey = "${bestSignal.pair.name}|${bestSignal.type}|${bestSignal.entryTime}"
                        val expiryMillis = bestSignal.entryTime.atZone(java.time.ZoneId.systemDefault())
                            .toInstant().toEpochMilli() + bestSignal.expiryMinutes * 60_000L
                        synchronized(pendingSignalExpiries) {
                            pendingSignalExpiries[signalKey] = expiryMillis
                        }
                        lastGlobalSignalBucket = currentBucket
                        Log.i(
                            tag,
                            "MELHOR SINAL DO CICLO: ${bestSignal.pair.name} ${bestSignal.type} " +
                                "confiança=${bestSignal.confidence}/100 entre ${openPairs.size} ativos abertos"
                        )
                        emit(bestSignal)
                    }
                }
            } catch (e: Exception) {
                Log.e(tag, "Global market scan error", e)
                if (!bullxConnected) throw e
            }
            delay(updateIntervalMs)
        }
    }

    fun getLatestIndicators(pair: CurrencyPair): TechnicalIndicators? {
        val candles = getCandles(pair)
        return if (candles.size >= minCandlesForSignal)
            signalGenerator.calculator.calculateIndicators(candles)
        else null
    }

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

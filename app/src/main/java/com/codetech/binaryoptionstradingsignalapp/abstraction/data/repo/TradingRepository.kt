package com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TechnicalIndicators
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.abstraction.domain.SignalGenerator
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
    private val signalGenerator: SignalGenerator
) {
    private val candleHistory = mutableMapOf<CurrencyPair, MutableList<Candle>>()
    @Volatile private var openPairs: List<CurrencyPair> = emptyList()
    @Volatile private var closedPairs: List<CurrencyPair> = emptyList()
    @Volatile private var pairByAssetCode: Map<String, CurrencyPair> = emptyMap()
    private val lastLiveUpdateByPair = mutableMapOf<CurrencyPair, Long>()
    private val liveFeedMaxAgeMs = 120_000L

    fun getOpenPairs(): List<CurrencyPair> = openPairs
    fun getClosedPairs(): List<CurrencyPair> = closedPairs

    /** Refresh only the Digital-options catalog; no Binary catalog is requested. */
    fun refreshDigitalCatalog() {
        if (bullxConnected) bullxClient?.refreshDigitalCatalog()
    }
    @Volatile private var lastGlobalSignalBucket: Long? = null
    private val maxHistorySize = 300
    @Volatile private var bullxClient: BullxReadOnlyClient? = null
    @Volatile private var bullxConnected = false
    @Volatile private var bullxStatus: BullxReadOnlyClient.Status = BullxReadOnlyClient.Status.DISCONNECTED

    fun getBullxStatus(): BullxReadOnlyClient.Status = bullxStatus

    suspend fun connectBullx(email: String, password: String) {
        BullxDiagnostics.log("Repositório: iniciando conexão e descoberta automática dos ativos disponíveis.")
        disconnectBullx()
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
                val pair = pairByAssetCode[assetCode] ?: return@BullxReadOnlyClient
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
            // Login + WebSocket são suficientes para abrir a tela de análise.
            // Catálogo e candles chegam de forma assíncrona; a varredura M5
            // passa a considerar somente ativos que forem descobertos e tiverem feed vivo.
            bullxConnected = true
            BullxDiagnostics.log("Conexão Bullx estabelecida; aguardando catálogo/candles em segundo plano. A análise M5 continuará ativa e ignorará ativos indisponíveis.")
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
                val currentBucket = (now / 300_000L) * 300_000L
                val millisToClose = currentBucket + 300_000L - now

                // Scan only during the final 40 seconds of the M5 candle. Do not publish until
                // all open assets have been compared for the same scan.
                if (millisToClose in 1L..40_000L && lastGlobalSignalBucket != currentBucket) {
                    val availablePairs = openPairs.filter { pair -> hasFreshLiveFeed(pair, now) }
                    BullxDiagnostics.log("Varredura M5: ${availablePairs.size}/${openPairs.size} ativos com feed ao vivo recente.")
                    val candidates = availablePairs.mapNotNull { pair ->
                        val history = getCandles(pair)
                        if (history.size < minCandlesForSignal) null
                        else signalGenerator.generateSignal(pair, history)
                            ?.takeIf { it.type != SignalType.NONE }
                    }

                    val bestSignal = candidates.maxByOrNull { it.confidence }
                    if (bestSignal != null) {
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

    fun clearHistory() {
        synchronized(candleHistory) { candleHistory.clear() }
        lastGlobalSignalBucket = null
        Log.i(tag, "History cleared")
    }
}

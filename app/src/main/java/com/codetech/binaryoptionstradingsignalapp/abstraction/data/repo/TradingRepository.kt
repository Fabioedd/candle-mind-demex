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
    private val lastSignalBucket = mutableMapOf<CurrencyPair, Long>()
    private val maxHistorySize = 300
    @Volatile private var bullxClient: BullxReadOnlyClient? = null
    @Volatile private var bullxConnected = false
    @Volatile private var bullxStatus: BullxReadOnlyClient.Status = BullxReadOnlyClient.Status.DISCONNECTED

    fun getBullxStatus(): BullxReadOnlyClient.Status = bullxStatus

    suspend fun connectBullx(email: String, password: String, pairs: Set<CurrencyPair>) {
        require(pairs.isNotEmpty()) { "Selecione ao menos um ativo OTC." }
        BullxDiagnostics.log("Repositório: iniciando fluxo de conexão para ${pairs.size} ativo(s).")
        disconnectBullx()
        val firstMarketData = CompletableDeferred<Unit>()
        val client = BullxReadOnlyClient(
            onStatus = { status ->
                BullxDiagnostics.log("Estado do cliente: $status.")
                bullxStatus = status
                if (status == BullxReadOnlyClient.Status.DISCONNECTED ||
                    status == BullxReadOnlyClient.Status.ERROR) bullxConnected = false
            },
            onCandles = { assetCode, received ->
                val pair = runCatching { CurrencyPair.valueOf(assetCode) }.getOrNull() ?: return@BullxReadOnlyClient
                val converted = received.map { item ->
                    Candle(item.open, item.high, item.low, item.close, item.timestampSeconds * 1000L)
                }.sortedBy { it.timestamp }
                if (converted.isNotEmpty() && !firstMarketData.isCompleted) {
                    BullxDiagnostics.log("Primeiros dados reais recebidos: $pair com ${converted.size} candle(s).")
                    firstMarketData.complete(Unit)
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
            }
        )
        bullxClient = client
        try {
            client.connect(email, password, pairs.map { it.name }.toSet())
            BullxDiagnostics.log("Login/WebSocket iniciado; aguardando candles por até 25 segundos.")
            withTimeout(25_000L) { firstMarketData.await() }
            bullxConnected = true
            BullxDiagnostics.log("SUCESSO: feed de candles confirmado; conexão habilitada.")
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
        lastSignalBucket.clear()
    }
    private val minCandlesForSignal = 210
    private val updateIntervalMs = 10_000L
    @Volatile private var minimumConfidence: Int? = 70

    fun setMinimumConfidence(value: Int?) {
        minimumConfidence = value?.coerceIn(0, 100)
    }
    private val tag = "TradingRepo"

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun initializePair(pair: CurrencyPair) {
        if (!bullxConnected) throw IllegalStateException("Conecte-se à Bullx antes de iniciar os sinais.")
        synchronized(candleHistory) {
            candleHistory.getOrPut(pair) { mutableListOf() }
        }
    }

    fun getCandles(pair: CurrencyPair): List<Candle> = synchronized(candleHistory) { candleHistory[pair]?.toList() ?: emptyList() }

    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorPair(pair: CurrencyPair): Flow<TradingSignal> = flow {
        initializePair(pair)
        while (true) {
            try {
                if (!bullxConnected) throw IllegalStateException("Conexão Bullx perdida.")
                val history = synchronized(candleHistory) { candleHistory[pair]?.toList().orEmpty() }
                if (history.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val currentBucket = (now / 300_000L) * 300_000L
                    val millisToClose = currentBucket + 300_000L - now
                    val alreadySignalled = lastSignalBucket[pair] == currentBucket

                    // Prepare/confirm a new signal only during the final 60 seconds of this M5 candle.
                    // This check must work with either simulator or a future real market feed.
                    if (millisToClose in 1L..60_000L &&
                        !alreadySignalled && history.size >= minCandlesForSignal
                    ) {
                        val signal = signalGenerator.generateSignal(pair, history, minimumConfidence)
                        if (signal != null && signal.type != SignalType.NONE &&
                            (minimumConfidence == null || signal.confidence >= minimumConfidence!!)
                        ) {
                            lastSignalBucket[pair] = currentBucket
                            Log.i(tag, "SIGNAL: ${pair.name} ${signal.type} score=${signal.confidence}/100")
                            emit(signal)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(tag, "Monitoring error for ${pair.name}", e)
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
        lastSignalBucket.clear()
        Log.i(tag, "History cleared")
    }
}

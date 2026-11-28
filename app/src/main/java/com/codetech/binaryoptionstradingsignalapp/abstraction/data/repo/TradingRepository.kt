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
import com.codetech.binaryoptionstradingsignalapp.abstraction.simulator.MarketDataSimulator
import kotlinx.coroutines.delay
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
    private val minCandlesForSignal = 210
    private val updateIntervalMs = 10_000L
    // The current project remains in simulator mode until a documented live broker feed is integrated.
    private var useSimulator: Boolean = true
    @Volatile private var minimumConfidence: Int? = 70

    fun setMinimumConfidence(value: Int?) {
        minimumConfidence = value?.coerceIn(0, 100)
    }
    private val tag = "TradingRepo"

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun initializePair(pair: CurrencyPair) {
        if (candleHistory.containsKey(pair)) return
        if (useSimulator) {
            candleHistory[pair] = simulator.generateHistoricalCandles(pair, 250).toMutableList()
            Log.i(tag, "SIMULATOR: initialized ${pair.name} with 250 M5 candles")
        } else {
            try {
                val candles = apiService.fetchTimeSeries(pair = pair, interval = "5min")
                candleHistory[pair] = candles.sortedBy { it.timestamp }.takeLast(maxHistorySize).toMutableList()
            } catch (e: Exception) {
                Log.e(tag, "API initialization failed for ${pair.name}", e)
                candleHistory[pair] = mutableListOf()
            }
        }
    }

    fun getCandles(pair: CurrencyPair): List<Candle> = candleHistory[pair]?.toList() ?: emptyList()

    @RequiresApi(Build.VERSION_CODES.O)
    fun monitorPair(pair: CurrencyPair): Flow<TradingSignal> = flow {
        initializePair(pair)
        while (true) {
            try {
                val history = candleHistory[pair] ?: mutableListOf()
                val updates = if (useSimulator) {
                    if (history.isEmpty()) emptyList()
                    else listOf(simulator.generateNextCandle(pair, history.last()))
                } else {
                    apiService.fetchTimeSeries(pair, "5min")
                }

                if (updates.isNotEmpty()) {
                    for (candle in updates.sortedBy { it.timestamp }) {
                        val last = history.lastOrNull()
                        when {
                            last == null || candle.timestamp > last.timestamp -> history.add(candle)
                            candle.timestamp == last.timestamp -> history[history.lastIndex] = candle
                        }
                    }
                    while (history.size > maxHistorySize) history.removeAt(0)
                    candleHistory[pair] = history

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
        candleHistory.clear()
        lastSignalBucket.clear()
        Log.i(tag, "History cleared")
    }
}

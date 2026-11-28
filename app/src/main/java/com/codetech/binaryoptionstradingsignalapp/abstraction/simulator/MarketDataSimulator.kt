package com.codetech.binaryoptionstradingsignalapp.abstraction.simulator

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.CurrencyPair
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class MarketDataSimulator {
    private val basePrice = mapOf(
        CurrencyPair.EURUSD_OTC to 1.0850,
        CurrencyPair.GBPUSD_OTC to 1.2650,
        CurrencyPair.USDJPY_OTC to 148.50,
        CurrencyPair.AUDUSD_OTC to 0.6650,
        CurrencyPair.USDCAD_OTC to 1.3550,
        CurrencyPair.USDCHF_OTC to 0.8750,
        CurrencyPair.NZDUSD_OTC to 0.6150,
        CurrencyPair.EURJPY_OTC to 161.50
    )
    private val volatility = 0.00012
    private var candleCounter = 0

    fun generateHistoricalCandles(pair: CurrencyPair, count: Int): List<Candle> {
        val candles = mutableListOf<Candle>()
        var price = basePrice[pair] ?: 1.0
        val currentBucket = (System.currentTimeMillis() / 300_000L) * 300_000L
        for (i in 0 until count) {
            val timestamp = currentBucket - ((count - i) * 300_000L)
            val trend = sin(i * 0.07) * volatility * 0.35
            val open = price
            val close = open * (1.0 + Random.nextDouble(-volatility, volatility) + trend)
            val spread = max(abs(close - open) * Random.nextDouble(0.15, 0.55), open * volatility * 0.08)
            candles += Candle(
                open = open,
                high = max(open, close) + spread * 0.35,
                low = min(open, close) - spread * 0.35,
                close = close,
                timestamp = timestamp,
                volume = Random.nextDouble(100.0, 1000.0)
            )
            price = close
        }
        return candles
    }

    // Updates the active M5 candle until the next five-minute bucket begins.
    fun generateNextCandle(pair: CurrencyPair, previousCandle: Candle): Candle {
        candleCounter++
        val nowBucket = (System.currentTimeMillis() / 300_000L) * 300_000L
        val sameBucket = previousCandle.timestamp == nowBucket
        val open = if (sameBucket) previousCandle.open else previousCandle.close
        val previousClose = previousCandle.close
        val trend = sin(candleCounter * 0.11) * volatility * 0.18
        val close = previousClose * (1.0 + Random.nextDouble(-volatility, volatility) + trend)
        val excursion = max(abs(close - open) * Random.nextDouble(0.15, 0.6), open * volatility * 0.04)
        val high = if (sameBucket) max(previousCandle.high, max(open, close) + excursion * 0.25)
            else max(open, close) + excursion * 0.25
        val low = if (sameBucket) min(previousCandle.low, min(open, close) - excursion * 0.25)
            else min(open, close) - excursion * 0.25
        return Candle(
            open = open,
            high = high,
            low = low,
            close = close,
            timestamp = nowBucket,
            volume = previousCandle.volume + Random.nextDouble(1.0, 20.0)
        )
    }
}

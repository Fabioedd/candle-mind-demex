package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TechnicalIndicators
import kotlin.math.abs
import kotlin.math.max

class IndicatorsCalculator {
    fun calculateEMA(prices: List<Double>, period: Int): Double {
        if (prices.isEmpty()) return 0.0
        if (prices.size < period) return prices.last()
        val multiplier = 2.0 / (period + 1)
        var value = prices.take(period).average()
        for (i in period until prices.size) value = (prices[i] - value) * multiplier + value
        return value
    }

    fun calculateRSI(prices: List<Double>, period: Int = 14): Double {
        if (prices.size < period + 1) return 50.0
        val changes = (1 until prices.size).map { prices[it] - prices[it - 1] }
        var avgGain = 0.0
        var avgLoss = 0.0
        for (i in 0 until period) {
            if (changes[i] > 0) avgGain += changes[i] else avgLoss += abs(changes[i])
        }
        avgGain /= period
        avgLoss /= period
        for (i in period until changes.size) {
            val change = changes[i]
            avgGain = (avgGain * (period - 1) + max(change, 0.0)) / period
            avgLoss = (avgLoss * (period - 1) + max(-change, 0.0)) / period
        }
        if (avgLoss == 0.0) return 100.0
        val rs = avgGain / avgLoss
        return 100.0 - (100.0 / (1.0 + rs))
    }

    fun calculateADX(candles: List<Candle>, period: Int = 14): Double {
        if (candles.size < period + 1) return 0.0
        val trList = mutableListOf<Double>()
        val plusDMList = mutableListOf<Double>()
        val minusDMList = mutableListOf<Double>()
        for (i in 1 until candles.size) {
            val current = candles[i]
            val previous = candles[i - 1]
            trList += max(current.high - current.low,
                max(abs(current.high - previous.close), abs(current.low - previous.close)))
            val highDiff = current.high - previous.high
            val lowDiff = previous.low - current.low
            plusDMList += if (highDiff > lowDiff && highDiff > 0) highDiff else 0.0
            minusDMList += if (lowDiff > highDiff && lowDiff > 0) lowDiff else 0.0
        }
        if (trList.size < period) return 0.0
        var smoothTr = trList.take(period).average()
        var smoothPlus = plusDMList.take(period).average()
        var smoothMinus = minusDMList.take(period).average()
        for (i in period until trList.size) {
            smoothTr = (smoothTr * (period - 1) + trList[i]) / period
            smoothPlus = (smoothPlus * (period - 1) + plusDMList[i]) / period
            smoothMinus = (smoothMinus * (period - 1) + minusDMList[i]) / period
        }
        if (smoothTr == 0.0) return 0.0
        val plusDI = smoothPlus / smoothTr * 100.0
        val minusDI = smoothMinus / smoothTr * 100.0
        val sum = plusDI + minusDI
        return if (sum > 0.0) abs(plusDI - minusDI) / sum * 100.0 else 0.0
    }

    fun calculateEMASlope(ema: List<Double>): Double {
        if (ema.size < 2) return 0.0
        val recent = ema.takeLast(5)
        val n = recent.size
        val xMean = (n - 1) / 2.0
        val yMean = recent.average()
        var numerator = 0.0
        var denominator = 0.0
        for (i in 0 until n) {
            numerator += (i - xMean) * (recent[i] - yMean)
            denominator += (i - xMean) * (i - xMean)
        }
        return if (denominator != 0.0) numerator / denominator else 0.0
    }

    fun calculateIndicators(candles: List<Candle>): TechnicalIndicators? {
        if (candles.size < 210) return null
        val closePrices = candles.map { it.close }
        val recentEma9 = closePrices.indices.toList().takeLast(20).map { index ->
            calculateEMA(closePrices.take(index + 1), 9)
        }
        return TechnicalIndicators(
            ema9 = calculateEMA(closePrices, 9),
            ema20 = calculateEMA(closePrices, 20),
            rsi = calculateRSI(closePrices, 14),
            adx = calculateADX(candles, 14),
            emaSlope = calculateEMASlope(recentEma9),
            ema50 = calculateEMA(closePrices, 50),
            ema200 = calculateEMA(closePrices, 200)
        )
    }
}

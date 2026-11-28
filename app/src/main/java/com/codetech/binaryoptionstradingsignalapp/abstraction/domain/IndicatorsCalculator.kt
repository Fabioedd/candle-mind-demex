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

    /**
     * ADX using the classic Wilder method:
     * - Wilder-smoothed True Range and directional movement
     * - DX calculated for each candle
     * - ADX seeded with the first period DX values and Wilder-smoothed afterwards
     */
    fun calculateADX(candles: List<Candle>, period: Int = 14): Double {
        if (period <= 0 || candles.size < (period * 2) + 1) return 0.0

        val trueRanges = mutableListOf<Double>()
        val plusDM = mutableListOf<Double>()
        val minusDM = mutableListOf<Double>()

        for (i in 1 until candles.size) {
            val current = candles[i]
            val previous = candles[i - 1]
            val upMove = current.high - previous.high
            val downMove = previous.low - current.low

            trueRanges += max(
                current.high - current.low,
                max(abs(current.high - previous.close), abs(current.low - previous.close))
            )
            plusDM += if (upMove > downMove && upMove > 0.0) upMove else 0.0
            minusDM += if (downMove > upMove && downMove > 0.0) downMove else 0.0
        }

        if (trueRanges.size < period * 2) return 0.0

        var smoothedTR = trueRanges.take(period).sum()
        var smoothedPlusDM = plusDM.take(period).sum()
        var smoothedMinusDM = minusDM.take(period).sum()
        val dxValues = mutableListOf<Double>()

        fun appendCurrentDX() {
            if (smoothedTR <= 0.0) {
                dxValues += 0.0
            } else {
                val plusDI = 100.0 * smoothedPlusDM / smoothedTR
                val minusDI = 100.0 * smoothedMinusDM / smoothedTR
                val diSum = plusDI + minusDI
                dxValues += if (diSum > 0.0) 100.0 * abs(plusDI - minusDI) / diSum else 0.0
            }
        }

        // First DX comes directly from the initial 14-period Wilder sums.
        appendCurrentDX()
        for (i in period until trueRanges.size) {
            smoothedTR = smoothedTR - (smoothedTR / period) + trueRanges[i]
            smoothedPlusDM = smoothedPlusDM - (smoothedPlusDM / period) + plusDM[i]
            smoothedMinusDM = smoothedMinusDM - (smoothedMinusDM / period) + minusDM[i]
            appendCurrentDX()
        }

        if (dxValues.size < period) return 0.0

        var adx = dxValues.take(period).average()
        for (i in period until dxValues.size) {
            adx = ((adx * (period - 1)) + dxValues[i]) / period
        }
        return adx.coerceIn(0.0, 100.0)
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

package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import android.os.Build
import androidx.annotation.RequiresApi
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TechnicalIndicators
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.CurrencyPair
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.MarketCondition
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import java.time.LocalDateTime
import kotlin.math.abs

class SignalGenerator(
    val calculator: IndicatorsCalculator = IndicatorsCalculator()
) {
    companion object { const val MIN_CONFIDENCE = 70 }

    @RequiresApi(Build.VERSION_CODES.O)
    fun generateSignal(pair: CurrencyPair, candles: List<Candle>, minConfidence: Int? = MIN_CONFIDENCE): TradingSignal? {
        if (candles.size < 210) return null
        val candle = candles.last()
        val indicators = calculator.calculateIndicators(candles) ?: return null
        val condition = assessMarketCondition(candles, indicators)

        // Hard safety checks only. Trend strength and momentum are scored below rather
        // than being stacked as mandatory gates (the old logic filtered almost everything).
        if (!candle.hasGoodQuality() || indicators.rsi !in 20.0..80.0 || indicators.adx < 34.0) {
            return noSignal(pair, candle, indicators, condition, "Qualidade da vela, RSI extremo ou ADX14 abaixo de 34")
        }

        val buyTrend = indicators.ema50 > indicators.ema200 && candle.close > indicators.ema200
        val sellTrend = indicators.ema50 < indicators.ema200 && candle.close < indicators.ema200

        // The slow EMA defines direction. EMA9/20, RSI and slope add confluence,
        // but are not all required simultaneously.
        val signalType = when {
            buyTrend && candle.isBullish -> SignalType.BUY
            sellTrend && !candle.isBullish -> SignalType.SELL
            else -> SignalType.NONE
        }
        if (signalType == SignalType.NONE) {
            return noSignal(pair, candle, indicators, condition, "Tendencia principal ou direção da vela sem confirmação")
        }

        val confidence = calculateConfidence(indicators, candle, signalType)
        if (minConfidence != null && confidence < minConfidence) {
            return noSignal(pair, candle, indicators, condition, "Confluencia tecnica abaixo de $minConfidence/100")
        }
        val now = LocalDateTime.now()
        return TradingSignal(
            pair = pair,
            type = signalType,
            confidence = confidence,
            price = candle.close,
            timestamp = now,
            indicators = indicators,
            marketCondition = condition,
            reason = generateReason(signalType, indicators, confidence),
            expiryMinutes = 5,
            entryTime = nextM5Boundary(now)
        )
    }

    private fun nextM5Boundary(time: LocalDateTime): LocalDateTime {
        val nextMinute = ((time.minute / 5) + 1) * 5
        return time.withSecond(0).withNano(0).withMinute(0).plusMinutes(nextMinute.toLong())
    }

    private fun noSignal(pair: CurrencyPair, candle: Candle, indicators: TechnicalIndicators,
        condition: MarketCondition, reason: String) = TradingSignal(
        pair = pair, type = SignalType.NONE, confidence = 0, price = candle.close,
        timestamp = LocalDateTime.now(), indicators = indicators,
        marketCondition = condition, reason = reason
    )

    private fun assessMarketCondition(candles: List<Candle>, indicators: TechnicalIndicators): MarketCondition {
        if (indicators.rsi > 80 || indicators.rsi < 20) return MarketCondition.EXTREME
        if (indicators.adx < 18) return MarketCondition.RANGING
        val recent = candles.takeLast(10)
        val avgBody = recent.map { it.body }.average()
        val avgRange = recent.map { it.totalRange }.average()
        if (avgRange > 0 && avgBody / avgRange < 0.3) return MarketCondition.CHOPPY
        return if (indicators.adx > 25) MarketCondition.TRENDING else MarketCondition.RANGING
    }

    // This is a confluence score, NOT a measured probability of winning.
    private fun calculateConfidence(indicators: TechnicalIndicators, candle: Candle, signal: SignalType): Int {
        val buy = signal == SignalType.BUY
        var score = 0
        val trendAligned = if (buy) indicators.ema50 > indicators.ema200 else indicators.ema50 < indicators.ema200
        val fastAligned = if (buy) indicators.ema9 > indicators.ema20 else indicators.ema9 < indicators.ema20
        val priceAligned = if (buy) candle.close > indicators.ema9 else candle.close < indicators.ema9
        val slopeAligned = if (buy) indicators.emaSlope > 0 else indicators.emaSlope < 0
        val rsiOptimal = if (buy) indicators.rsi in 50.0..68.0 else indicators.rsi in 32.0..50.0

        if (trendAligned) score += 25
        if (fastAligned) score += 15
        if (priceAligned) score += 10
        score += when {
            rsiOptimal -> 15
            indicators.rsi in 35.0..75.0 -> 10
            else -> 5
        }
        // ADX >= 34 is already a mandatory gate; reward stronger trends here.
        score += when {
            indicators.adx >= 40 -> 15
            indicators.adx >= 34 -> 12
            else -> 0
        }
        if (candle.hasGoodQuality()) score += 10
        if ((buy && candle.isBullish) || (!buy && !candle.isBullish)) score += 5
        if (slopeAligned) score += 5
        return score.coerceIn(0, 100)
    }

    private fun generateReason(signal: SignalType, indicators: TechnicalIndicators, confidence: Int): String {
        val direction = if (signal == SignalType.BUY) "COMPRA" else "VENDA"
        return "$direction | Confluencia tecnica: $confidence/100 | EMA50/200 alinhadas | " +
            "RSI: ${indicators.rsi.toInt()} | ADX: ${indicators.adx.toInt()}"
    }
}
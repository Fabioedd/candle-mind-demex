package com.codetech.binaryoptionstradingsignalapp.abstraction.data.model

import android.os.Build
import androidx.annotation.RequiresApi
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.CurrencyPair
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.MarketCondition
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.TradingTimeframe
import java.time.LocalDateTime

// Trading Signal
data class TradingSignal(
    val pair: CurrencyPair,
    val type: SignalType,
    val confidence: Int, // 0-100
    val price: Double,
    val timestamp: LocalDateTime,
    val strategyPanel: StrategyPanelData?,
    val marketCondition: MarketCondition,
    val reason: String,
    val timeframe: TradingTimeframe = TradingTimeframe.M5,
    val expiryMinutes: Int = timeframe.minutes,
    val entryTime: LocalDateTime = timestamp.withSecond(0).withNano(0)
        .withMinute(0).plusMinutes(((timestamp.minute / timeframe.minutes) + 1) * timeframe.minutes.toLong()),
    val backtestAccuracy: Double? = null,
    val backtestTrades: Int = 0
) {
    @RequiresApi(Build.VERSION_CODES.O)
    fun isValid(): Boolean {
        val now = LocalDateTime.now()
        return entryTime.plusMinutes(expiryMinutes.toLong()) > now && type != SignalType.NONE
    }
}
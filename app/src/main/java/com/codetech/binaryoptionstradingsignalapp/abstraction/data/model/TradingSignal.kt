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
    val expiryMinutes: Int = 5,
    val entryTime: LocalDateTime = timestamp.withSecond(0).withNano(0)
        .withMinute(0).plusMinutes(((timestamp.minute / expiryMinutes) + 1) * expiryMinutes.toLong()),
    val backtestAccuracy: Double? = null,
    val backtestTrades: Int = 0,
    val backtestWins: Int = 0,
    val backtestLosses: Int = 0,
    /** Resultado da operação simulada: null enquanto ainda não foi apurado. */
    val isWin: Boolean? = null
) {
    val timeframe: TradingTimeframe get() = TradingTimeframe.M5

    @RequiresApi(Build.VERSION_CODES.O)
    fun isValid(): Boolean {
        val now = LocalDateTime.now()
        return entryTime.plusMinutes(expiryMinutes.toLong()) > now && type != SignalType.NONE
    }
}
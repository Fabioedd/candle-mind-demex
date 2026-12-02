package com.codetech.binaryoptionstradingsignalapp.abstraction.enums

enum class TradingTimeframe(
    val label: String,
    val minutes: Int,
    val candleSeconds: Int
) {
    M5("M5", 5, 300),
    M15("M15", 15, 900);

    val intervalMillis: Long get() = candleSeconds * 1_000L
}

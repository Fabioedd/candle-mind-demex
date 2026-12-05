package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import javax.inject.Inject

/**
 * Thin compatibility adapter. All pre-signal rules and price probing execute
 * inside the user's selected Python strategy runtime, never in Kotlin.
 */
class PreSignalDetector @Inject constructor(
    private val pythonStrategyEngine: PythonStrategyEngine
) {
    fun detect(
        script: String,
        candles: List<Candle>,
        onRejected: (String) -> Unit = {}
    ): StrategyDecision? = pythonStrategyEngine.detectPreSignal(script, candles, onRejected)
}

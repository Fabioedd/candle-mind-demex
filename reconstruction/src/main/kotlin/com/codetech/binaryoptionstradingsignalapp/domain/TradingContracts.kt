package com.codetech.binaryoptionstradingsignalapp.domain

/**
 * Contratos de domínio recuperados da inspeção do APK 12v.
 * Os tempos são epoch millis; os candles devem estar ordenados cronologicamente.
 */
data class Candle(
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val timestamp: Long,
    val asset: String = ""
) {
    init {
        require(open.isFinite() && high.isFinite() && low.isFinite() && close.isFinite())
        require(high >= low)
        require(high >= maxOf(open, close))
        require(low <= minOf(open, close))
    }
}

enum class SignalDirection { CALL, PUT, NONE }

data class StrategyDecision(
    val direction: SignalDirection,
    val confidence: Int? = null,
    val reason: String? = null
) {
    init { require(confidence == null || confidence in 0..100) }
}

data class StrategyPanelItem(
    val name: String,
    val value: String,
    val color: String? = null
)

data class StrategyPanelData(val items: List<StrategyPanelItem> = emptyList())

data class StrategyExecution(
    val decision: StrategyDecision,
    val panel: StrategyPanelData = StrategyPanelData(),
    val scriptName: String
)

data class SignalRecord(
    val asset: String,
    val direction: SignalDirection,
    val createdAt: Long,
    val expiryAt: Long,
    val confidence: Int? = null,
    val script1: StrategyDecision? = null,
    val script2: StrategyDecision? = null,
    val result: TradeResult = TradeResult.PENDING
) {
    init {
        require(asset.isNotBlank())
        require(expiryAt > createdAt)
        require(direction != SignalDirection.NONE)
    }
}

enum class TradeResult { PENDING, WIN, LOSS, DRAW, CANCELLED }

/** Resultado da avaliação conjunta dos dois slots de estratégia. */
sealed interface ConfluenceResult {
    data class Confirmed(val direction: SignalDirection) : ConfluenceResult
    data class Disagreement(
        val first: SignalDirection,
        val second: SignalDirection
    ) : ConfluenceResult
    data object NoSignal : ConfluenceResult
}

object StrategyConfluence {
    fun combine(
        first: StrategyDecision?,
        second: StrategyDecision?,
        requireBoth: Boolean
    ): ConfluenceResult {
        val a = first?.direction?.takeIf { it != SignalDirection.NONE }
        val b = second?.direction?.takeIf { it != SignalDirection.NONE }

        if (requireBoth) {
            if (a == null || b == null) return ConfluenceResult.NoSignal
            return if (a == b) ConfluenceResult.Confirmed(a)
            else ConfluenceResult.Disagreement(a, b)
        }

        if (a != null && b != null) {
            return if (a == b) ConfluenceResult.Confirmed(a)
            else ConfluenceResult.Disagreement(a, b)
        }
        return (a ?: b)?.let(ConfluenceResult::Confirmed)
            ?: ConfluenceResult.NoSignal
    }
}

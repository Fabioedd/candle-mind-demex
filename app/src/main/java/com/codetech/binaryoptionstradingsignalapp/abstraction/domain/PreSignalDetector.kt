package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import javax.inject.Inject
import kotlin.math.abs

/**
 * Native APK pre-signal recognition.
 *
 * The detector owns anticipation. Python is used only as the strategy calculator:
 * it receives the real or simulated candles and returns CALL, PUT or NONE.
 * No Python preview/pre-signal function is consulted.
 *
 * A candidate is accepted only when the configured strategy produces a
 * directional result within 20% of the recent average candle range.
 * This is a proximity estimate, not a guarantee of the future candle close.
 */
class PreSignalDetector @Inject constructor(
    private val pythonStrategyEngine: PythonStrategyEngine
) {
    fun detect(
        script: String,
        candles: List<Candle>,
        onRejected: (String) -> Unit = {}
    ): PythonDecision? {
        if (script.isBlank() || candles.size < 3) return null

        val actual = try {
            pythonStrategyEngine.analyze(script, candles, onRejected)
        } catch (error: Exception) {
            onRejected("ERRO NO SCRIPT PYTHON: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}")
            null
        }
        if (actual != null) return actual

        val current = candles.last()
        if (!current.close.isFinite() || current.close <= 0.0) return null

        val recentRanges = candles.takeLast(21).dropLast(1)
            .map { it.totalRange }
            .filter { it.isFinite() && it > 0.0 }
        val averageRange = recentRanges.average().takeIf { it.isFinite() && it > 0.0 }
            ?: current.totalRange.takeIf { it.isFinite() && it > 0.0 }
            ?: return null

        val maxDistance = averageRange * 0.20
        if (!maxDistance.isFinite() || maxDistance <= 0.0) return null

        val candidates = mutableListOf<Pair<Double, PythonDecision>>()
        for (step in -2..2) {
            if (step == 0) continue
            val simulatedClose = current.close + maxDistance * step / 2.0
            if (!simulatedClose.isFinite() || simulatedClose <= 0.0) continue

            val simulatedCandle = current.copy(
                close = simulatedClose,
                high = maxOf(current.high, current.open, simulatedClose),
                low = minOf(current.low, current.open, simulatedClose)
            )
            val simulatedCandles = candles.toMutableList().also {
                it[it.lastIndex] = simulatedCandle
            }
            val decision = try {
                pythonStrategyEngine.analyze(script, simulatedCandles)
            } catch (error: Exception) {
                onRejected("ERRO NO PRÉ-SINAL PYTHON: ${error.javaClass.simpleName}: ${error.message ?: "sem detalhes"}")
                null
            } ?: continue

            candidates += abs(simulatedClose - current.close) to decision
        }

        val nearest = candidates.minByOrNull { it.first } ?: return null
        val distancePercent = nearest.first / averageRange * 100.0
        return nearest.second.copy(
            reason = "Pré-sinal reconhecido pelo APK: o gatilho e os filtros da estratégia ficam alcançáveis a " +
                String.format(java.util.Locale.US, "%.1f%%", distancePercent) +
                " da faixa média da vela. " + nearest.second.reason
        )
    }
}

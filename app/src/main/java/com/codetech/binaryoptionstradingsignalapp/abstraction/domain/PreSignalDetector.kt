package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxDiagnostics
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
    ): StrategyDecision? {
        if (script.isBlank() || candles.size < 3) return null

        // A estratégia recebe no máximo os 210 candles mais recentes:
        // até 209 fechados anteriores e o candle M5 em formação.
        val analysisCandles = candles.takeLast(210)
        val actual = try {
            pythonStrategyEngine.analyze(script, analysisCandles, onRejected)
        } catch (error: Exception) {
            val message = "Falha na execução do script Python: " +
                (error.message ?: error.javaClass.simpleName)
            BullxDiagnostics.log(message)
            onRejected(message)
            return null
        }
        if (actual != null) return actual

        val current = analysisCandles.last()
        if (!current.close.isFinite() || current.close <= 0.0) return null

        val recentRanges = analysisCandles.takeLast(21).dropLast(1)
            .map { it.totalRange }
            .filter { it.isFinite() && it > 0.0 }
        val averageRange = recentRanges.average().takeIf { it.isFinite() && it > 0.0 }
            ?: current.totalRange.takeIf { it.isFinite() && it > 0.0 }
            ?: return null

        val maxDistance = averageRange * 0.20
        if (!maxDistance.isFinite() || maxDistance <= 0.0) return null

        val candidates = mutableListOf<Pair<Double, StrategyDecision>>()
        for (step in -2..2) {
            if (step == 0) continue
            val simulatedClose = current.close + maxDistance * step / 2.0
            if (!simulatedClose.isFinite() || simulatedClose <= 0.0) continue

            val simulatedCandle = current.copy(
                close = simulatedClose,
                high = maxOf(current.high, current.open, simulatedClose),
                low = minOf(current.low, current.open, simulatedClose)
            )
            val simulatedCandles = analysisCandles.toMutableList().also {
                it[it.lastIndex] = simulatedCandle
            }
            val decision = try {
                pythonStrategyEngine.analyze(script, simulatedCandles)
            } catch (error: Exception) {
                val message = "Falha na execução do script Python durante o pré-sinal: " +
                    (error.message ?: error.javaClass.simpleName)
                BullxDiagnostics.log(message)
                onRejected(message)
                return null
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

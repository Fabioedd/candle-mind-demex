package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.StrategyPanelData
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.StrategyPanelItem
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxDiagnostics

data class StrategyDecision(
    val type: SignalType,
    val confidence: Int,
    val reason: String,
    val panel: StrategyPanelData?
)

data class StrategyBacktest(
    val wins: Int,
    val losses: Int
) {
    val trades: Int get() = wins + losses
    val accuracy: Double get() = if (trades == 0) 0.0 else wins * 100.0 / trades
}

/**
 * Executes user-provided Python strategy code inside the Android process using Chaquopy.
 * Kotlin remains responsible for market data, pre-signal detection, backtesting cadence,
 * ranking, signal delivery and Telegram.
 */
@Singleton
class PythonStrategyEngine @Inject constructor(
    @ApplicationContext context: Context
) {
    private val appContext = context.applicationContext

    companion object {
        private const val MAX_SCRIPT_LENGTH = 50_000
        private const val MAX_CANDLES = 500
        private val pythonLock = Any()
    }

    private fun python(): Python = synchronized(pythonLock) {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(appContext))
        }
        Python.getInstance()
    }

    private fun toCandleJson(candles: List<Candle>): String {
        val array = JSONArray()
        candles.takeLast(MAX_CANDLES).forEach { candle ->
            array.put(JSONObject().apply {
                put("open", candle.open)
                put("high", candle.high)
                put("low", candle.low)
                put("close", candle.close)
                put("timestamp", candle.timestamp)
                put("volume", candle.volume)
            })
        }
        return array.toString()
    }

    private fun readPanel(value: JSONObject?, fallbackName: String): StrategyPanelData? {
        if (value == null) return null
        val name = value.optString("name", fallbackName).ifBlank { fallbackName }
        val indicators = mutableListOf<StrategyPanelItem>()
        val indicatorArray = value.optJSONArray("indicators") ?: JSONArray()
        for (index in 0 until minOf(indicatorArray.length(), 100)) {
            val item = indicatorArray.optJSONObject(index) ?: continue
            val period = item.optString("period", "")
            val rawValue = item.opt("value")
            val displayValue = if (rawValue == null || rawValue == JSONObject.NULL) "—" else rawValue.toString()
            val detail = item.optString(
                "detail",
                if (period.isNotBlank()) "Período " + period else ""
            )
            indicators += StrategyPanelItem(
                item.optString("name", "Indicador " + (index + 1)),
                displayValue,
                detail
            )
        }
        val rulesArray = value.optJSONArray("rules") ?: JSONArray()
        val rules = buildList {
            for (index in 0 until minOf(rulesArray.length(), 100)) {
                val item = rulesArray.opt(index)
                if (item != null && item != JSONObject.NULL) add(item.toString())
            }
        }
        return StrategyPanelData(
            strategyName = name,
            scriptNames = listOf(name),
            indicators = indicators,
            rules = rules,
            status = value.optString("status", "Valores calculados pelo script Python")
        )
    }

    private data class Execution(
        val decision: StrategyDecision,
        val panel: StrategyPanelData?
    )

    private fun execute(
        script: String,
        candles: List<Candle>,
        onRejected: (String) -> Unit,
        preferPreview: Boolean = false
    ): Execution {
        require(script.isNotBlank()) { "O script Python está vazio." }
        require(script.length <= MAX_SCRIPT_LENGTH) { "O script Python excede 50 KB." }
        require(candles.isNotEmpty()) { "Nenhum candle foi enviado ao script Python." }

        val envelope = try {
            python().getModule("demex_runtime")
                .callAttr("execute_script", script, toCandleJson(candles), preferPreview)
                .toString()
                .let(::JSONObject)
        } catch (error: Exception) {
            val detail = error.message ?: error.javaClass.simpleName
            throw IllegalArgumentException("Falha ao executar o script Python: " + detail, error)
        }

        val result = envelope.optJSONObject("result")
            ?: throw IllegalArgumentException("A função Python precisa retornar um dicionário com o campo 'signal'.")
        val fallbackName = envelope.optString("name", "Script Python").ifBlank { "Script Python" }
        val rawSignal = result.optString("signal", "NONE").uppercase()
        val type = when (rawSignal) {
            "CALL", "BUY", "COMPRA" -> SignalType.BUY
            "PUT", "SELL", "VENDA" -> SignalType.SELL
            else -> SignalType.NONE
        }
        val rejectionReason = result.optString("reason", "O script retornou NONE sem informar o motivo.")
        if (type == SignalType.NONE) onRejected(rejectionReason)

        val panel = readPanel(envelope.optJSONObject("panel"), fallbackName)
            ?: StrategyPanelData(
                strategyName = fallbackName,
                scriptNames = listOf(fallbackName),
                indicators = emptyList(),
                rules = emptyList(),
                status = "O script não exportou panel(candles); nenhum indicador fixo será exibido."
            )
        val confidence = result.optDouble("confidence", 70.0)
            .takeIf { it.isFinite() && it > 0.0 }
            ?.toInt()
            ?.coerceIn(1, 100) ?: 70
        val reason = result.optString("reason", "Sinal calculado pelo script Python")
        return Execution(StrategyDecision(type, confidence, reason, panel), panel)
    }

    fun analyze(
        script: String,
        candles: List<Candle>,
        onRejected: (String) -> Unit = {}
    ): StrategyDecision? {
        val execution = execute(script, candles, onRejected)
        return execution.decision.takeIf { it.type != SignalType.NONE }
    }

    /** Optional strategy preview. Native APK pre-signal detection does not depend on this function. */
    fun preview(
        script: String,
        candles: List<Candle>,
        onRejected: (String) -> Unit = {}
    ): StrategyDecision? {
        val execution = execute(script, candles, onRejected, preferPreview = true)
        return execution.decision.takeIf { it.type != SignalType.NONE }
    }

    /**
     * Replays the same Python strategy on closed historical candles.
     * A decision on candle i is settled against candle i+1, matching one-candle expiry.
     */
    fun backtest(
        closedCandles: List<Candle>,
        targetType: SignalType,
        primaryScript: String,
        primaryEnabled: Boolean,
        secondaryScript: String,
        secondaryEnabled: Boolean,
        minimumTrades: Int = 20,
        maximumSamples: Int = 120,
        shouldContinue: () -> Boolean = { true }
    ): StrategyBacktest? {
        if (targetType == SignalType.NONE || maximumSamples <= 0 ||
            closedCandles.size < 100 + maximumSamples + 1
        ) return null

        val ordered = closedCandles.sortedBy { it.timestamp }
        val firstIndex = ordered.size - maximumSamples - 1
        var wins = 0
        var losses = 0

        for (index in firstIndex until ordered.lastIndex) {
            if (!shouldContinue()) return null
            val decision = try {
                combine(
                    candles = ordered.subList(0, index + 1),
                    primaryScript = primaryScript,
                    primaryEnabled = primaryEnabled,
                    secondaryScript = secondaryScript,
                    secondaryEnabled = secondaryEnabled
                )
            } catch (error: Exception) {
                BullxDiagnostics.log(
                    "ERRO EXECUTANDO SCRIPT PYTHON NO BACKTEST: " +
                        (error.message ?: error.javaClass.simpleName)
                )
                return null
            } ?: continue

            if (decision.type != targetType) continue
            val expiryCandle = ordered[index + 1]
            val isWin = when (targetType) {
                SignalType.BUY -> expiryCandle.close > expiryCandle.open
                SignalType.SELL -> expiryCandle.close < expiryCandle.open
                SignalType.NONE -> false
            }
            if (isWin) wins++ else losses++
        }

        val result = StrategyBacktest(wins, losses)
        return result.takeIf { it.trades >= minimumTrades }
    }

    fun inspect(script: String, candles: List<Candle>): StrategyPanelData? {
        if (script.isBlank()) return null
        return execute(script, candles, onRejected = {}).panel
    }

    fun combine(
        candles: List<Candle>,
        primaryScript: String,
        primaryEnabled: Boolean,
        secondaryScript: String,
        secondaryEnabled: Boolean,
        onRejected: (String) -> Unit = {}
    ): StrategyDecision? {
        if (!primaryEnabled && !secondaryEnabled) {
            onRejected("Nenhum script está ativado.")
            return null
        }
        val first = if (primaryEnabled) analyze(primaryScript, candles) {
            onRejected("Script principal: " + it)
        } ?: return null else null
        val second = if (secondaryEnabled) analyze(secondaryScript, candles) {
            onRejected("Script secundário: " + it)
        } ?: return null else null

        if (first != null && second != null && first.type != second.type) {
            onRejected("Os scripts discordam: principal=" + first.type + "; secundário=" + second.type + ".")
            return null
        }
        val selected = first ?: second ?: return null
        val panels = listOfNotNull(first?.panel, second?.panel)
        val mergedPanel = when (panels.size) {
            0 -> null
            1 -> panels.first()
            else -> StrategyPanelData(
                strategyName = "Script principal + secundário",
                scriptNames = panels.flatMap { it.scriptNames },
                indicators = panels.flatMap { it.indicators },
                rules = panels.flatMap { it.rules },
                status = "Painel combinado dos scripts ativos"
            )
        }
        val confidence = if (first != null && second != null) minOf(first.confidence, second.confidence) else selected.confidence
        val reason = if (first != null && second != null) {
            "Os dois scripts confirmaram o sinal | " + first.reason + " | " + second.reason
        } else selected.reason
        return selected.copy(confidence = confidence, reason = reason, panel = mergedPanel)
    }

    fun inspectConfigured(
        candles: List<Candle>,
        primaryScript: String,
        primaryEnabled: Boolean,
        secondaryScript: String,
        secondaryEnabled: Boolean
    ): StrategyPanelData? {
        val panels = buildList {
            if (primaryEnabled) inspect(primaryScript, candles)?.let { add(it) }
            if (secondaryEnabled) inspect(secondaryScript, candles)?.let { add(it) }
        }
        return when (panels.size) {
            0 -> null
            1 -> panels.first()
            else -> StrategyPanelData(
                "Script principal + secundário",
                panels.flatMap { it.scriptNames },
                panels.flatMap { it.indicators },
                panels.flatMap { it.rules },
                "Painel combinado dos scripts ativos"
            )
        }
    }
}

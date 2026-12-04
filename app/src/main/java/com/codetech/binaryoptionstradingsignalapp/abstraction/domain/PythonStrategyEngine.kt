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
import kotlin.math.min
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
 * Executes user-supplied Python strategies inside the APK using Chaquopy.
 * Strategy contract: def analyze(candles: list[dict]) -> dict.
 * Pre-signal anticipation remains native to the APK.
 */
@Singleton
class PythonStrategyEngine @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object { private val executionLock = Any() }

    private fun pythonModule() = synchronized(executionLock) {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        Python.getInstance().getModule("demex_runtime")
    }

    private fun candlesJson(candles: List<Candle>): String {
        val array = JSONArray()
        candles.takeLast(500).forEach { candle ->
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

    private fun execute(script: String, candles: List<Candle>): JSONObject {
        require(script.isNotBlank()) { "O script Python está vazio." }
        require(script.length <= 50_000) { "O script Python excede 50 KB." }
        require(candles.isNotEmpty()) { "Não há candles para analisar." }
        return synchronized(executionLock) {
            val result = pythonModule().callAttr("execute_strategy", script, candlesJson(candles))
            JSONObject(result.toString())
        }
    }

    private fun readPanel(payload: JSONObject, fallbackName: String): StrategyPanelData? {
        val value = payload.optJSONObject("panel") ?: return StrategyPanelData(
            strategyName = fallbackName,
            scriptNames = listOf(fallbackName),
            indicators = emptyList(),
            rules = emptyList(),
            status = "O script Python não exportou panel(candles); nenhum indicador fixo será exibido"
        )
        val indicators = mutableListOf<StrategyPanelItem>()
        val indicatorArray = value.optJSONArray("indicators") ?: JSONArray()
        for (index in 0 until min(indicatorArray.length(), 100)) {
            val item = indicatorArray.optJSONObject(index) ?: continue
            indicators += StrategyPanelItem(
                name = item.optString("name", "Indicador ${index + 1}"),
                value = item.opt("value")?.toString()?.takeUnless { it == "null" } ?: "—",
                detail = item.optString("detail", item.optString("period", ""))
            )
        }
        val rules = mutableListOf<String>()
        val rulesArray = value.optJSONArray("rules") ?: JSONArray()
        for (index in 0 until min(rulesArray.length(), 100)) {
            rulesArray.optString(index).takeIf { it.isNotBlank() }?.let(rules::add)
        }
        return StrategyPanelData(
            strategyName = value.optString("name", fallbackName),
            scriptNames = listOf(value.optString("name", fallbackName)),
            indicators = indicators,
            rules = rules,
            status = value.optString("status", "Dados fornecidos pelo script Python")
        )
    }

    fun validate(script: String) {
        require(script.isNotBlank()) { "O script Python está vazio." }
        require(script.length <= 50_000) { "O script Python excede 50 KB." }
        synchronized(executionLock) {
            pythonModule().callAttr("validate_strategy", script)
        }
    }

    fun analyze(
        script: String,
        candles: List<Candle>,
        onRejected: (String) -> Unit = {}
    ): StrategyDecision? {
        val payload = execute(script, candles)
        val result = payload.optJSONObject("result")
            ?: throw IllegalArgumentException("analyze(candles) precisa retornar um dicionário Python.")
        val raw = result.optString("signal", "NONE").uppercase()
        val type = when (raw) {
            "CALL", "BUY", "COMPRA" -> SignalType.BUY
            "PUT", "SELL", "VENDA" -> SignalType.SELL
            else -> SignalType.NONE
        }
        val reason = result.optString("reason", "Script retornou NONE sem explicar o motivo.")
        if (type == SignalType.NONE) onRejected(reason)
        val fallbackName = payload.optString("name", "Script Python").ifBlank { "Script Python" }
        val panel = readPanel(payload, fallbackName)
        val confidence = result.optInt("confidence", 70).coerceIn(1, 100)
        return StrategyDecision(type, confidence, reason, panel).takeIf { it.type != SignalType.NONE }
    }

    fun inspect(script: String, candles: List<Candle>): StrategyPanelData? {
        if (script.isBlank() || candles.isEmpty()) return null
        return runCatching {
            val payload = execute(script, candles)
            readPanel(payload, payload.optString("name", "Script Python"))
        }.getOrNull()
    }

    fun inspectConfigured(
        candles: List<Candle>,
        primaryScript: String,
        primaryEnabled: Boolean,
        secondaryScript: String = "",
        secondaryEnabled: Boolean = false
    ): StrategyPanelData? {
        if (!primaryEnabled) return null
        return inspect(primaryScript, candles)
    }

    /**
     * Replays the exact Python strategy on closed candles. A decision at candle i
     * is settled on candle i+1, matching the app's one-candle expiry backtest.
     */
    fun backtest(
        closedCandles: List<Candle>,
        targetType: SignalType,
        script: String,
        minimumTrades: Int = 20,
        maximumSamples: Int = 120,
        shouldContinue: () -> Boolean = { true }
    ): StrategyBacktest? {
        if (targetType == SignalType.NONE || script.isBlank() ||
            closedCandles.size < 100 + maximumSamples + 1
        ) return null
        val ordered = closedCandles.sortedBy { it.timestamp }
        val firstIndex = ordered.size - maximumSamples - 1
        var wins = 0
        var losses = 0
        for (index in firstIndex until ordered.lastIndex) {
            if (!shouldContinue()) return null
            val decision = try {
                analyze(script, ordered.subList(0, index + 1))
            } catch (error: Exception) {
                BullxDiagnostics.log(
                    "ERRO EXECUTANDO SCRIPT PYTHON NO BACKTEST: " +
                        (error.message ?: error.javaClass.simpleName)
                )
                return null
            } ?: continue
            if (decision.type != targetType) continue
            val expiry = ordered[index + 1]
            val isWin = when (targetType) {
                SignalType.BUY -> expiry.close > expiry.open
                SignalType.SELL -> expiry.close < expiry.open
                SignalType.NONE -> false
            }
            if (isWin) wins++ else losses++
        }
        return StrategyBacktest(wins, losses).takeIf { it.trades >= minimumTrades }
    }
}

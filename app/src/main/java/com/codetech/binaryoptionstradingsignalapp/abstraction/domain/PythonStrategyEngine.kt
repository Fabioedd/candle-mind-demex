package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import android.content.Context
import com.chaquo.python.AndroidPlatform
import com.chaquo.python.Python
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.StrategyPanelData
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.StrategyPanelItem
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import org.json.JSONArray
import org.json.JSONObject

data class PythonDecision(
    val type: SignalType,
    val confidence: Int,
    val reason: String,
    val panel: StrategyPanelData?
)

data class StrategyBacktest(val wins: Int, val losses: Int) {
    val trades: Int get() = wins + losses
    val accuracy: Double get() = if (trades == 0) 0.0 else wins * 100.0 / trades
}

/** Runs the user's Python strategy in-process. APK owns pre-signal timing and delivery. */
class PythonStrategyEngine(context: Context) {
    private val appContext = context.applicationContext
    private val runtimeLock = Any()

    private fun module() = synchronized(runtimeLock) {
        if (!Python.isStarted()) Python.start(AndroidPlatform(appContext))
        Python.getInstance().getModule("demex_engine")
    }

    private fun candlesJson(candles: List<Candle>): String {
        val array = JSONArray()
        candles.takeLast(500).forEach { c ->
            array.put(JSONObject().put("open", c.open).put("high", c.high)
                .put("low", c.low).put("close", c.close)
                .put("timestamp", c.timestamp).put("volume", c.volume))
        }
        return array.toString()
    }

    private fun panel(value: JSONObject?, fallback: String): StrategyPanelData? {
        if (value == null) return null
        val name = value.optString("name", fallback).ifBlank { fallback }
        val indicators = mutableListOf<StrategyPanelItem>()
        val items = value.optJSONArray("indicators") ?: JSONArray()
        for (i in 0 until minOf(items.length(), 100)) {
            val item = items.optJSONObject(i) ?: continue
            indicators += StrategyPanelItem(item.optString("name", "Indicador ${i + 1}"),
                item.opt("value")?.toString() ?: "—",
                item.optString("detail", item.optString("period", "")))
        }
        val rules = mutableListOf<String>()
        val rawRules = value.optJSONArray("rules") ?: JSONArray()
        for (i in 0 until minOf(rawRules.length(), 100)) rules += rawRules.optString(i)
        return StrategyPanelData(name, listOf(name), indicators, rules,
            value.optString("status", "Dados fornecidos pelo script Python"))
    }

    private fun execute(script: String, candles: List<Candle>): PythonDecision {
        require(script.isNotBlank()) { "O script Python está vazio." }
        require(script.length <= 50_000) { "O script Python excede 50 KB." }
        val json = module().callAttr("analyze_json", script, candlesJson(candles)).toString()
        val result = JSONObject(json)
        val type = when (result.optString("signal", "NONE").uppercase()) {
            "CALL", "BUY", "COMPRA" -> SignalType.BUY
            "PUT", "SELL", "VENDA" -> SignalType.SELL
            else -> SignalType.NONE
        }
        val name = result.optString("name", "Estratégia Python")
        return PythonDecision(type, result.optInt("confidence", 70).coerceIn(1, 100),
            result.optString("reason", "Resultado calculado pelo script Python."),
            panel(result.optJSONObject("panel"), name))
    }

    fun analyze(script: String, candles: List<Candle>, onRejected: (String) -> Unit = {}): PythonDecision? {
        val decision = execute(script, candles)
        if (decision.type == SignalType.NONE) {
            onRejected(decision.reason)
            return null
        }
        return decision
    }

    fun preview(script: String, candles: List<Candle>, onRejected: (String) -> Unit = {}) =
        analyze(script, candles, onRejected)

    fun backtest(
        closedCandles: List<Candle>,
        targetType: SignalType,
        primaryScript: String,
        primaryEnabled: Boolean,
        secondaryScript: String,
        secondaryEnabled: Boolean,
        minimumTrades: Int = 10,
        maximumSamples: Int = 120,
        shouldContinue: () -> Boolean = { true }
    ): StrategyBacktest? {
        if (!shouldContinue() || targetType == SignalType.NONE || !primaryEnabled) return null
        if (closedCandles.size < 100 + maximumSamples + 1) return null
        // One bridge call runs the full historical replay in Python; script bytecode is cached.
        val result = JSONObject(module().callAttr("backtest_json", primaryScript,
            candlesJson(closedCandles.sortedBy { it.timestamp }),
            if (targetType == SignalType.BUY) "CALL" else "PUT",
            minimumTrades, maximumSamples).toString())
        if (!shouldContinue() || result.optBoolean("insufficient", false)) return null
        return StrategyBacktest(result.optInt("wins"), result.optInt("losses"))
            .takeIf { it.trades >= minimumTrades }
    }

    fun inspect(script: String, candles: List<Candle>): StrategyPanelData? =
        if (script.isBlank() || candles.isEmpty()) null else runCatching { execute(script, candles).panel }.getOrNull()

    fun combine(
        candles: List<Candle>, primaryScript: String, primaryEnabled: Boolean,
        secondaryScript: String, secondaryEnabled: Boolean,
        onRejected: (String) -> Unit = {}
    ): PythonDecision? {
        if (!primaryEnabled) {
            onRejected("Nenhum script Python está ativado.")
            return null
        }
        return analyze(primaryScript, candles, onRejected)
    }

    fun inspectConfigured(
        candles: List<Candle>, primaryScript: String, primaryEnabled: Boolean,
        secondaryScript: String, secondaryEnabled: Boolean
    ): StrategyPanelData? = if (primaryEnabled) inspect(primaryScript, candles) else null
}

package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import org.luaj.vm2.Globals
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.lib.jse.JsePlatform

data class LuaDecision(val type: SignalType, val confidence: Int, val reason: String)

class LuaStrategyEngine {
    companion object {
        // Sem estratégia embutida: o APK executa somente scripts fornecidos pelo usuário.
        const val DEFAULT_SCRIPT = ""
    }

    fun analyze(script: String, candles: List<Candle>, onRejected: (String) -> Unit = {}): LuaDecision? {
        require(script.isNotBlank()) { "O script Lua está vazio." }
        require(script.length <= 50_000) { "O script Lua excede 50 KB." }
        val globals: Globals = JsePlatform.standardGlobals()
        globals.set("io", LuaValue.NIL)
        globals.set("os", LuaValue.NIL)
        globals.set("luajava", LuaValue.NIL)
        globals.set("package", LuaValue.NIL)
        globals.set("debug", LuaValue.NIL)
        val candleTable = LuaTable()
        candles.takeLast(210).forEachIndexed { index, candle ->
            val item = LuaTable()
            item.set("open", LuaValue.valueOf(candle.open))
            item.set("high", LuaValue.valueOf(candle.high))
            item.set("low", LuaValue.valueOf(candle.low))
            item.set("close", LuaValue.valueOf(candle.close))
            item.set("timestamp", LuaValue.valueOf(candle.timestamp.toDouble()))
            candleTable.set(index + 1, item)
        }
        val returned = globals.load(script, "demex-strategy").call()
        val moduleFunction = if (returned.istable()) returned.get("analyze") else LuaValue.NIL
        val analyze = if (moduleFunction.isfunction()) moduleFunction else globals.get("analyze")
        require(analyze.isfunction()) {
            "O script deve retornar uma tabela com analyze(candles) ou declarar function analyze(candles)."
        }
        val result = analyze.call(candleTable)
        require(result.istable()) { "analyze(candles) precisa retornar uma tabela." }
        val raw = result.get("signal").optjstring("NONE").uppercase()
        val type = when (raw) {
            "CALL", "BUY", "COMPRA" -> SignalType.BUY
            "PUT", "SELL", "VENDA" -> SignalType.SELL
            else -> SignalType.NONE
        }
        val rejectionReason = result.get("reason").optjstring("Script retornou NONE sem explicar o motivo.")
        if (type == SignalType.NONE) {
            onRejected(rejectionReason)
            return null
        }
        // Confidence is optional for custom scripts. If omitted, keep the
        // script's CALL/PUT decision and use a neutral score for display.
        val confidence = result.get("confidence").optint(70).takeIf { it > 0 }?.coerceIn(1, 100) ?: 70
        return LuaDecision(type, confidence, result.get("reason").optjstring("Sinal confirmado pelo script Lua"))
    }

    fun combine(candles: List<Candle>, primaryScript: String, primaryEnabled: Boolean,
        secondaryScript: String, secondaryEnabled: Boolean,
        onRejected: (String) -> Unit = {}): LuaDecision? {
        if (!primaryEnabled && !secondaryEnabled) {
            onRejected("Nenhum script está ativado.")
            return null
        }
        val first = if (primaryEnabled) analyze(primaryScript, candles) {
            onRejected("Script 1: $it")
        } ?: return null else null
        val second = if (secondaryEnabled) analyze(secondaryScript, candles) {
            onRejected("Script 2: $it")
        } ?: return null else null
        if (first != null && second != null && first.type != second.type) {
            onRejected("Scripts discordam: Script 1=${first.type}; Script 2=${second.type}.")
            return null
        }
        val selected = first ?: second ?: return null
        val confidence = if (first != null && second != null) minOf(first.confidence, second.confidence) else selected.confidence
        val reason = if (first != null && second != null)
            "Script 1 + Script 2 confirmaram ${if (selected.type == SignalType.BUY) "CALL" else "PUT"} | ${first.reason} | ${second.reason}"
        else selected.reason
        return selected.copy(confidence = confidence, reason = reason)
    }
}

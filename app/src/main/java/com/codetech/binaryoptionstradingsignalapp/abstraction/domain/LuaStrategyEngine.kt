package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.StrategyPanelData
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.StrategyPanelItem
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import org.luaj.vm2.Globals
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.lib.jse.JsePlatform

data class LuaDecision(
    val type: SignalType,
    val confidence: Int,
    val reason: String,
    val panel: StrategyPanelData?,
    val isPreSignal: Boolean = false,
    val stage: String = "SIGNAL",
    val trigger: String = "",
    val eventId: String = ""
)

data class StrategyBacktest(
    val wins: Int,
    val losses: Int
) {
    val trades: Int get() = wins + losses
    val accuracy: Double get() = if (trades == 0) 0.0 else wins * 100.0 / trades
}

class LuaStrategyEngine {
    companion object {
        const val DEFAULT_SCRIPT = ""
    }

    private data class Execution(
        val decision: LuaDecision,
        val panel: StrategyPanelData?
    )

    private fun toCandleTable(candles: List<Candle>): LuaTable {
        val table = LuaTable()
        candles.takeLast(500).forEachIndexed { index, candle ->
            val item = LuaTable()
            item.set("open", LuaValue.valueOf(candle.open))
            item.set("high", LuaValue.valueOf(candle.high))
            item.set("low", LuaValue.valueOf(candle.low))
            item.set("close", LuaValue.valueOf(candle.close))
            item.set("timestamp", LuaValue.valueOf(candle.timestamp.toDouble()))
            table.set(index + 1, item)
        }
        return table
    }

    private fun readPanel(value: LuaValue, fallbackName: String): StrategyPanelData? {
        if (!value.istable()) return null
        val name = value.get("name").optjstring(fallbackName)
        val indicators = mutableListOf<StrategyPanelItem>()
        val indicatorTable = value.get("indicators")
        if (indicatorTable.istable()) {
            var index = 1
            while (!indicatorTable.get(index).isnil() && index <= 100) {
                val item = indicatorTable.get(index)
                if (item.istable()) {
                    val label = item.get("name").optjstring("Indicador $index")
                    val period = item.get("period").optjstring("")
                    val rawValue = item.get("value")
                    val displayValue = if (rawValue.isnil()) "—" else rawValue.tojstring()
                    val detail = item.get("detail").optjstring(
                        if (period.isNotBlank()) "Período $period" else ""
                    )
                    indicators += StrategyPanelItem(label, displayValue, detail)
                }
                index++
            }
        }
        val rules = mutableListOf<String>()
        val rulesTable = value.get("rules")
        if (rulesTable.istable()) {
            var index = 1
            while (!rulesTable.get(index).isnil() && index <= 100) {
                rules += rulesTable.get(index).tojstring()
                index++
            }
        }
        val status = value.get("status").optjstring("Dados fornecidos pelo script Lua")
        return StrategyPanelData(name, listOf(name), indicators, rules, status)
    }

    private fun execute(
        script: String,
        candles: List<Candle>,
        onRejected: (String) -> Unit
    ): Execution {
        require(script.isNotBlank()) { "O script Lua está vazio." }
        require(script.length <= 50_000) { "O script Lua excede 50 KB." }
        val globals: Globals = JsePlatform.standardGlobals()
        globals.set("io", LuaValue.NIL)
        globals.set("os", LuaValue.NIL)
        globals.set("luajava", LuaValue.NIL)
        globals.set("package", LuaValue.NIL)
        globals.set("debug", LuaValue.NIL)

        val candleTable = toCandleTable(candles)
        val returned = globals.load(script, "demex-strategy").call()
        val module = if (returned.istable()) returned else LuaValue.NIL
        val moduleFunction = if (module.istable()) module.get("analyze") else LuaValue.NIL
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
        if (type == SignalType.NONE) onRejected(rejectionReason)

        val fallbackName = if (module.istable()) {
            module.get("NAME").optjstring(
                module.get("VERSION").optjstring("Script Lua")
            )
        } else "Script Lua"

        // Contrato do painel: module.panel(candles) ou module.getPanelData(candles).
        // Também aceita result.panel quando o script prefere devolver tudo em analyze().
        val panelFunction = if (module.istable()) {
            val first = module.get("panel")
            if (first.isfunction()) first else module.get("getPanelData")
        } else LuaValue.NIL
        val panelValue = when {
            panelFunction.isfunction() -> runCatching { panelFunction.call(candleTable) }.getOrNull() ?: LuaValue.NIL
            result.get("panel").istable() -> result.get("panel")
            module.get("metadata").istable() -> module.get("metadata")
            else -> LuaValue.NIL
        }
        val panel = readPanel(panelValue, fallbackName) ?: StrategyPanelData(
            strategyName = fallbackName,
            scriptNames = listOf(fallbackName),
            indicators = emptyList(),
            rules = emptyList(),
            status = "O script não exportou panel(candles); nenhum indicador fixo será exibido"
        )

        val confidence = result.get("confidence").optint(70).takeIf { it > 0 }?.coerceIn(1, 100) ?: 70
        val reason = result.get("reason").optjstring("Pré-sinal identificado pelo script Lua")
        val declaredStage = result.get("stage").optjstring("SIGNAL").uppercase()
        val trigger = result.get("trigger").optjstring("")
        val eventId = result.get("event_id").optjstring("")

        // Universal intrabar anticipation:
        // Lua strategies are evaluated against the latest live candle. Any CALL/PUT
        // they return during the pre-signal window is treated as a provisional candidate,
        // even when the script uses the older contract and does not export PRE_SIGNAL.
        // Explicit metadata remains available for scripts that provide richer context.
        val isPreSignal = type != SignalType.NONE
        val stage = if (isPreSignal) "PRE_SIGNAL" else declaredStage
        return Execution(
            LuaDecision(type, confidence, reason, panel, isPreSignal, stage, trigger, eventId),
            panel
        )
    }

    fun analyze(script: String, candles: List<Candle>, onRejected: (String) -> Unit = {}): LuaDecision? {
        val execution = execute(script, candles, onRejected)
        return execution.decision.takeIf { it.type != SignalType.NONE }
    }


    /**
     * Replays the exact configured Lua strategy on closed historical M5 candles.
     * A decision made at candle i is settled on candle i+1, matching one-candle
     * (five-minute) expiry. Only historical signals in the current candidate's
     * direction are counted. The forming candle must never be passed here.
     */
    fun backtest(
        closedCandles: List<Candle>,
        targetType: SignalType,
        primaryScript: String,
        primaryEnabled: Boolean,
        secondaryScript: String,
        secondaryEnabled: Boolean,
        minimumTrades: Int = 20,
        maximumSamples: Int = 120
    ): StrategyBacktest? {
        if (targetType == SignalType.NONE || closedCandles.size < 202) return null
        val ordered = closedCandles.sortedBy { it.timestamp }
        val firstIndex = maxOf(200, ordered.size - maximumSamples - 1)
        var wins = 0
        var losses = 0

        for (index in firstIndex until ordered.lastIndex) {
            val decision = runCatching {
                combine(
                    candles = ordered.subList(0, index + 1),
                    primaryScript = primaryScript,
                    primaryEnabled = primaryEnabled,
                    secondaryScript = secondaryScript,
                    secondaryEnabled = secondaryEnabled
                )
            }.getOrNull() ?: continue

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
        return runCatching { execute(script, candles) {}.panel }.getOrNull()
    }

    fun combine(
        candles: List<Candle>,
        primaryScript: String,
        primaryEnabled: Boolean,
        secondaryScript: String,
        secondaryEnabled: Boolean,
        onRejected: (String) -> Unit = {}
    ): LuaDecision? {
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
        val panels = listOfNotNull(first?.panel, second?.panel)
        val mergedPanel = when (panels.size) {
            0 -> null
            1 -> panels.first()
            else -> StrategyPanelData(
                strategyName = "Script 1 + Script 2",
                scriptNames = panels.flatMap { it.scriptNames },
                indicators = panels.flatMap { it.indicators },
                rules = panels.flatMap { it.rules },
                status = "Os dois scripts ativos forneceram os dados do painel"
            )
        }
        val confidence = if (first != null && second != null) minOf(first.confidence, second.confidence) else selected.confidence
        val reason = if (first != null && second != null)
            "Script 1 + Script 2 confirmaram ${if (selected.type == SignalType.BUY) "CALL" else "PUT"} | ${first.reason} | ${second.reason}"
        else selected.reason
        return selected.copy(
            confidence = confidence,
            reason = reason,
            panel = mergedPanel,
            isPreSignal = (first?.isPreSignal ?: true) && (second?.isPreSignal ?: true),
            stage = if ((first?.isPreSignal ?: true) && (second?.isPreSignal ?: true)) "PRE_SIGNAL" else selected.stage,
            trigger = listOfNotNull(first?.trigger?.takeIf { it.isNotBlank() }, second?.trigger?.takeIf { it.isNotBlank() }).joinToString(" + "),
            eventId = listOfNotNull(first?.eventId?.takeIf { it.isNotBlank() }, second?.eventId?.takeIf { it.isNotBlank() }).joinToString("|")
        )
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
                "Script 1 + Script 2",
                panels.flatMap { it.scriptNames },
                panels.flatMap { it.indicators },
                panels.flatMap { it.rules },
                "Painel combinado dos dois scripts ativos"
            )
        }
    }
}

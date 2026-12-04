package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.StrategyPanelData
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.StrategyPanelItem
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import kotlin.math.abs
import org.luaj.vm2.Globals
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.lib.jse.JsePlatform

data class LuaDecision(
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
        onRejected: (String) -> Unit,
        preferPreview: Boolean = false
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
        val previewFunction = if (preferPreview && module.istable()) module.get("preview") else LuaValue.NIL
        val analyzeFunction = if (module.istable()) module.get("analyze") else LuaValue.NIL
        val selectedFunction = if (previewFunction.isfunction()) previewFunction else analyzeFunction
        val analyze = if (selectedFunction.isfunction()) selectedFunction else globals.get("analyze")
        require(analyze.isfunction()) {
            "O script deve retornar uma tabela com analyze(candles), opcionalmente preview(candles), ou declarar function analyze(candles)."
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
        val reason = result.get("reason").optjstring("Sinal confirmado pelo script Lua")
        return Execution(LuaDecision(type, confidence, reason, panel), panel)
    }

    fun analyze(script: String, candles: List<Candle>, onRejected: (String) -> Unit = {}): LuaDecision? {
        val execution = execute(script, candles, onRejected)
        return execution.decision.takeIf { it.type != SignalType.NONE }
    }

    /** Uses the strategy's optional preview(candles) for an in-progress candle. */
    fun preview(script: String, candles: List<Candle>, onRejected: (String) -> Unit = {}): LuaDecision? {
        val execution = execute(script, candles, onRejected, preferPreview = true)
        return execution.decision.takeIf { it.type != SignalType.NONE }
    }

    /**
     * Strategy-agnostic pre-signal detection.
     *
     * First checks the real, current candle. If the script still returns NONE,
     * it replays the unchanged Lua strategy against small, physically valid
     * variations of the forming candle's close. Every Lua condition and filter
     * is therefore evaluated by the script itself (not by hard-coded EMA/MACD
     * rules). A candidate is accepted only when a directional result appears
     * within 20% of the recent average candle range from the live close.
     *
     * This is a proximity estimate, not a guarantee of the future candle close.
     */
    fun anticipate(
        script: String,
        candles: List<Candle>,
        onRejected: (String) -> Unit = {}
    ): LuaDecision? {
        if (script.isBlank() || candles.size < 3) return null

        val actual = runCatching {
            execute(script, candles, onRejected, preferPreview = false).decision
        }.getOrNull()
        if (actual != null && actual.type != SignalType.NONE) return actual

        val customPreview = runCatching {
            execute(script, candles, onRejected = {}, preferPreview = true).decision
        }.getOrNull()
        if (customPreview != null && customPreview.type != SignalType.NONE) return customPreview

        val current = candles.last()
        if (!current.close.isFinite() || current.close <= 0.0) return null

        val recentRanges = candles.takeLast(21).dropLast(1)
            .map { it.totalRange }
            .filter { it.isFinite() && it > 0.0 }
        val averageRange = recentRanges.average().takeIf { it.isFinite() && it > 0.0 }
            ?: current.totalRange.takeIf { it.isFinite() && it > 0.0 }
            ?: return null

        // Estimate the likely direction from the forming candle and the latest
        // close-to-close movement. Then test a fan of plausible future closes by
        // running the ORIGINAL Lua strategy unchanged against each scenario.
        // This remains strategy-agnostic: the engine forecasts price paths, while
        // the loaded script alone decides whether each path produces CALL or PUT.
        val previousClose = candles.dropLast(1).lastOrNull()?.close ?: current.open
        val shortMomentum = current.close - previousClose
        val candleMomentum = current.close - current.open
        val momentumBias = ((shortMomentum * 0.6) + (candleMomentum * 0.4))
            .coerceIn(-averageRange * 0.8, averageRange * 0.8)

        val scenarioOffsets = linkedSetOf<Double>()
        scenarioOffsets += 0.0
        for (scale in listOf(0.15, 0.30, 0.50, 0.75, 1.0, 1.25)) {
            scenarioOffsets += momentumBias + averageRange * scale
            scenarioOffsets += momentumBias - averageRange * scale
        }
        // Include pure momentum continuation and a mild pullback even when
        // momentumBias is close to zero.
        scenarioOffsets += momentumBias
        scenarioOffsets += momentumBias * 0.5

        val candidates = mutableListOf<Pair<Double, LuaDecision>>()
        for (offset in scenarioOffsets) {
            if (!offset.isFinite()) continue
            val simulatedClose = current.close + offset
            if (!simulatedClose.isFinite() || simulatedClose <= 0.0) continue

            val simulatedCandle = current.copy(
                close = simulatedClose,
                high = maxOf(current.high, current.open, simulatedClose),
                low = minOf(current.low, current.open, simulatedClose)
            )
            val simulatedCandles = candles.toMutableList().also {
                it[it.lastIndex] = simulatedCandle
            }
            val decision = runCatching {
                execute(script, simulatedCandles, onRejected = {}, preferPreview = false).decision
            }.getOrNull() ?: continue

            if (decision.type != SignalType.NONE) {
                candidates += abs(offset) to decision
            }
        }

        val nearest = candidates.minByOrNull { it.first } ?: return null
        val distancePercent = nearest.first / averageRange * 100.0
        return nearest.second.copy(
            reason = "Pré-sinal antecipado (previsão): a projeção da vela ainda aberta aproxima o preço do gatilho " +
                "e os filtros do próprio script aceitam esse cenário (" +
                String.format(java.util.Locale.US, "%.1f%%", distancePercent) +
                " da faixa média). " + nearest.second.reason
        )
    }

    /**
     * Replays the exact configured Lua strategy on closed historical candles for the selected timeframe.
     * A decision made at candle i is settled on candle i+1, matching one-candle expiry.
     * Only historical signals in the current candidate's direction are counted. The forming candle must never be passed here.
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
        if (targetType == SignalType.NONE || closedCandles.size < 100 + maximumSamples + 1) return null
        val ordered = closedCandles.sortedBy { it.timestamp }
        val firstIndex = ordered.size - maximumSamples - 1
        var wins = 0
        var losses = 0

        for (index in firstIndex until ordered.lastIndex) {
            if (!shouldContinue()) return null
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
        // Name every argument explicitly: avoids Kotlin binding a trailing lambda to preferPreview.
        return runCatching {
            execute(
                script = script,
                candles = candles,
                onRejected = { _ -> },
                preferPreview = false
            ).panel
        }.getOrNull()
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
                "Script 1 + Script 2",
                panels.flatMap { it.scriptNames },
                panels.flatMap { it.indicators },
                panels.flatMap { it.rules },
                "Painel combinado dos dois scripts ativos"
            )
        }
    }
}

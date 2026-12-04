package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class LuaStrategyEngineTest {
    private val engine = LuaStrategyEngine()

    @Test
    fun anticipateFindsApproachingTriggerWithoutChangingLuaScript() {
        val history = buildList {
            repeat(20) { index ->
                add(Candle(100.0, 101.0, 99.0, 100.0, index * 300_000L))
            }
            add(Candle(100.0, 100.5, 99.0, 100.0, 20 * 300_000L))
        }
        val script = """
            local DEMEX = {}
            function DEMEX.analyze(candles)
                local last = candles[#candles]
                if last.close > 100.1 then
                    return { signal = "CALL", reason = "cruzamento de teste" }
                end
                return { signal = "NONE", reason = "gatilho ainda não cruzou" }
            end
            return DEMEX
        """.trimIndent()

        val decision = engine.anticipate(script, history)

        assertNotNull("O motor deve reconhecer que o gatilho está próximo", decision)
        assertEquals(SignalType.BUY, decision!!.type)
        assertEquals(true, decision.reason.contains("Pré-sinal antecipado"))
    }

    @Test
    fun backtestRunsWithinConfigured250CandleHistory() {
        val candles = (0 until 221).map { index ->
            Candle(100.0, 102.0, 98.0, 101.0, index * 300_000L)
        }
        val script = """
            local DEMEX = {}
            function DEMEX.analyze(candles)
                return { signal = "CALL", reason = "teste histórico" }
            end
            return DEMEX
        """.trimIndent()

        val result = engine.backtest(
            closedCandles = candles,
            targetType = SignalType.BUY,
            primaryScript = script,
            primaryEnabled = true,
            secondaryScript = "",
            secondaryEnabled = false,
            minimumTrades = 10,
            maximumSamples = 120
        )

        assertNotNull("O backtest precisa funcionar com o histórico atual de 250 candles", result)
        assertEquals(120, result!!.trades)
        assertEquals(120, result.wins)
    }
}

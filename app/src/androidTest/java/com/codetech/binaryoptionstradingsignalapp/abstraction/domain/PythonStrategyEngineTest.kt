package com.codetech.binaryoptionstradingsignalapp.abstraction.domain

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.Candle
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PythonStrategyEngineTest {
    private val engine = PythonStrategyEngine(
        ApplicationProvider.getApplicationContext<Context>()
    )

    @Test
    fun executesPythonStrategyAndReturnsCall() {
        val script = """
            NAME = "Teste DEMEX Python"
            def analyze(candles):
                assert len(candles) == 3
                assert "timestamp" in candles[-1]
                return {"signal": "CALL", "confidence": 88, "reason": "Teste Python"}
        """.trimIndent()
        val candles = listOf(
            Candle(1.0, 1.1, 0.9, 1.05, 1_000L),
            Candle(1.05, 1.2, 1.0, 1.15, 2_000L),
            Candle(1.15, 1.3, 1.1, 1.25, 3_000L)
        )

        val decision = engine.analyze(script, candles)

        assertNotNull(decision)
        assertEquals(SignalType.BUY, decision?.type)
        assertEquals(88, decision?.confidence)
    }

    @Test
    fun returnsNoSignalForPythonNone() {
        val script = """
            def analyze(candles):
                return {"signal": "NONE", "reason": "Sem gatilho"}
        """.trimIndent()
        val decision = engine.analyze(
            script,
            listOf(Candle(1.0, 1.1, 0.9, 1.02, 1_000L))
        )
        assertEquals(null, decision)
    }
}

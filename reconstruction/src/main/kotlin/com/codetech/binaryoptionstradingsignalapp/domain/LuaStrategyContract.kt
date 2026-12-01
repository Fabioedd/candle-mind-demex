package com.codetech.binaryoptionstradingsignalapp.domain

/**
 * Contrato de integração para o interpretador Lua.
 *
 * O APK recebe candles como tabela Lua e aceita:
 *   return { analyze = function(candles) ... end }
 * ou:
 *   function analyze(candles) ... end
 *
 * A função opcional panel(candles) alimenta os painéis visuais. O interpretador
 * concreto deve ser adaptado à biblioteca Lua já usada no APK; esta interface
 * evita acoplar o domínio a uma versão de LuaJ antes de recuperar essa dependência.
 */
interface LuaRuntime {
    fun execute(source: String, candles: List<Candle>): LuaExecutionOutput
}

data class LuaExecutionOutput(
    val decision: StrategyDecision,
    val panel: StrategyPanelData = StrategyPanelData()
)

class LuaStrategyEngine(
    private val runtime: LuaRuntime
) {
    fun execute(
        source: String,
        candles: List<Candle>,
        scriptName: String
    ): Result<StrategyExecution> = runCatching {
        require(source.isNotBlank()) { "$scriptName está vazio." }
        require(candles.isNotEmpty()) { "Não há candles para analisar." }
        val ordered = candles.sortedBy(Candle::timestamp)
        val output = runtime.execute(source, ordered)
        StrategyExecution(
            decision = output.decision,
            panel = output.panel,
            scriptName = scriptName
        )
    }
}

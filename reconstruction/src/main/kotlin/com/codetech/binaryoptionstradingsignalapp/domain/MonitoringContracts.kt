package com.codetech.binaryoptionstradingsignalapp.domain

/**
 * Orquestração desacoplada: a implementação BullX deve fornecer apenas dados
 * observados/recebidos, sem enviar ordens ou executar operações financeiras.
 */
interface BullxReadOnlyFeed {
    suspend fun connect(email: String, password: String)
    suspend fun disconnect()
    suspend fun isConnected(): Boolean
    suspend fun openAssets(): List<String>
    suspend fun candles(asset: String, timeframe: String, limit: Int): List<Candle>
}

interface SignalNotifier {
    suspend fun sendSignal(signal: SignalRecord)
    suspend fun sendResult(signal: SignalRecord)
    suspend fun testConnection(): Result<Unit>
}

interface SignalHistory {
    suspend fun save(signal: SignalRecord)
    suspend fun updateResult(signalCreatedAt: Long, asset: String, result: TradeResult)
    suspend fun recent(limit: Int): List<SignalRecord>
}

data class MonitoringConfig(
    val timeframe: String = "M5",
    val candleLimit: Int = 300,
    val requireScriptConfluence: Boolean = true
) {
    init {
        require(timeframe == "M5") { "O APK de referência está configurado para M5." }
        require(candleLimit >= 2)
    }
}

/**
 * A camada de aplicação implementa o loop com cancelamento e prevenção de
 * duplicidade por ativo/vela. O intervalo deve respeitar a virada do candle M5,
 * não fazer polling agressivo em cada recomposição da interface.
 */
interface MonitoringSession {
    suspend fun start(config: MonitoringConfig)
    suspend fun stop()
    fun isRunning(): Boolean
}

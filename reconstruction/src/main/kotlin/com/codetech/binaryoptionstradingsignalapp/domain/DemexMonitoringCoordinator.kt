package com.codetech.binaryoptionstradingsignalapp.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.max

/**
 * Loop de monitoramento M5 reconstruído para a camada de aplicação.
 *
 * - percorre somente os ativos retornados pelo feed;
 * - não reprocessa a mesma vela fechada para o mesmo ativo;
 * - executa Script 1 e Script 2 isoladamente;
 * - exige concordância por padrão;
 * - grava e notifica somente sinais novos;
 * - cancela o trabalho ao parar a sessão.
 *
 * O adaptador BullX real e o runtime Lua concreto são injetados externamente.
 */
class DemexMonitoringCoordinator(
    private val scope: CoroutineScope,
    private val feed: BullxReadOnlyFeed,
    private val luaEngine: LuaStrategyEngine,
    private val notifier: SignalNotifier,
    private val history: SignalHistory,
    private val scriptSource: () -> Pair<String, String>,
    private val configProvider: () -> MonitoringConfig = { MonitoringConfig() },
    private val onStatus: (String) -> Unit = {}
) : MonitoringSession {

    private val lock = Mutex()
    private val processedByAsset = mutableMapOf<String, Long>()
    private var job: Job? = null

    override suspend fun start(config: MonitoringConfig) {
        lock.withLock {
            if (job?.isActive == true) return
            require(feed.isConnected()) { "Conecte à BullX antes de iniciar a análise." }
            job = scope.launch {
                onStatus("Monitoramento M5 iniciado")
                while (isActive) {
                    runCatching { scanOnce(config) }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            onStatus("Falha na varredura: ${error.message ?: "erro desconhecido"}")
                        }
                    delay(delayUntilNextM5Boundary())
                }
            }
        }
    }

    override suspend fun stop() {
        lock.withLock {
            job?.cancel()
            job = null
            onStatus("Monitoramento parado")
        }
    }

    override fun isRunning(): Boolean = job?.isActive == true

    private suspend fun scanOnce(config: MonitoringConfig) {
        val assets = feed.openAssets().distinct()
        if (assets.isEmpty()) {
            onStatus("BullX conectada; aguardando ativos abertos")
            return
        }

        val (script1, script2) = scriptSource()
        require(script1.isNotBlank()) { "O Script 1 está vazio." }

        for (asset in assets) {
            val candles = feed.candles(asset, config.timeframe, config.candleLimit)
                .sortedBy(Candle::timestamp)
            if (candles.size < 2) continue

            // O candle mais recente pode ainda estar em formação; usa o anterior
            // como referência para evitar sinal intrabar e duplicidade.
            val closedCandle = candles[candles.lastIndex - 1]
            val previousProcessed = processedByAsset[asset] ?: Long.MIN_VALUE
            if (closedCandle.timestamp <= previousProcessed) continue
            processedByAsset[asset] = closedCandle.timestamp

            val historyThroughClose = candles.filter { it.timestamp <= closedCandle.timestamp }
            val firstResult = luaEngine.execute(script1, historyThroughClose, "Script 1")
            if (firstResult.isFailure) {
                onStatus("Script 1 falhou em $asset: ${firstResult.exceptionOrNull()?.message}")
                continue
            }
            val first = firstResult.getOrThrow().decision

            val second = if (script2.isNotBlank()) {
                val secondResult = luaEngine.execute(script2, historyThroughClose, "Script 2")
                if (secondResult.isFailure) {
                    onStatus("Script 2 falhou em $asset: ${secondResult.exceptionOrNull()?.message}")
                    null
                } else secondResult.getOrThrow().decision
            } else null

            val combined = StrategyConfluence.combine(
                first = first,
                second = second,
                requireBoth = config.requireScriptConfluence && script2.isNotBlank()
            )
            val direction = (combined as? ConfluenceResult.Confirmed)?.direction ?: continue

            val confidence = listOfNotNull(first.confidence, second?.confidence)
                .takeIf { it.isNotEmpty() }?.average()?.toInt()?.coerceIn(0, 100)

            val createdAt = closedCandle.timestamp
            val record = SignalRecord(
                asset = asset,
                direction = direction,
                createdAt = createdAt,
                expiryAt = createdAt + M5_MILLIS,
                confidence = confidence,
                script1 = first,
                script2 = second
            )
            history.save(record)
            notifier.sendSignal(record)
            onStatus("Sinal $direction gerado para $asset")
        }
    }

    private fun delayUntilNextM5Boundary(): Long {
        val now = System.currentTimeMillis()
        val next = ((now / M5_MILLIS) + 1) * M5_MILLIS
        return max(1_000L, next - now + 750L)
    }

    private companion object {
        const val M5_MILLIS = 5 * 60 * 1_000L
    }
}

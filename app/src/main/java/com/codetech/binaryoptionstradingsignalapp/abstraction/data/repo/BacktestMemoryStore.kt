package com.codetech.binaryoptionstradingsignalapp.abstraction.data.repo

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Private persistent cache for completed historical backtests.
 * The in-memory map is the fast working copy; JSON is atomically replaced
 * after each completed result so a process restart does not lose progress.
 */
@Singleton
class BacktestMemoryStore @Inject constructor(
    @ApplicationContext context: Context
) {
    data class Entry(
        val pairName: String,
        val direction: String,
        val timeframe: String,
        val strategyKey: String,
        val accuracy: Double,
        val trades: Int,
        val wins: Int,
        val losses: Int,
        val updatedAt: Long
    )

    private val file = File(File(context.filesDir, "demex"), "demex_backtest.json")
    private val lock = Any()
    private val entries = linkedMapOf<String, Entry>()
    @Volatile private var loaded = false

    private fun key(pair: String, direction: String, timeframe: String, strategyKey: String) =
        "$pair|$direction|$timeframe|$strategyKey"

    fun load() = synchronized(lock) {
        if (loaded) return@synchronized
        runCatching {
            if (file.isFile) {
                val root = JSONObject(file.readText())
                val array = root.optJSONArray("results") ?: JSONArray()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val entry = Entry(
                        pairName = item.optString("asset"),
                        direction = item.optString("direction"),
                        timeframe = item.optString("timeframe"),
                        strategyKey = item.optString("strategy_key"),
                        accuracy = item.optDouble("accuracy", Double.NaN),
                        trades = item.optInt("trades", 0),
                        wins = item.optInt("wins", 0),
                        losses = item.optInt("losses", 0),
                        updatedAt = item.optLong("updated_at", 0L)
                    )
                    if (entry.pairName.isNotBlank() &&
                        entry.direction in setOf("BUY", "SELL") &&
                        entry.accuracy.isFinite() && entry.trades > 0
                    ) {
                        entries[key(entry.pairName, entry.direction, entry.timeframe, entry.strategyKey)] = entry
                    }
                }
            }
        }.onFailure {
            // A corrupt/old cache must never prevent the live monitor from starting.
            entries.clear()
        }
        loaded = true
    }

    fun get(pair: String, direction: String, timeframe: String, strategyKey: String): Entry? {
        load()
        return synchronized(lock) { entries[key(pair, direction, timeframe, strategyKey)] }
    }

    fun snapshot(timeframe: String, strategyKey: String): List<Entry> {
        load()
        return synchronized(lock) {
            entries.values.filter { it.timeframe == timeframe && it.strategyKey == strategyKey }.toList()
        }
    }

    fun put(entry: Entry) {
        load()
        synchronized(lock) {
            entries[key(entry.pairName, entry.direction, entry.timeframe, entry.strategyKey)] = entry
            writeLocked()
        }
    }

    /** Rewrites the same JSON file using a temp file + rename to avoid partial writes. */
    fun flush() {
        load()
        synchronized(lock) { writeLocked() }
    }

    private fun writeLocked() {
        runCatching {
            file.parentFile?.mkdirs()
            val results = JSONArray()
            entries.values.forEach { entry ->
                results.put(JSONObject().apply {
                    put("asset", entry.pairName)
                    put("direction", entry.direction)
                    put("timeframe", entry.timeframe)
                    put("strategy_key", entry.strategyKey)
                    put("accuracy", entry.accuracy)
                    put("trades", entry.trades)
                    put("wins", entry.wins)
                    put("losses", entry.losses)
                    put("updated_at", entry.updatedAt)
                })
            }
            val root = JSONObject().apply {
                put("version", 1)
                put("updated_at", System.currentTimeMillis())
                put("results", results)
            }
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(root.toString())
            if (file.exists() && !file.delete()) {
                throw IllegalStateException("Não foi possível substituir o arquivo de memória do backtest.")
            }
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }.onFailure {
            android.util.Log.e("BacktestMemory", "Falha ao salvar memória persistente do backtest", it)
        }
    }
}

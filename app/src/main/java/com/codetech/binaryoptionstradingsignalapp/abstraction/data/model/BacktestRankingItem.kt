package com.codetech.binaryoptionstradingsignalapp.abstraction.data.model

/** Resumo de um ativo cujo pré-sinal foi avaliado pelo backtest no ciclo M5 atual. */
data class BacktestRankingItem(
    val pairName: String,
    val direction: String,
    val accuracy: Double,
    val trades: Int,
    val wins: Int,
    val losses: Int
)

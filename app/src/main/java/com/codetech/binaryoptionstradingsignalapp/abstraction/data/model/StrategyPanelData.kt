package com.codetech.binaryoptionstradingsignalapp.abstraction.data.model

/** Valores que o próprio script Python entrega ao painel. */
data class StrategyPanelItem(
    val name: String,
    val value: String,
    val detail: String = ""
)

data class StrategyPanelData(
    val strategyName: String,
    val scriptNames: List<String>,
    val indicators: List<StrategyPanelItem>,
    val rules: List<String>,
    val status: String = "Dados fornecidos pelo script Python"
)

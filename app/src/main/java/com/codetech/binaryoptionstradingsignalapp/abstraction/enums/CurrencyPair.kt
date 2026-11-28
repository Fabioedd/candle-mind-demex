package com.codetech.binaryoptionstradingsignalapp.abstraction.enums

/**
 * Broker-discovered market. The companion constants keep compatibility with
 * the simulator and legacy services; live Bullx markets are created from the
 * initialization-data catalog at runtime.
 */
data class CurrencyPair(
    val name: String,
    val displayName: String,
    val activeId: Int? = null
) {
    companion object {
        val EURUSD_OTC = CurrencyPair("EURUSD_OTC", "EUR/USD (OTC)", 76)
        val GBPUSD_OTC = CurrencyPair("GBPUSD_OTC", "GBP/USD (OTC)", 81)
        val USDJPY_OTC = CurrencyPair("USDJPY_OTC", "USD/JPY (OTC)", 85)
        val AUDUSD_OTC = CurrencyPair("AUDUSD_OTC", "AUD/USD (OTC)", 2111)
        val USDCAD_OTC = CurrencyPair("USDCAD_OTC", "USD/CAD (OTC)", 2112)
        val USDCHF_OTC = CurrencyPair("USDCHF_OTC", "USD/CHF (OTC)", 78)
        val NZDUSD_OTC = CurrencyPair("NZDUSD_OTC", "NZD/USD (OTC)", 80)
        val EURJPY_OTC = CurrencyPair("EURJPY_OTC", "EUR/JPY (OTC)", 79)

        private val known = listOf(
            EURUSD_OTC, GBPUSD_OTC, USDJPY_OTC, AUDUSD_OTC,
            USDCAD_OTC, USDCHF_OTC, NZDUSD_OTC, EURJPY_OTC
        )

        val entries: List<CurrencyPair> get() = known

        fun valueOf(name: String): CurrencyPair =
            known.firstOrNull { it.name == name }
                ?: CurrencyPair(name, name.replace('_', '/'))

        fun fromBroker(code: String, displayName: String, activeId: Int): CurrencyPair =
            known.firstOrNull { it.activeId == activeId }
                ?: CurrencyPair(code, displayName, activeId)
    }
}

# Dynamic Lua technical panel

The APK does not maintain a fixed indicator list. Each active Lua module can provide the exact values and rules that it wants displayed by exporting either `panel(candles)` or `getPanelData(candles)`.

The function receives the same candle array used by `analyze(candles)` and must return a table:

```lua
function DEMEX.panel(candles)
    local last = candles[#candles]

    -- Calculate these values with the same functions/parameters
    -- used by DEMEX.analyze. Do not return illustrative values.
    local ema7 = calculate_ema(candles, 7)
    local ema25 = calculate_ema(candles, 25)
    local ema100 = calculate_ema(candles, 100)
    local rsi14 = calculate_rsi(candles, 14)

    return {
        name = "DEMEX EMA 7/25",
        indicators = {
            { name = "EMA rápida", period = 7, value = ema7 },
            { name = "EMA lenta", period = 25, value = ema25 },
            { name = "EMA tendência", period = 100, value = ema100 },
            { name = "RSI", period = 14, value = rsi14 }
        },
        rules = {
            "CALL: cruzamento de alta EMA 7/25 e fechamento acima da EMA 100",
            "PUT: cruzamento de baixa EMA 7/25 e fechamento abaixo da EMA 100",
            "RSI entre 20 e 80"
        },
        status = "Valores calculados pelo próprio script"
    }
end
```

Each item in `indicators` supports `name`, `period`, `value`, and optional `detail`. The `rules` array is optional. Numeric values and strings are accepted.

If both Script 1 and Script 2 are enabled, the APK combines the panel information from both scripts. A script that does not export either panel function (or a `metadata` table) will be identified as not providing panel data; the APK will not invent indicators or show legacy fixed indicators.

The panel is informational only. Signal decisions remain controlled exclusively by `analyze(candles)` and the existing Script 1 / Script 2 agreement rule.

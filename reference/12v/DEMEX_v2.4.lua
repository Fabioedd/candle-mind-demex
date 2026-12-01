-- =========================================================
-- DEMEX v2.4 - EMA 5/34 + EMA 100 + RSI 14 + ATR 14
-- Linguagem: LUA
-- Timeframe: M5
-- Gatilho: Cruzamento EMA 5 x EMA 34
-- Filtro: Tendencia EMA 100
-- Filtro CALL: RSI entre 30 e 60
-- Filtro PUT: RSI entre 40 e 70
-- Filtro NOVO: ATR 14 acima da sua media de 20 periodos
--              (bloqueia sinais em mercado lateral/parado)
-- ADX: REMOVIDO
-- =========================================================

local DEMEX = {}

DEMEX.VERSION = "2.4"
DEMEX.TIMEFRAME = "M5"

DEMEX.FAST_EMA = 5
DEMEX.SLOW_EMA = 34
DEMEX.TREND_EMA = 100
DEMEX.RSI_PERIOD = 14

DEMEX.RSI_CALL_MIN = 30
DEMEX.RSI_CALL_MAX = 60

DEMEX.RSI_PUT_MIN = 40
DEMEX.RSI_PUT_MAX = 70

-- Filtro de volatilidade ATR
DEMEX.ATR_PERIOD = 14
DEMEX.ATR_AVG_PERIOD = 20
DEMEX.ATR_MULTIPLIER = 1.0   -- 1.0 = ATR acima da media; 1.1 = 10% acima (mais rigoroso)

DEMEX.MIN_CANDLES = 210

local function CalculateEMA(candles, period)
    local ema = {}
    local multiplier = 2 / (period + 1)

    if #candles < period then
        return ema
    end

    local sum = 0

    for i = 1, period do
        sum = sum + candles[i].close
    end

    ema[period] = sum / period

    for i = period + 1, #candles do
        ema[i] = (candles[i].close - ema[i - 1])
            * multiplier + ema[i - 1]
    end

    return ema
end

local function CalculateRSI(candles, period)
    local rsi = {}

    if #candles <= period then
        return rsi
    end

    local gain = 0
    local loss = 0

    for i = 2, period + 1 do
        local change = candles[i].close - candles[i - 1].close

        if change > 0 then
            gain = gain + change
        else
            loss = loss - change
        end
    end

    local avgGain = gain / period
    local avgLoss = loss / period

    if avgLoss == 0 then
        rsi[period + 1] = 100
    else
        local rs = avgGain / avgLoss
        rsi[period + 1] = 100 - (100 / (1 + rs))
    end

    for i = period + 2, #candles do
        local change = candles[i].close - candles[i - 1].close

        local currentGain = math.max(change, 0)
        local currentLoss = math.max(-change, 0)

        avgGain = ((avgGain * (period - 1)) + currentGain) / period
        avgLoss = ((avgLoss * (period - 1)) + currentLoss) / period

        if avgLoss == 0 then
            rsi[i] = 100
        else
            local rs = avgGain / avgLoss
            rsi[i] = 100 - (100 / (1 + rs))
        end
    end

    return rsi
end

-- ATR com suavizacao de Wilder (padrao)
local function CalculateATR(candles, period)
    local atr = {}

    if #candles <= period then
        return atr
    end

    local tr = {}

    for i = 2, #candles do
        local c = candles[i]
        local prevClose = candles[i - 1].close

        tr[i] = math.max(
            c.high - c.low,
            math.abs(c.high - prevClose),
            math.abs(c.low - prevClose)
        )
    end

    local sum = 0

    for i = 2, period + 1 do
        sum = sum + tr[i]
    end

    atr[period + 1] = sum / period

    for i = period + 2, #candles do
        atr[i] = ((atr[i - 1] * (period - 1)) + tr[i]) / period
    end

    return atr
end

-- Media simples do ATR nas ultimas 'period' velas
local function CalculateATRAverage(atr, n, period)
    local sum = 0

    for i = n - period + 1, n do
        if not atr[i] then
            return nil
        end
        sum = sum + atr[i]
    end

    return sum / period
end

local function ValidateCandles(candles)
    if type(candles) ~= "table" then
        return false
    end

    if #candles < DEMEX.MIN_CANDLES then
        return false
    end

    for i = 1, #candles do
        local c = candles[i]

        if type(c) ~= "table"
            or type(c.open) ~= "number"
            or type(c.high) ~= "number"
            or type(c.low) ~= "number"
            or type(c.close) ~= "number" then
            return false
        end

        if c.high < c.low
            or c.high < math.max(c.open, c.close)
            or c.low > math.min(c.open, c.close) then
            return false
        end
    end

    return true
end

function DEMEX.analyze(candles)

    if not ValidateCandles(candles) then
        return {
            signal = "NONE",
            confidence = 0,
            reason = "Historico insuficiente ou candles invalidos"
        }
    end

    local n = #candles

    local emaFast = CalculateEMA(candles, DEMEX.FAST_EMA)
    local emaSlow = CalculateEMA(candles, DEMEX.SLOW_EMA)
    local emaTrend = CalculateEMA(candles, DEMEX.TREND_EMA)
    local rsi = CalculateRSI(candles, DEMEX.RSI_PERIOD)
    local atr = CalculateATR(candles, DEMEX.ATR_PERIOD)
    local atrAvg = CalculateATRAverage(atr, n, DEMEX.ATR_AVG_PERIOD)

    if not emaFast[n]
        or not emaSlow[n]
        or not emaFast[n - 1]
        or not emaSlow[n - 1]
        or not emaTrend[n]
        or not rsi[n]
        or not atr[n]
        or not atrAvg then

        return {
            signal = "NONE",
            confidence = 0,
            reason = "Indicadores ainda nao calculados"
        }
    end

    -- GATILHOS DE CRUZAMENTO EMA 5 x EMA 34

    local crossUp =
        emaFast[n - 1] <= emaSlow[n - 1]
        and emaFast[n] > emaSlow[n]

    local crossDown =
        emaFast[n - 1] >= emaSlow[n - 1]
        and emaFast[n] < emaSlow[n]

    local close = candles[n].close
    local currentRSI = rsi[n]

    -- FILTRO ATR: mercado com volatilidade suficiente

    local volatilityOK = atr[n] > (atrAvg * DEMEX.ATR_MULTIPLIER)

    if (crossUp or crossDown) and not volatilityOK then
        return {
            signal = "NONE",
            confidence = 0,
            reason = "Cruzamento bloqueado: ATR abaixo da media (mercado lateral)"
        }
    end

    -- CALL: COMPRA

    if crossUp
        and close > emaTrend[n]
        and currentRSI >= DEMEX.RSI_CALL_MIN
        and currentRSI <= DEMEX.RSI_CALL_MAX then

        return {
            signal = "CALL",
            confidence = 100,
            reason = "Cruzamento EMA 5/34 + preco acima EMA 100 + RSI entre 30 e 60 + ATR acima da media"
        }
    end

    -- PUT: VENDA

    if crossDown
        and close < emaTrend[n]
        and currentRSI >= DEMEX.RSI_PUT_MIN
        and currentRSI <= DEMEX.RSI_PUT_MAX then

        return {
            signal = "PUT",
            confidence = 100,
            reason = "Cruzamento EMA 5/34 + preco abaixo EMA 100 + RSI entre 40 e 70 + ATR acima da media"
        }
    end

    return {
        signal = "NONE",
        confidence = 0,
        reason = "Aguardando cruzamento e filtros"
    }
end

return DEMEX

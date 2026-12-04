# Contrato de estratégia Python do DEMEX

O APK executa estratégias Python 3.11 embarcadas com Chaquopy. O código do usuário pode declarar `analyze(candles)`, `DEMEX.analyze(candles)` ou uma única função nomeada `DEMEX_NOME(candles)` (por exemplo, `DEMEX_GO_2024(candles)`). A função retorna um dicionário.

## Formato de entrada

`candles` é uma lista cronológica de dicionários, limitada aos 500 candles mais recentes. Cada candle contém:

- `open`, `high`, `low`, `close`: preços numéricos.
- `timestamp`: timestamp em milissegundos.
- `volume`: volume, quando fornecido pelo feed (pode ser zero).

## Formato de saída

A função deve retornar:

```python
NAME = "Minha estratégia"

def analyze(candles):
    # Calcule seus indicadores usando candles.
    return {
        "signal": "CALL",  # CALL, PUT ou NONE
        "confidence": 75,  # opcional, de 1 a 100
        "reason": "Cruzamento confirmado"  # opcional
    }
```

A função pode retornar `BUY` no lugar de `CALL`, ou `SELL` no lugar de `PUT`.

## Painel técnico opcional

O script pode declarar `panel(candles)` e retornar:

```python
def panel(candles):
    return {
        "name": "Minha estratégia",
        "indicators": [
            {"name": "EMA 8", "value": 1.2345, "detail": "Período 8"}
        ],
        "rules": ["Tendência de alta"],
        "status": "Condições calculadas pelo script Python"
    }
```

O APK não inventa indicadores fixos: exibe apenas os dados entregues pelo script.

## Responsabilidades

- **Python:** calcula a estratégia e retorna CALL, PUT ou NONE.
- **APK:** gerencia candles, monitoramento M5, pré-sinal, backtest, classificação de ativos e envio ao Telegram.
- O script não precisa implementar temporizador nem pré-sinal.

O runtime permite os módulos padrão `math` e `statistics`. O código Python é executado dentro do processo do aplicativo; use apenas scripts de sua confiança.

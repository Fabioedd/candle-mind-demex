# Contrato de scripts Python — DEMEX

O aplicativo mantém a interface, a conexão somente de leitura com a BullX, o histórico de candles, o reconhecimento do pré-sinal, o backtest, a classificação e o envio pelo Telegram em Kotlin.

O script Python é responsável somente por calcular a estratégia e retornar o resultado. Não coloque temporizadores de M5, reconhecimento de pré-sinal, backtest, conexão com corretora ou envio de ordens dentro do script.

## Formato dos candles

O APK passa uma lista Python de dicionários, em ordem cronológica. Cada candle contém:

- `open`, `high`, `low`, `close`: preços numéricos.
- `timestamp`: horário em milissegundos.
- `volume`: volume, quando disponível (caso contrário, zero).

## Formato mínimo recomendado

O script pode declarar `analyze(candles)` diretamente:

```python
def analyze(candles):
    if len(candles) < 30:
        return {"signal": "NONE", "reason": "Candles insuficientes"}

    # Calcule aqui os indicadores da sua estratégia.
    # Exemplo ilustrativo: substitua pela regra real do seu indicador.
    previous = candles[-2]["close"]
    current = candles[-1]["close"]

    if current > previous:
        return {
            "signal": "CALL",
            "confidence": 70,
            "reason": "Condição de alta identificada"
        }

    if current < previous:
        return {
            "signal": "PUT",
            "confidence": 70,
            "reason": "Condição de baixa identificada"
        }

    return {"signal": "NONE", "reason": "Sem condição de entrada"}
```

Também são aceitos estes formatos:

- Uma classe ou objeto `DEMEX` com `analyze(candles)`.
- Uma única função com nome `DEMEX_NOME(candles)`, por exemplo `DEMEX_GO_2024(candles)`.

O dicionário de retorno deve conter `signal` com `CALL`, `PUT` ou `NONE`. `confidence` e `reason` são opcionais.

## Painel técnico dinâmico

Opcionalmente, declare `panel(candles)` (ou `getPanelData(candles)`) e retorne:

```python
def panel(candles):
    return {
        "name": "Minha estratégia",
        "indicators": [
            {"name": "EMA rápida", "period": 7, "value": 1.2345},
            {"name": "EMA lenta", "period": 25, "value": 1.2330}
        ],
        "rules": ["CALL: regra de compra", "PUT: regra de venda"],
        "status": "Valores calculados pelo próprio script"
    }
```

O APK não inventa indicadores: só exibe os dados que o script realmente devolver.

## Como o APK usa o script

1. Durante a vela M5 em formação, o detector nativo do APK testa a estratégia com os candles reais e com fechamentos hipotéticos próximos para identificar condições alcançáveis.
2. Quando encontra um pré-sinal, o APK inicia o backtest histórico do mesmo script.
3. O APK classifica os candidatos pelo resultado do backtest.
4. Aos 40 segundos finais da vela, revalida o pré-sinal e entrega o melhor candidato cujo backtest terminou.

O pré-sinal é uma estimativa de proximidade do gatilho, não uma garantia de que o mercado fechará naquela direção. O script não precisa implementar pré-sinal nem temporizador.

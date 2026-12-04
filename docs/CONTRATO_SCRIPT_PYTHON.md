# Contrato do script Python DEMEX

O APK executa o código Python localmente no Android. O script calcula somente a estratégia; o APK administra os candles, a antecipação, o backtest e a entrega M5.

## Função obrigatória

O script deve definir `analyze(candles)` e retornar um dicionário:

```python
def analyze(candles):
    # candles está em ordem cronológica.
    # Cada item contém open, high, low, close, timestamp e volume.
    if len(candles) < 22:
        return {"signal": "NONE", "reason": "Histórico insuficiente"}

    # Substitua esta regra pela sua estratégia.
    previous = candles[-2]
    current = candles[-1]

    if current["close"] > previous["high"]:
        return {"signal": "CALL", "reason": "Rompimento da máxima anterior"}
    if current["close"] < previous["low"]:
        return {"signal": "PUT", "reason": "Rompimento da mínima anterior"}
    return {"signal": "NONE", "reason": "Gatilho ainda não confirmado"}
```

Também é aceito um objeto/classe chamado `DEMEX` com método `analyze(candles)`.

## Resultado

- `signal`: `CALL`, `PUT` ou `NONE` (também aceita BUY/SELL e COMPRA/VENDA).
- `reason`: motivo textual da decisão.
- `confidence`: opcional, de 1 a 100.
- `panel`: opcional, com `name`, `indicators`, `rules` e `status`.

Cada candle é um dicionário com preços numéricos e timestamp. O timeframe de monitoramento do aplicativo é M5.

## Responsabilidade do APK

1. Examinar os ativos OTC conectados e executar o script com os candles ao vivo.
2. Simular pequenas variações da vela em formação para reconhecer pré-sinais sem exigir uma função de antecipação no Python.
3. Executar o backtest histórico para a direção do pré-sinal.
4. Classificar os candidatos pelo percentual de acerto e quantidade de operações.
5. Revalidar o pré-sinal e enviar o melhor candidato quando entrar na janela dos 40 segundos finais da vela M5.

O backtest exige histórico suficiente para o aquecimento da estratégia e a amostra histórica configurada. O resultado passado não garante o próximo resultado.

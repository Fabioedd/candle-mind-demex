# Ciclo de análise DEMEX M5/M15

O monitoramento utiliza somente os ativos que a BullX informa como abertos e que possuem feed ao vivo recente.

## M5 — ciclo de 5 minutos

1. **00:00–03:00:** varredura dos ativos disponíveis em busca de pré-sinais Lua.
2. **03:00–04:00:** backtest somente dos ativos/direções que apresentaram pré-sinal.
3. **04:00–05:00:** classificação por assertividade decrescente e confirmação do pré-sinal com candles atuais antes do envio.

## M15 — ciclo de 15 minutos

1. **00:00–10:00:** varredura dos ativos disponíveis em busca de pré-sinais Lua.
2. **10:00–13:00:** backtest somente dos ativos/direções que apresentaram pré-sinal.
3. **13:00–15:00:** classificação por assertividade decrescente e confirmação do pré-sinal com candles atuais antes do envio.

## Regras de seleção

- Ativos indisponíveis ou sem feed recente são ignorados.
- Um ativo sem pré-sinal não entra no backtest seletivo.
- Os resultados CALL/BUY e PUT/SELL são mantidos separadamente.
- A classificação usa assertividade decrescente; em empate, prioriza maior amostra.
- Antes do envio, o preview Lua é executado novamente. Se o pré-sinal desapareceu ou mudou de direção, o candidato é descartado e o próximo da classificação é verificado.
- Se nenhum candidato permanecer válido, nenhum sinal é enviado.

Os tempos são janelas operacionais planejadas; a conclusão real do processamento depende da quantidade de candidatos, do histórico recebido e do desempenho do aparelho/feed.

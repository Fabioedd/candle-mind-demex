# Ciclo de análise DEMEX M5/M15

O monitoramento utiliza somente os ativos que a BullX informa como abertos e que possuem feed ao vivo recente.

## Regra comum para M5 e M15

1. **Faltando 1min30s para fechar a vela:** inicia a varredura dos ativos disponíveis em busca de pré-sinais Lua.
2. **Durante a mesma janela:** cada pré-sinal encontrado já dispara seu próprio backtest direcional em paralelo. A varredura continua nos demais ativos sem esperar os backtests terminarem.
3. **Faltando 30 segundos:** interrompe os backtests ainda em andamento e considera somente os resultados já concluídos.
4. **Classificação:** ordena os candidatos por assertividade decrescente; em empate, prioriza maior amostra.
5. **Confirmação e entrega:** verifica os candidatos nessa ordem. O preview Lua precisa continuar válido e manter a mesma direção. Se o primeiro falhar, verifica o próximo. Envia o primeiro candidato confirmado.

## Regras de seleção

- A mesma janela relativa vale para M5 e M15: início da varredura/backtest com 90 segundos restantes e entrega com 30 segundos restantes.
- Ativos indisponíveis ou sem feed recente são ignorados.
- Um ativo sem pré-sinal não entra no backtest.
- Os resultados CALL e PUT são mantidos separadamente.
- Um backtest que não terminou até o momento da entrega não participa da classificação daquele ciclo.
- Se nenhum backtest concluído tiver um pré-sinal ainda válido, nenhum sinal é enviado.
- A assertividade histórica não substitui a confirmação do pré-sinal ao vivo.

O tempo real de conclusão de cada backtest depende da quantidade de pré-sinais, do histórico recebido e do desempenho do aparelho/feed.

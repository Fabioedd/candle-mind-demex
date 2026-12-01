# Reconstrução do Candle Mind DEMEX a partir do APK 12v

Este diretório registra a implementação baseada na inspeção estática do APK enviado (`app-debug.apk`). O pacote identificado no DEX é `com.codetech.binaryoptionstradingsignalapp`.

## Fluxo funcional confirmado no APK

1. A tela principal mantém credenciais BullX e permite conectar/desconectar.
2. O cliente BullX é somente leitura e fornece ativos e candles.
3. O monitoramento trabalha em M5 e analisa os ativos informados como abertos pela BullX.
4. Existem dois slots independentes, Script 1 e Script 2.
5. O motor `LuaStrategyEngine` executa Lua. O contrato de entrada é uma lista de candles; o script deve retornar uma tabela contendo `analyze(candles)` ou declarar `function analyze(candles)`.
6. O motor também inspeciona a função opcional `panel(candles)` para dados de painel/indicadores. O APK combina painéis dos scripts.
7. O app pode exigir concordância entre Script 1 e Script 2; divergências são identificadas e não devem ser tratadas como confirmação.
8. O Telegram recebe sinais e mensagens de teste.
9. O resultado é acompanhado após o vencimento, atualizando WIN/LOSS. O texto do APK confirma que reiniciar o monitoramento zera o placar, mas preserva candles e scripts.

## O que esta reconstrução não presume

- Não inventa endpoints, autenticação ou protocolo privado da BullX.
- Não presume a regra interna de expiração/resultado além do que foi recuperado do DEX.
- Não declara que o projeto já compila ou que o clone está completo.

## Próximas peças de implementação

- Implementar o motor Lua com o mesmo contrato e isolamento de erros.
- Ligar o cliente BullX read-only e validar o feed real de candles.
- Recriar o ViewModel e a interface Compose.
- Ligar o notifier Telegram e o rastreador WIN/LOSS.
- Testes instrumentados e build APK.

A reconstrução deve preservar o comportamento comprovado acima; qualquer comportamento ainda não recuperado deve ser marcado como pendente até ser validado no APK ou em execução.

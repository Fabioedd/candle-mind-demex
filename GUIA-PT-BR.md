# Candle Mind DEMEX — pacote Android

Este pacote é uma preparação do projeto OTC Signal Engine, com nome de aplicativo ajustado para **Candle Mind DEMEX** e workflow para gerar APK automaticamente no GitHub Actions.

## Importante sobre os sinais
O projeto inicia usando **simulador de mercado offline**. Os candles e sinais gerados não são cotações reais da Bullex/OTC. O código também possui integração opcional Alpha Vantage para dados forex de mercado regular, mas não há integração comprovada com a Bullex. Não use os sinais simulados para operar dinheiro real.

## Como gerar o APK pelo GitHub, usando o celular
1. Extraia este ZIP.
2. Crie um repositório no GitHub e envie os arquivos e pastas extraídos para ele (não envie a pasta ZIP dentro do repositório).
3. Abra o repositório no GitHub e toque em **Actions**.
4. Se necessário, selecione **Build APK** e toque em **Run workflow**.
5. Aguarde o workflow ficar verde (concluído).
6. Abra a execução concluída, vá até **Artifacts** e baixe `Candle-Mind-DEMEX-APK`.
7. Extraia o arquivo baixado e instale `app-debug.apk` no Android. Talvez seja necessário autorizar instalação de aplicativos dessa fonte nas configurações do Android.

## Compilar localmente
Com Android Studio e SDK Android instalados, execute na raiz do projeto:

```bash
./gradlew assembleDebug
```

APK gerado em `app/build/outputs/apk/debug/app-debug.apk`.

Este pacote ainda não foi compilado nem testado em dispositivo: o ambiente de preparação não possui Android SDK configurado.

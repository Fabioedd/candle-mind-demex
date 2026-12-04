package com.codetech.binaryoptionstradingsignalapp.presentation.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
fun ScriptTelegramSettings(
    primaryScript: String,
    primaryEnabled: Boolean,
    telegramToken: String,
    telegramChatId: String,
    telegramStatus: String,
    onPrimaryScriptChange: (String) -> Unit,
    onPrimaryEnabledChange: (Boolean) -> Unit,
    onTelegramTokenChange: (String) -> Unit,
    onTelegramChatIdChange: (String) -> Unit,
    onSave: () -> Unit,
    onTestTelegram: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text("ESTRATÉGIA PYTHON", style = MaterialTheme.typography.titleMedium)
            Text(
                "O DEMEX executa somente scripts Python (.py). O backtest histórico usa a mesma função analyze(candles) da estratégia."
            )
            TabRow(selectedTabIndex = selectedTab) {
                Tab(selectedTab == 0, { selectedTab = 0 }, text = { Text("SCRIPT PYTHON") })
                Tab(selectedTab == 1, { selectedTab = 1 }, text = { Text("TELEGRAM") })
            }
            if (selectedTab == 0) {
                Row {
                    androidx.compose.material3.Checkbox(primaryEnabled, onPrimaryEnabledChange)
                    Text("Ativar script Python", Modifier.padding(top = 12.dp))
                }
                OutlinedTextField(
                    value = primaryScript,
                    onValueChange = onPrimaryScriptChange,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
                    label = { Text("Código Python (.py) — estratégia principal") },
                    supportingText = {
                        Text("Obrigatório: def analyze(candles) ou def DEMEX_NOME(candles); retorne {'signal': 'CALL'/'PUT'/'NONE'}")
                    },
                    minLines = 10
                )
                Text(
                    "Cada candle chega como um dicionário com open, high, low, close, timestamp e volume. O pré-sinal continua sendo calculado pelo próprio APK.",
                    style = MaterialTheme.typography.bodySmall
                )
            } else {
                OutlinedTextField(
                    value = telegramToken,
                    onValueChange = onTelegramTokenChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Token do bot Telegram") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true
                )
                OutlinedTextField(
                    value = telegramChatId,
                    onValueChange = onTelegramChatIdChange,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Chat ID") },
                    singleLine = true
                )
                Text(telegramStatus, style = MaterialTheme.typography.bodySmall)
                Button(onClick = onTestTelegram, modifier = Modifier.fillMaxWidth()) {
                    Text("TESTAR TELEGRAM")
                }
            }
            Button(onClick = onSave, modifier = Modifier.fillMaxWidth()) {
                Text("SALVAR CONFIGURAÇÕES")
            }
        }
    }
}

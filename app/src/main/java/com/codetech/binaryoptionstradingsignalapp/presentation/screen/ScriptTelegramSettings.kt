package com.codetech.binaryoptionstradingsignalapp.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Checkbox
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScriptTelegramSettings(
    primaryScript: String, primaryEnabled: Boolean, secondaryScript: String, secondaryEnabled: Boolean,
    telegramToken: String, telegramChatId: String, telegramStatus: String,
    onPrimaryScriptChange: (String) -> Unit, onPrimaryEnabledChange: (Boolean) -> Unit,
    onSecondaryScriptChange: (String) -> Unit, onSecondaryEnabledChange: (Boolean) -> Unit,
    onTelegramTokenChange: (String) -> Unit, onTelegramChatIdChange: (String) -> Unit,
    onSave: () -> Unit, onTestTelegram: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text("ESTRATÉGIAS LUA", style = MaterialTheme.typography.titleMedium)
            Text("Ative um script ou os dois. Com ambos ativos, só passa sinal quando os dois indicarem a mesma direção.")
            TabRow(selectedTabIndex = selectedTab) {
                Tab(selectedTab == 0, { selectedTab = 0 }, text = { Text("SCRIPT 1") })
                Tab(selectedTab == 1, { selectedTab = 1 }, text = { Text("SCRIPT 2") })
                Tab(selectedTab == 2, { selectedTab = 2 }, text = { Text("TELEGRAM") })
            }
            when (selectedTab) {
                0 -> {
                    Row(horizontalArrangement = Arrangement.Start) {
                        Checkbox(primaryEnabled, onPrimaryEnabledChange)
                        Text("Ativar Script 1", Modifier.padding(top = 12.dp))
                    }
                    OutlinedTextField(primaryScript, onPrimaryScriptChange, Modifier.fillMaxWidth().heightIn(min = 220.dp),
                        label = { Text("Código Lua — estratégia principal") }, minLines = 10)
                }
                1 -> {
                    Row {
                        Checkbox(secondaryEnabled, onSecondaryEnabledChange)
                        Text("Ativar Script 2 (confluência)", Modifier.padding(top = 12.dp))
                    }
                    OutlinedTextField(secondaryScript, onSecondaryScriptChange, Modifier.fillMaxWidth().heightIn(min = 220.dp),
                        label = { Text("Código Lua — estratégia de confirmação") }, minLines = 10)
                }
                else -> {
                    OutlinedTextField(telegramToken, onTelegramTokenChange, Modifier.fillMaxWidth(),
                        label = { Text("Token do bot Telegram") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                    OutlinedTextField(telegramChatId, onTelegramChatIdChange, Modifier.fillMaxWidth(),
                        label = { Text("Chat ID") }, singleLine = true)
                    Text(telegramStatus, style = MaterialTheme.typography.bodySmall)
                    Button(onClick = onTestTelegram, Modifier.fillMaxWidth()) { Text("TESTAR TELEGRAM") }
                }
            }
            Button(onClick = onSave, Modifier.fillMaxWidth()) { Text("SALVAR CONFIGURAÇÕES") }
        }
    }
}

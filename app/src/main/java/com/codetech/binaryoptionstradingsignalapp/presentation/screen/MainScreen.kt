package com.codetech.binaryoptionstradingsignalapp.presentation.screen

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxDiagnostics
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.TradingTimeframe
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.presentation.viewmodel.TradingViewModel
import kotlinx.coroutines.delay
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@RequiresApi(Build.VERSION_CODES.O)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: TradingViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val connectionLogs by BullxDiagnostics.lines.collectAsState()
    val clipboardManager = LocalClipboardManager.current
    val rememberedBullxCredentials = remember { viewModel.loadRememberedBullxCredentials() }
    var bullxEmail by remember { mutableStateOf(rememberedBullxCredentials?.first ?: "") }
    var bullxPassword by remember { mutableStateOf(rememberedBullxCredentials?.second ?: "") }
    var rememberBullxLogin by remember { mutableStateOf(rememberedBullxCredentials != null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (uiState.isMonitoring) "Candle Mind DEMEX • Ao vivo" else "Candle Mind DEMEX",
                        fontWeight = FontWeight.Bold
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = MaterialTheme.colorScheme.onPrimary
                ),
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .background(MaterialTheme.colorScheme.background)
        ) {
            Text(
                text = if (uiState.isBullxConnected) "BULLX CONECTADA — RECEBENDO DADOS DO MERCADO"
                    else "BULLX DESCONECTADA — CONECTE PARA RECEBER PREÇOS REAIS",
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold
            )



            if (!uiState.isMonitoring) {
            ScriptTelegramSettings(
                primaryScript = uiState.primaryScript,
                primaryEnabled = uiState.primaryScriptEnabled,
                telegramToken = uiState.telegramToken,
                telegramChatId = uiState.telegramChatId,
                telegramStatus = uiState.telegramStatus,
                onPrimaryScriptChange = viewModel::updatePrimaryScript,
                onPrimaryEnabledChange = viewModel::updatePrimaryEnabled,
                onTelegramTokenChange = viewModel::updateTelegramToken,
                onTelegramChatIdChange = viewModel::updateTelegramChatId,
                onSave = { viewModel.saveSettings() },
                onTestTelegram = { viewModel.testTelegram() }
            )
                // No asset picker or confidence threshold: Bullx catalog and strategy decide automatically.
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        Text("CONEXÃO COM A BULLX", fontWeight = FontWeight.Bold)
                        Text(uiState.bullxStatus, style = MaterialTheme.typography.bodySmall)

                        if (!uiState.isBullxConnected && !uiState.isConnecting) {
                            OutlinedTextField(
                                value = bullxEmail,
                                onValueChange = { bullxEmail = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("E-mail da Bullx") },
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = bullxPassword,
                                onValueChange = { bullxPassword = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Senha da Bullx") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = rememberBullxLogin,
                                    onCheckedChange = { checked ->
                                        rememberBullxLogin = checked
                                        if (!checked) viewModel.clearRememberedBullxCredentials()
                                    }
                                )
                                Text("Lembrar e-mail e senha neste aparelho")
                            }
                        }

                        Button(
                            onClick = {
                                if (uiState.isBullxConnected || uiState.isConnecting) {
                                    viewModel.disconnectBullx()
                                } else {
                                    viewModel.connectBullx(
                                        bullxEmail,
                                        bullxPassword,
                                        rememberBullxLogin,
                                        uiState.selectedTimeframe
                                    )
                                }
                            },
                            enabled = uiState.isBullxConnected || uiState.isConnecting ||
                                (bullxEmail.isNotBlank() && bullxPassword.isNotBlank()),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                when {
                                    uiState.isBullxConnected -> "DESCONECTAR"
                                    uiState.isConnecting -> "CANCELAR CONEXÃO"
                                    else -> "CONECTAR E INICIAR ANÁLISE"
                                }
                            )
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("LOG DA CONEXÃO", fontWeight = FontWeight.Bold)
                            Button(
                                onClick = {
                                    clipboardManager.setText(AnnotatedString(BullxDiagnostics.exportText()))
                                },
                                enabled = connectionLogs.isNotEmpty()
                            ) { Text("COPIAR LOG") }
                        }
                        Text(
                            text = if (connectionLogs.isEmpty()) "O registro aparecerá aqui quando você apertar CONECTAR."
                                else connectionLogs.takeLast(35).joinToString("\\n"),
                            modifier = Modifier.fillMaxWidth().heightIn(max = 190.dp).verticalScroll(rememberScrollState()),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "O log oculta senha, e-mail, cookies e dados de sessão.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (uiState.isBullxConnected) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Card(Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("${uiState.openPairs.size}", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                Text("DISPONÍVEIS", fontWeight = FontWeight.Bold)
                            }
                        }
                        Card(Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("${uiState.closedPairs.size}", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                                Text("INDISPONÍVEIS", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

            } else {
                // Clean monitoring screen: scoreboard, one highlighted signal and compact history.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            "MONITORAMENTO ATIVO",
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Análise M5 • reconexão automática",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        if (uiState.isBullxConnected) "● BULLX ONLINE" else "● OFFLINE",
                        color = if (uiState.isBullxConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold
                    )
                }



                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Card(Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(Modifier.fillMaxWidth().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("${uiState.wins}", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            Text("VITÓRIAS", fontWeight = FontWeight.Bold)
                        }
                    }
                    Card(Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(Modifier.fillMaxWidth().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("${uiState.losses}", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                            Text("DERROTAS", fontWeight = FontWeight.Bold)
                        }
                    }
                }

                AnalysisDashboard(
                    preSignalsFound = uiState.preSignalsFound,
                    assetsScanned = uiState.preSignalAssetsAnalyzed,
                    totalAssets = uiState.openPairs.size,
                    backtestsStarted = uiState.startedBacktests,
                    backtestsCompleted = uiState.completedBacktests
                )

                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("COLETA HISTÓRICA OTC", fontWeight = FontWeight.Bold)
                            Text(
                                "${uiState.historicalCollectionProgress}%",
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                        LinearProgressIndicator(
                            progress = { uiState.historicalCollectionProgress / 100f },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 8.dp),
                        )
                        Text(
                            "${uiState.historicalAssetsCollected}/${uiState.historicalAssetsTotal} ativos • 210 velas M5 fechadas por ativo",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            uiState.historicalCollectionStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(uiState.historicalExportText))
                            },
                            enabled = uiState.historicalCollectionReady && uiState.historicalExportText.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("COPIAR HISTÓRICO COMPLETO")
                        }
                    }
                }

                if (uiState.backtestRanking.isNotEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text("CLASSIFICAÇÃO DO BACKTEST", fontWeight = FontWeight.Bold)
                            uiState.backtestRanking.sortedByDescending { it.accuracy }.forEachIndexed { index, item ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("${uiState.openPairs.firstOrNull { it.name == item.pairName }?.displayName ?: item.pairName.replace('_', ' ')}", fontWeight = FontWeight.SemiBold)
                                    Text(String.format(java.util.Locale.US, "%.1f%%", item.accuracy), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                if (uiState.activeSignals.isNotEmpty()) {
                    // Cada sinal permanece visível em seu próprio cartão até a expiração.
                    uiState.activeSignals.forEach { activeSignal ->
                        key("${activeSignal.pair.name}-${activeSignal.type}-${activeSignal.entryTime}-${activeSignal.timestamp}") {
                            SignalAlertCard(signal = activeSignal)
                        }
                    }
                } else {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("AGUARDANDO SINAIS", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Text("A busca M5 está ativa. O primeiro pré-sinal confirmado, classificado pelo backtest, aparecerá aqui.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                if (uiState.signalHistory.isNotEmpty()) {
                    Text(
                        "HISTÓRICO DE SINAIS EXPIRADOS",
                        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                    uiState.signalHistory.forEach { expiredSignal ->
                        HistorySignalCard(signal = expiredSignal)
                    }
                }

                uiState.error?.let { error ->
                    ErrorBanner(
                        message = error,
                        onDismiss = { viewModel.clearError() }
                    )
                }

                Button(
                    onClick = { viewModel.disconnectBullx() },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("DESCONECTAR")
                }
            }

            if (!uiState.isMonitoring) {
                uiState.error?.let { error ->
                    ErrorBanner(
                        message = error,
                        onDismiss = { viewModel.clearError() }
                    )
                }
            }
        }

    }
}

@Composable
fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}
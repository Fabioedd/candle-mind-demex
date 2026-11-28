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
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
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
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxDiagnostics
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
    var showHistorySheet by remember { mutableStateOf(false) }
    var bullxEmail by remember { mutableStateOf("") }
    var bullxPassword by remember { mutableStateOf("") }

    // Keep the main alert highlighted until its scheduled M5 entry time.
    // Afterwards it remains available in the compact recent-signals list.
    LaunchedEffect(uiState.currentSignal) {
        val activeSignal = uiState.currentSignal ?: return@LaunchedEffect
        val entryMillis = activeSignal.entryTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        while (System.currentTimeMillis() < entryMillis) delay(500L)
        viewModel.dismissSignal()
    }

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
                actions = {
                    IconButton(onClick = { showHistorySheet = true }) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = "Histórico",
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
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
                // Setup screen: choose confidence and assets before starting.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text("CONFIANÇA MÍNIMA", fontWeight = FontWeight.Bold)
                    Text(
                        text = uiState.minimumConfidence?.let {
                            "Filtro ativo: somente sinais com $it% ou mais"
                        } ?: "Filtro desativado: aceita qualquer pontuação técnica",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("Desativado", "60%", "70%", "80%").forEach { option ->
                            val value = when (option) {
                                "Desativado" -> null
                                "60%" -> 60
                                "70%" -> 70
                                else -> 80
                            }
                            val selected = uiState.minimumConfidence == value
                            Button(
                                onClick = { viewModel.setMinimumConfidence(value) },
                                modifier = Modifier.weight(1f),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                    horizontal = 2.dp,
                                    vertical = 8.dp
                                ),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            ) {
                                Text(option, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        Text("CONEXÃO COM A BULLX", fontWeight = FontWeight.Bold)
                        Text(uiState.bullxStatus, style = MaterialTheme.typography.bodySmall)
                        if (!uiState.isBullxConnected) {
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
                            Button(
                                onClick = { viewModel.connectBullx(bullxEmail, bullxPassword) },
                                enabled = bullxEmail.isNotBlank() && bullxPassword.isNotBlank() && uiState.selectedPairs.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("CONECTAR E RECEBER PREÇOS") }
                        } else {
                            Text("A conexão está ativa para leitura de preços. Nenhuma operação será enviada.")
                            Button(onClick = { viewModel.disconnectBullx() }, modifier = Modifier.fillMaxWidth()) {
                                Text("DESCONECTAR")
                            }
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

                PairSelectionSection(
                    selectedPairs = uiState.selectedPairs,
                    onPairToggle = { viewModel.togglePairSelection(it) },
                    isMonitoring = false
                )

                ControlButtons(
                    isMonitoring = false,
                    onStartMonitoring = { viewModel.startMonitoring() },
                    onStopMonitoring = { viewModel.stopMonitoring() },
                    selectedPairsCount = uiState.selectedPairs.size
                )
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
                            "${uiState.selectedPairs.size} ativo(s) selecionado(s) • M5",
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

                ScoreboardCard(
                    wins = uiState.wins,
                    losses = uiState.losses,
                    draws = uiState.draws,
                    pendingResults = uiState.pendingResults
                )

                AnimatedVisibility(
                    visible = uiState.currentSignal != null,
                    enter = slideInVertically() + fadeIn(),
                    exit = slideOutVertically() + fadeOut()
                ) {
                    uiState.currentSignal?.let { signal ->
                        SignalAlertCard(
                            signal = signal,
                            onDismiss = { viewModel.dismissSignal() }
                        )
                    }
                }

                if (uiState.currentSignal == null) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(22.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                "AGUARDANDO SINAIS",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                "O sistema está analisando os ativos selecionados. O próximo sinal confirmado aparecerá aqui.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                val previousSignals = uiState.signalHistory
                    .filter { it.type != SignalType.NONE && it != uiState.currentSignal }
                    .take(4)
                if (previousSignals.isNotEmpty()) {
                    Text(
                        "SINAIS ANTERIORES",
                        modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 2.dp),
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelLarge
                    )
                    previousSignals.forEach { signal ->
                        CompactSignalCard(signal)
                    }
                }

                uiState.error?.let { error ->
                    ErrorBanner(
                        message = error,
                        onDismiss = { viewModel.clearError() }
                    )
                }

                MonitoringStatusSection(
                    pairStatuses = uiState.pairStatuses.values.toList()
                )

                ControlButtons(
                    isMonitoring = true,
                    onStartMonitoring = { viewModel.startMonitoring() },
                    onStopMonitoring = { viewModel.stopMonitoring() },
                    selectedPairsCount = uiState.selectedPairs.size
                )
            }

            if (!uiState.isMonitoring) {
                ScoreboardCard(
                    wins = uiState.wins,
                    losses = uiState.losses,
                    draws = uiState.draws,
                    pendingResults = uiState.pendingResults
                )
                uiState.error?.let { error ->
                    ErrorBanner(
                        message = error,
                        onDismiss = { viewModel.clearError() }
                    )
                }
            }
        }

        if (showHistorySheet) {
            HistoryBottomSheet(
                signals = uiState.signalHistory,
                onDismiss = { showHistorySheet = false },
                onClearHistory = { viewModel.clearHistory() }
            )
        }
    }
}

@Composable
private fun ScoreboardCard(
    wins: Int,
    losses: Int,
    draws: Int,
    pendingResults: Int
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Text("PLACAR SIMULADO", fontWeight = FontWeight.Bold)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("WIN: $wins", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                Text("LOSS: $losses", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                Text("DRAW: $draws")
            }
            val settled = wins + losses
            val accuracy = if (settled > 0) wins * 100.0 / settled else 0.0
            Text("Taxa de acerto simulada: ${String.format("%.1f", accuracy)}%")
            Text("Sinais aguardando resultado: $pendingResults")
        }
    }
}

@Composable
private fun CompactSignalCard(signal: TradingSignal) {
    val isBuy = signal.type == SignalType.BUY
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isBuy) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    "${if (isBuy) "COMPRA" else "VENDA"} • ${signal.pair.displayName}",
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Entrada ${signal.entryTime.format(DateTimeFormatter.ofPattern("HH:mm"))} • M${signal.expiryMinutes}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Text(
                "${signal.confidence}/100",
                fontWeight = FontWeight.Bold
            )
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
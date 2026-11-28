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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.codetech.binaryoptionstradingsignalapp.presentation.viewmodel.TradingViewModel
import kotlinx.coroutines.delay
import java.time.ZoneId

@RequiresApi(Build.VERSION_CODES.O)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: TradingViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    var showHistorySheet by remember { mutableStateOf(false) }

    // Keep the current alert visible until the next M5 candle actually starts.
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
                        "Binary Options Signals",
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
                            contentDescription = "History",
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
                text = "MODO SIMULADO — NÃO CONECTADO À BULLEX",
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(8.dp),
                color = MaterialTheme.colorScheme.onErrorContainer,
                fontWeight = FontWeight.Bold
            )

            // Current Signal Alert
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
            
            if (uiState.isMonitoring && uiState.currentSignal == null) {
                Text(
                    text = "ANALISANDO A PRÓXIMA ENTRADA — pontuação técnica mínima: 70/100",
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }

            // Error Message
            uiState.error?.let { error ->
                ErrorBanner(
                    message = error,
                    onDismiss = { viewModel.clearError() }
                )
            }
            
            // Pair Selection
            PairSelectionSection(
                selectedPairs = uiState.selectedPairs,
                onPairToggle = { viewModel.togglePairSelection(it) },
                isMonitoring = uiState.isMonitoring
            )
            
            // Control Buttons
            ControlButtons(
                isMonitoring = uiState.isMonitoring,
                onStartMonitoring = { viewModel.startMonitoring() },
                onStopMonitoring = { viewModel.stopMonitoring() },
                selectedPairsCount = uiState.selectedPairs.size
            )
            
            // Persistent scoreboard for simulated signal outcomes
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                    Text("PLACAR SIMULADO (NÃO É RESULTADO DA BULLEX)", fontWeight = FontWeight.Bold)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("WIN: ${uiState.wins}")
                        Text("LOSS: ${uiState.losses}")
                        Text("DRAW: ${uiState.draws}")
                    }
                    val settled = uiState.wins + uiState.losses
                    val accuracy = if (settled > 0) (uiState.wins * 100.0 / settled) else 0.0
                    Text("Taxa de acerto simulada: ${String.format("%.1f", accuracy)}%")
                    Text("Sinais aguardando resultado: ${uiState.pendingResults}")
                }
            }

            // Monitoring Status
            if (uiState.isMonitoring) {
                MonitoringStatusSection(
                    pairStatuses = uiState.pairStatuses.values.toList()
                )
            }
        }
        
        // History Bottom Sheet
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
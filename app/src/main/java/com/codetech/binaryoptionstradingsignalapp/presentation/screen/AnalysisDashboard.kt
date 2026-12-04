package com.codetech.binaryoptionstradingsignalapp.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AnalysisDashboard(
    preSignalsFound: Int,
    assetsScanned: Int,
    totalAssets: Int,
    backtestsStarted: Int,
    backtestsCompleted: Int
) {
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(250L)
        }
    }
    val millisIntoM5 = nowMillis % 300_000L
    val millisToClose = 300_000L - millisIntoM5
    val secondsToClose = millisToClose / 1000L
    val phase = when {
        millisToClose > 210_000L -> "PRÓXIMA BUSCA EM"
        millisToClose > 40_000L -> "BUSCA DE PRÉ-SINAL ATIVA"
        else -> "VALIDAÇÃO FINAL / ENVIO"
    }
    val phaseSeconds = when {
        millisToClose > 210_000L -> (millisToClose - 210_000L) / 1000L
        millisToClose > 40_000L -> (millisToClose - 40_000L) / 1000L
        else -> secondsToClose
    }
    val countdown = String.format(Locale.US, "%02d:%02d", phaseSeconds / 60L, phaseSeconds % 60L)
    val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(nowMillis))

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("HORÁRIO ATUAL", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Text(clock, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                Text("CICLO EXCLUSIVO M5", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Card(
                modifier = Modifier.weight(1f),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(phase, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                    Text(countdown, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text("$preSignalsFound pré-sinais • $assetsScanned/$totalAssets ativos", style = MaterialTheme.typography.labelSmall)
                }
            }
            Card(
                modifier = Modifier.weight(1f),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("BACKTEST", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                    Text("$backtestsCompleted/$backtestsStarted", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    Text("concluídos / iniciados", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

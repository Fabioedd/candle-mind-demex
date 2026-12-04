package com.codetech.binaryoptionstradingsignalapp.presentation.screen

import android.os.Build
import androidx.annotation.RequiresApi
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
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import kotlinx.coroutines.delay
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@RequiresApi(Build.VERSION_CODES.O)
@Composable
fun SignalAlertCard(signal: TradingSignal) {
    var nowMillis by remember(signal.entryTime) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(signal.entryTime) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(250L)
        }
    }
    val entryMillis = signal.entryTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    val expiryMillis = entryMillis + signal.expiryMinutes * 60_000L
    val secondsToEntry = ((entryMillis - nowMillis + 999L) / 1000L).coerceAtLeast(0L)
    val secondsToExpiry = ((expiryMillis - nowMillis + 999L) / 1000L).coerceAtLeast(0L)
    fun timer(seconds: Long) = String.format(Locale.US, "%02d:%02d", seconds / 60L, seconds % 60L)
    val formatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (signal.type == SignalType.BUY)
                MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Text(
                if (signal.type == SignalType.BUY) "COMPRA" else "VENDA",
                style = MaterialTheme.typography.titleLarge,
                color = if (signal.type == SignalType.BUY) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.ExtraBold
            )
            Text(signal.pair.displayName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("ASSERTIVIDADE", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Text(
                    signal.backtestAccuracy?.let { String.format(Locale.US, "%.1f%%", it) } ?: "—",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.ExtraBold
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("TOTAL DE ENTRADAS")
                Text(signal.backtestTrades.toString(), fontWeight = FontWeight.Bold)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("VITÓRIAS", color = MaterialTheme.colorScheme.primary)
                Text(signal.backtestWins.toString(), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("DERROTAS", color = MaterialTheme.colorScheme.error)
                Text(signal.backtestLosses.toString(), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("TEMPO PARA ENTRADA", fontWeight = FontWeight.Bold)
                Text(if (secondsToEntry > 0L) timer(secondsToEntry) else "ENTRADA INICIADA", fontWeight = FontWeight.Bold)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("EXPIRAÇÃO M5", fontWeight = FontWeight.Bold)
                Text(if (secondsToEntry > 0L) "05:00 • ${signal.entryTime.format(formatter)}" else timer(secondsToExpiry), fontWeight = FontWeight.Bold)
            }
            Text(
                if (secondsToEntry > 0L) "ENCERRAMENTO PREVISTO: ${signal.entryTime.plusMinutes(5).format(formatter)}"
                else "TEMPO RESTANTE PARA EXPIRAR: ${timer(secondsToExpiry)}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

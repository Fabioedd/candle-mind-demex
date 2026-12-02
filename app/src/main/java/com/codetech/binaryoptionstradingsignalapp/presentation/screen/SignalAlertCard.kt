package com.codetech.binaryoptionstradingsignalapp.presentation.screen

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.TrendingDown
import androidx.compose.material.icons.filled.TrendingUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.SignalType
import com.codetech.binaryoptionstradingsignalapp.abstraction.data.model.TradingSignal
import java.time.format.DateTimeFormatter
import java.time.ZoneId

@RequiresApi(Build.VERSION_CODES.O)
@Composable
fun SignalAlertCard(
    signal: TradingSignal,
) {
    var clockMillis by remember(signal.entryTime) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(signal.timestamp, signal.type) {
        val alertTone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
        alertTone.startTone(ToneGenerator.TONE_PROP_BEEP, 400)
        delay(450L)
        alertTone.release()
    }
    LaunchedEffect(signal.entryTime) {
        while (true) {
            clockMillis = System.currentTimeMillis()
            delay(1000L)
        }
    }
    val entryMillis = signal.entryTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    val secondsToEntry = ((entryMillis - clockMillis + 999L) / 1000L).coerceAtLeast(0L)
    val entryTimeText = signal.entryTime.format(DateTimeFormatter.ofPattern("HH:mm:ss"))
    val countdownText = String.format("%02d:%02d", secondsToEntry / 60, secondsToEntry % 60)
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.7f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(800),
            repeatMode = RepeatMode.Reverse
        ),
        label = "alpha"
    )
    
    val gradientColors = when (signal.type) {
        SignalType.BUY -> listOf(
            Color(0xFF4CAF50).copy(alpha = alpha),
            Color(0xFF81C784).copy(alpha = alpha)
        )
        SignalType.SELL -> listOf(
            Color(0xFFF44336).copy(alpha = alpha),
            Color(0xFFE57373).copy(alpha = alpha)
        )
        SignalType.NONE -> listOf(Color.Gray, Color.LightGray)
    }
    
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
        shape = RoundedCornerShape(16.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(gradientColors)
                )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (signal.type == SignalType.BUY) Icons.Default.TrendingUp 
                            else Icons.Default.TrendingDown,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = if (signal.type == SignalType.BUY) "COMPRA" else "VENDA",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }

                }
                
                Spacer(modifier = Modifier.height(16.dp))
                
                // Pair and Price
                Text(
                    text = signal.pair.displayName,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                
                Text(
                    text = "Preço de referência: ${String.format("%.5f", signal.price)}",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White.copy(alpha = 0.9f)
                )
                
                Spacer(modifier = Modifier.height(12.dp))
                
                // Confidence
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "ASSERTIVIDADE DO BACKTEST: ${signal.backtestAccuracy?.let { String.format("%.1f", it) } ?: signal.confidence.toString()}%",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    LinearProgressIndicator(
                        progress = { signal.confidence / 100f },
                        modifier = Modifier
                            .weight(1f)
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.3f),
                    )
                }
                if (signal.backtestAccuracy != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "AMOSTRA: ${signal.backtestTrades} operações históricas",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                
                // Dynamic indicators supplied by the active Lua script.
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White.copy(alpha = 0.2f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        val panel = signal.strategyPanel
                        if (panel == null) {
                            Text(
                                "PAINEL TÉCNICO",
                                color = Color.White,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                "Este script ainda não fornece os dados do painel. Adicione a função panel(candles) ao módulo Lua.",
                                color = Color.White.copy(alpha = 0.9f),
                                style = MaterialTheme.typography.bodySmall
                            )
                        } else {
                            Text(panel.strategyName, color = Color.White, fontWeight = FontWeight.Bold)
                            panel.scriptNames.distinct().filter { it != panel.strategyName }.forEach {
                                Text(it, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.labelSmall)
                            }
                            panel.indicators.forEach { item ->
                                IndicatorRow(
                                    item.name,
                                    item.value + if (item.detail.isNotBlank()) " • ${item.detail}" else ""
                                )
                            }
                            panel.rules.forEach { rule ->
                                Text("• $rule", color = Color.White.copy(alpha = 0.9f), style = MaterialTheme.typography.bodySmall)
                            }
                            Text(panel.status, color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                
                // Reason
                Text(
                    text = signal.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.9f)
                )
                
                Spacer(modifier = Modifier.height(8.dp))
                
                // Scheduled entry for the selected timeframe and live countdown
                Text(
                    text = "ENTRADA PREVISTA ${signal.timeframe.label}: $entryTimeText",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = when {
                        secondsToEntry in 1L..10L -> "ATENÇÃO: PRÓXIMA VELA EM ${secondsToEntry}s"
                        secondsToEntry > 10L -> "CONTAGEM PARA ENTRADA: $countdownText"
                        else -> "HORÁRIO PREVISTO ALCANÇADO — CONFIRA O GRÁFICO"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                Spacer(modifier = Modifier.height(8.dp))

                // Time and Expiry
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = signal.timestamp.format(DateTimeFormatter.ofPattern("HH:mm:ss")),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.8f)
                    )
                    Text(
                        text = "Expiração: ${signal.expiryMinutes} min",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
        }
    }
}

@Composable
private fun IndicatorRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.8f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = Color.White
        )
    }
}
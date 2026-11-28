package com.codetech.binaryoptionstradingsignalapp.abstraction.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-app connection trace. Never write credentials, cookies, or raw server payloads here. */
object BullxDiagnostics {
    private const val MAX_LINES = 250
    private val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines = _lines.asStateFlow()

    @Synchronized
    fun clear() {
        _lines.value = emptyList()
        log("=== NOVA TENTATIVA DE CONEXÃO BULLX ===")
    }

    @Synchronized
    fun log(message: String) {
        val entry = "[${formatter.format(Date())}] $message"
        _lines.value = (_lines.value + entry).takeLast(MAX_LINES)
    }

    fun exportText(): String = _lines.value.joinToString("\n")
}

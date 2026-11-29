package com.codetech.binaryoptionstradingsignalapp.di

import android.app.Application
import com.codetech.binaryoptionstradingsignalapp.abstraction.service.BullxDiagnostics
import dagger.hilt.android.HiltAndroidApp
import java.io.PrintWriter
import java.io.StringWriter

@HiltAndroidApp
class TradingApp : Application() {
    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences("crash_diagnostics", MODE_PRIVATE)
        val previousCrash = prefs.getString("last_crash", null)
        if (!previousCrash.isNullOrBlank()) {
            BullxDiagnostics.log("=== FALHA DA EXECUÇÃO ANTERIOR (copie o LOG antes de tentar novamente) ===")
            previousCrash.lineSequence().forEach { BullxDiagnostics.log(it) }
        }

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val writer = StringWriter()
                error.printStackTrace(PrintWriter(writer))
                // Persist the trace locally so it can be copied from the app after it restarts.
                // Never include entered credentials or HTTP request bodies in diagnostics.
                prefs.edit()
                    .putString("last_crash", writer.toString().takeLast(12000))
                    .commit()
            } catch (_: Exception) {
                // Preserve Android's normal crash handling even if diagnostics cannot be saved.
            }
            previousHandler?.uncaughtException(thread, error)
        }
    }
}

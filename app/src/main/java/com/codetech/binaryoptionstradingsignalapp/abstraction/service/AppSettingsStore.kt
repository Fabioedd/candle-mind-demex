package com.codetech.binaryoptionstradingsignalapp.abstraction.service

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.TradingTimeframe

class AppSettingsStore(context: Context) {
    private val app = context.applicationContext
    private val scripts = app.getSharedPreferences("demex_python_scripts", Context.MODE_PRIVATE)
    init {
        // Carry forward a Python script pasted into the previous editor, but never
        // send Lua source to the Python interpreter.
        if (!scripts.contains("primary_script")) {
            val legacy = app.getSharedPreferences("demex_lua_scripts", Context.MODE_PRIVATE)
            val saved = legacy.getString("primary_script", "") ?: ""
            val looksPython = saved.contains("def ") || saved.contains("class ") ||
                saved.contains("import ") || saved.contains("from ")
            val looksLua = saved.contains("local DEMEX") ||
                saved.contains("function DEMEX.") || saved.contains("local function ")
            if (saved.isNotBlank() && looksPython && !looksLua) {
                scripts.edit()
                    .putString("primary_script", saved)
                    .putBoolean("primary_enabled", legacy.getBoolean("primary_enabled", false))
                    .apply()
            }
        }
    }
    private val secrets by lazy {
        val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            app, "demex_telegram_secure", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }
    fun loadPrimaryScript(): String = scripts.getString("primary_script", "") ?: ""
    fun loadSecondaryScript(): String = scripts.getString("secondary_script", "") ?: ""
    fun isPrimaryEnabled(): Boolean = scripts.getBoolean("primary_enabled", false)
    fun isSecondaryEnabled(): Boolean = scripts.getBoolean("secondary_enabled", false)
    fun saveScripts(primary: String, primaryEnabled: Boolean, secondary: String, secondaryEnabled: Boolean) {
        scripts.edit().putString("primary_script", primary).putBoolean("primary_enabled", primaryEnabled)
            .putString("secondary_script", secondary).putBoolean("secondary_enabled", secondaryEnabled).apply()
    }
    fun loadTimeframe(): TradingTimeframe = runCatching {
        TradingTimeframe.valueOf(scripts.getString("timeframe", "M5") ?: "M5")
    }.getOrDefault(TradingTimeframe.M5)
    fun saveTimeframe(timeframe: TradingTimeframe) {
        scripts.edit().putString("timeframe", timeframe.name).apply()
    }
    fun telegramToken(): String = secrets.getString("bot_token", "") ?: ""
    fun telegramChatId(): String = secrets.getString("chat_id", "") ?: ""
    fun saveTelegram(token: String, chatId: String) {
        secrets.edit().putString("bot_token", token.trim()).putString("chat_id", chatId.trim()).apply()
    }
    fun loadBullxEmail(): String = secrets.getString("bullx_email", "") ?: ""
    fun loadBullxPassword(): String = secrets.getString("bullx_password", "") ?: ""
    fun hasSavedBullxCredentials(): Boolean = loadBullxEmail().isNotBlank() && loadBullxPassword().isNotBlank()
    fun saveBullxCredentials(email: String, password: String) {
        secrets.edit().putString("bullx_email", email.trim()).putString("bullx_password", password).apply()
    }
    fun clearBullxCredentials() {
        secrets.edit().remove("bullx_email").remove("bullx_password").apply()
    }
}

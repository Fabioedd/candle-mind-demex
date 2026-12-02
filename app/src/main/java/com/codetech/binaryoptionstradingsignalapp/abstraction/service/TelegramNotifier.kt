package com.codetech.binaryoptionstradingsignalapp.abstraction.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class TelegramNotifier {
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).build()

    suspend fun send(token: String, chatId: String, message: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(token.isNotBlank()) { "Informe o token do bot Telegram." }
                require(chatId.isNotBlank()) { "Informe o Chat ID do Telegram." }
                val url = "https://api.telegram.org/bot${token.trim()}/sendMessage"
                val body = FormBody.Builder().add("chat_id", chatId.trim()).add("text", message)
                    .add("parse_mode", "HTML")
                    .add("disable_web_page_preview", "true").build()
                val request = Request.Builder().url(url).post(body).build()
                client.newCall(request).execute().use { response ->
                    val payload = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw IllegalStateException("Telegram respondeu HTTP ${response.code}.")
                    val ok = runCatching { JSONObject(payload).optBoolean("ok", false) }.getOrDefault(false)
                    if (!ok) throw IllegalStateException("Telegram não confirmou o envio. Confira o token e o Chat ID.")
                }
            }
        }
}

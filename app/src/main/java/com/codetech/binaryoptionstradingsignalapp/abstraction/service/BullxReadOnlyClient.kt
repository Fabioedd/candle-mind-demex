package com.codetech.binaryoptionstradingsignalapp.abstraction.service

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Read-only Bullx transport based on the community bullexapi protocol.
 *
 * This class never sends order/open-option messages. Credentials are only
 * used for the login request and are not persisted or logged.
 *
 * The protocol is undocumented and may change. A successful socket handshake
 * is not proof that the account's OTC feed is authorized; callers must wait
 * for actual candle events before enabling signal generation.
 */
class BullxReadOnlyClient(
    private val onStatus: (Status) -> Unit,
    private val onCandles: (assetCode: String, candles: List<BrokerCandle>) -> Unit
) {
    enum class Status { DISCONNECTED, AUTHENTICATING, CONNECTING, CONNECTED, ERROR }

    data class BrokerCandle(
        val timestampSeconds: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double
    )

    private val cookieJar = object : CookieJar {
        private val cookies = mutableMapOf<String, List<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            this.cookies[url.host] = cookies
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            cookies[url.host].orEmpty()
    }

    private val http = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var sessionId: String? = null

    private val assets = linkedMapOf(
        "EURUSD_OTC" to 76,
        "GBPUSD_OTC" to 81,
        "USDJPY_OTC" to 85,
        "AUDUSD_OTC" to 2111,
        "USDCAD_OTC" to 2112,
        "USDCHF_OTC" to 78,
        "NZDUSD_OTC" to 80,
        "EURJPY_OTC" to 79
    )

    suspend fun connect(email: String, password: String, selectedAssets: Set<String>) {
        require(email.isNotBlank() && password.isNotBlank()) { "Informe e-mail e senha." }
        require(selectedAssets.isNotEmpty()) { "Selecione ao menos um ativo." }
        require(selectedAssets.all { assets.containsKey(it) }) { "Ativo OTC não reconhecido." }

        close()
        onStatus(Status.AUTHENTICATING)

        val body = FormBody.Builder()
            .add("identifier", email)
            .add("password", password)
            .build()
        val request = Request.Builder()
            .url("https://auth.trade.bull-ex.com/api/v2/login")
            .post(body)
            .header("Accept", "application/json")
            .build()

        val response = http.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) throw IOException("Falha no login Bullx (HTTP ${it.code}).")
            val cookie = cookieJar.loadForRequest(request.url)
                .firstOrNull { c -> c.name == "ssid" }?.value
                ?: throw IOException("A Bullx não retornou sessão ssid. Pode ser necessário validar 2FA.")
            sessionId = cookie
        }

        onStatus(Status.CONNECTING)
        val wsRequest = Request.Builder()
            .url("wss://ws.trade.bull-ex.com/echo/websocket")
            .header("Cookie", "ssid=${sessionId}")
            .build()

        suspendCancellableCoroutine<Unit> { continuation ->
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    socket = webSocket
                    val sid = sessionId ?: run {
                        continuation.resumeWithException(IOException("Sessão Bullx ausente."))
                        return
                    }
                    webSocket.send(JSONObject()
                        .put("name", "ssid")
                        .put("msg", sid)
                        .put("request_id", "demex-session")
                        .toString())

                    selectedAssets.forEach { asset ->
                        val activeId = assets.getValue(asset)
                        webSocket.send(JSONObject()
                            .put("name", "subscribeMessage")
                            .put("msg", JSONObject()
                                .put("name", "candles-generated")
                                .put("params", JSONObject().put("routingFilters",
                                    JSONObject().put("active_id", activeId.toString()))))
                            .put("request_id", "demex-sub-$activeId")
                            .toString())

                        webSocket.send(JSONObject()
                            .put("name", "sendMessage")
                            .put("msg", JSONObject()
                                .put("name", "get-candles")
                                .put("version", "2.0")
                                .put("body", JSONObject()
                                    .put("active_id", activeId)
                                    .put("split_normalization", true)
                                    .put("size", 300)
                                    .put("to", System.currentTimeMillis() / 1000)
                                    .put("count", 250)
                                    .put("", activeId)))
                            .put("request_id", "demex-history-$activeId")
                            .toString())
                    }
                    onStatus(Status.CONNECTED)
                    if (continuation.isActive) continuation.resume(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching { handleMessage(JSONObject(text)) }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    onStatus(Status.ERROR)
                    if (continuation.isActive) continuation.resumeWithException(
                        IOException("Conexão Bullx falhou: ${t.message ?: "erro de rede"}", t)
                    )
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    socket = null
                    onStatus(Status.DISCONNECTED)
                }
            }
            val ws = http.newWebSocket(wsRequest, listener)
            continuation.invokeOnCancellation { ws.cancel() }
        }
    }

    private fun handleMessage(root: JSONObject) {
        val name = root.optString("name")
        val msg = root.optJSONObject("msg") ?: return
        when (name) {
            "candles" -> {
                val activeId = msg.optInt("active_id", -1)
                val asset = assets.entries.firstOrNull { it.value == activeId }?.key ?: return
                val list = msg.optJSONArray("candles") ?: return
                onCandles(asset, parseCandles(list))
            }
            "candle-generated" -> {
                val activeId = msg.optInt("active_id", -1)
                val asset = assets.entries.firstOrNull { it.value == activeId }?.key ?: return
                val candle = parseCandle(msg) ?: return
                onCandles(asset, listOf(candle))
            }
            "candles-generated" -> {
                val activeId = msg.optInt("active_id", -1)
                val asset = assets.entries.firstOrNull { it.value == activeId }?.key ?: return
                val candles = msg.optJSONObject("candles") ?: return
                val result = mutableListOf<BrokerCandle>()
                val keys = candles.keys()
                while (keys.hasNext()) {
                    val value = candles.optJSONObject(keys.next()) ?: continue
                    parseCandle(value)?.let(result::add)
                }
                if (result.isNotEmpty()) onCandles(asset, result)
            }
        }
    }

    private fun parseCandles(array: JSONArray): List<BrokerCandle> =
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            parseCandle(item)
        }

    private fun parseCandle(item: JSONObject): BrokerCandle? {
        val time = item.optLong("from", item.optLong("at", item.optLong("timestamp", 0L)))
        val open = item.optDouble("open", Double.NaN)
        val close = item.optDouble("close", item.optDouble("value", Double.NaN))
        val high = item.optDouble("max", item.optDouble("high", Double.NaN))
        val low = item.optDouble("min", item.optDouble("low", Double.NaN))
        if (time <= 0L || !open.isFinite() || !close.isFinite() ||
            !high.isFinite() || !low.isFinite() || high < low) return null
        return BrokerCandle(time, open, high, low, close)
    }

    fun close() {
        socket?.close(1000, "DEMEX disconnect")
        socket = null
        sessionId = null
        onStatus(Status.DISCONNECTED)
    }
}

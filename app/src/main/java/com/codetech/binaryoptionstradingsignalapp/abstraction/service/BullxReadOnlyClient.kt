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
import com.codetech.binaryoptionstradingsignalapp.abstraction.enums.TradingTimeframe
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
    private val timeframe: TradingTimeframe,
    private val onStatus: (Status) -> Unit,
    private val onCandles: (assetCode: String, candles: List<BrokerCandle>, isLiveUpdate: Boolean) -> Unit,
    private val onAssets: (open: List<MarketAsset>, closed: List<MarketAsset>) -> Unit
) {
    enum class Status { DISCONNECTED, AUTHENTICATING, CONNECTING, CONNECTED, ERROR }

    data class BrokerCandle(
        val timestampSeconds: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double
    )

    data class MarketAsset(
        val code: String,
        val displayName: String,
        val activeId: Int,
        val isOpen: Boolean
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

    @Volatile private var assetsById: Map<Int, MarketAsset> = emptyMap()
    @Volatile private var discoveredOpenAssets: List<MarketAsset> = emptyList()
    @Volatile private var discoveredClosedAssets: List<MarketAsset> = emptyList()
    private val subscribedAssetIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    companion object {
        private const val MAX_AVAILABLE_ASSETS = 80
        private const val HISTORY_CANDLES = 250
        private val ISO_CURRENCIES = setOf("USD", "EUR", "GBP", "JPY", "CHF", "CAD", "AUD", "NZD", "CNY", "HKD", "SGD", "SEK", "NOK", "DKK", "MXN", "ZAR", "TRY", "PLN", "CZK", "HUF", "ILS", "THB", "MYR", "IDR", "PHP")
        private fun isCurrencyPair(code: String): Boolean {
            val normalized = code.uppercase().filter { it.isLetter() }.removeSuffix("OTC")
            if (normalized.length < 6) return false
            val pair = normalized.take(6)
            return ISO_CURRENCIES.contains(pair.substring(0, 3)) && ISO_CURRENCIES.contains(pair.substring(3, 6))
        }

        /** Keep the discovery lists strictly limited to OTC instruments. */
        private fun isOtcAsset(code: String, rawName: String, item: JSONObject): Boolean {
            val marketIdentity = listOf(
                code,
                rawName,
                item.optString("type"),
                item.optString("symbol"),
                item.optString("ticker")
            ).joinToString(" ").uppercase()
            return marketIdentity.contains("OTC")
        }
    }

    suspend fun connect(email: String, password: String) {
        require(email.isNotBlank() && password.isNotBlank()) { "Informe e-mail e senha." }

        BullxDiagnostics.clear()
        assetsById = emptyMap()
        discoveredOpenAssets = emptyList()
        discoveredClosedAssets = emptyList()
        subscribedAssetIds.clear()
        BullxDiagnostics.log("Iniciando conexão automática com o catálogo de ativos Digital da Bullx; período: ${timeframe.label}.")
        close()
        onStatus(Status.AUTHENTICATING)
        BullxDiagnostics.log("Etapa 1/4: preparando autenticação HTTPS em auth.trade.bull-ex.com.")

        val body = FormBody.Builder()
            .add("identifier", email)
            .add("password", password)
            .build()
        val request = Request.Builder()
            .url("https://auth.trade.bull-ex.com/api/v2/login")
            .post(body)
            .header("Accept", "application/json")
            .build()

        BullxDiagnostics.log("Enviando requisição de login (senha e dados de sessão não são registrados).")
        val response = try { http.newCall(request).execute() } catch (e: Exception) {
            BullxDiagnostics.log("ERRO no HTTPS de login: ${e.javaClass.simpleName}: ${e.message ?: "sem detalhes"}")
            throw e
        }
        response.use {
            BullxDiagnostics.log("Resposta HTTP do login: ${it.code}.")
            if (!it.isSuccessful) throw IOException("Falha no login Bullx (HTTP ${it.code}).")
            val cookie = cookieJar.loadForRequest(request.url)
                .firstOrNull { c -> c.name == "ssid" }?.value
                ?: run {
                    BullxDiagnostics.log("Login respondeu HTTP ${it.code}, mas não chegou o cookie de sessão ssid. Verificar autenticação adicional/2FA ou protocolo.")
                    throw IOException("A Bullx não retornou sessão ssid. Pode ser necessário validar 2FA.")
                }
            sessionId = cookie
            BullxDiagnostics.log("Cookie de sessão recebido (valor oculto).")
        }

        onStatus(Status.CONNECTING)
        BullxDiagnostics.log("Etapa 2/4: sessão obtida; abrindo WebSocket seguro.")
        val wsRequest = Request.Builder()
            .url("wss://ws.trade.bull-ex.com/echo/websocket")
            .header("Cookie", "ssid=${sessionId}")
            .build()

        suspendCancellableCoroutine<Unit> { continuation ->
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    socket = webSocket
                    BullxDiagnostics.log("Etapa 3/4: WebSocket aberto (HTTP ${response.code}). Solicitando o catálogo oficial de ativos.")
                    val sid = sessionId ?: run {
                        continuation.resumeWithException(IOException("Sessão Bullx ausente."))
                        return
                    }
                    webSocket.send(JSONObject()
                        .put("name", "ssid")
                        .put("msg", sid)
                        .put("request_id", "demex-session")
                        .toString())

                    webSocket.send(JSONObject()
                        .put("name", "sendMessage")
                        .put("msg", JSONObject()
                            .put("name", "get-initialization-data")
                            .put("version", "4.0")
                            .put("body", JSONObject()))
                        .put("request_id", "demex-assets-catalog")
                        .toString())
                    BullxDiagnostics.log("WebSocket aberto; aguardando a primeira resposta de candles (isso ainda não confirma feed ativo).")
                    // The socket handshake is not a live market-data connection.
                    // Keep CONNECTING until the repository receives valid candles.
                    if (continuation.isActive) continuation.resume(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val root = JSONObject(text)
                        BullxDiagnostics.log("Mensagem recebida do servidor: name=${root.optString("name", "(sem name)")}, bytes=${text.length}.")
                        handleMessage(root)
                    } catch (e: Exception) {
                        BullxDiagnostics.log("ERRO ao interpretar mensagem do servidor: ${e.javaClass.simpleName}: ${e.message ?: "formato inesperado"}.")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    BullxDiagnostics.log("ERRO WebSocket: ${t.javaClass.simpleName}: ${t.message ?: "sem mensagem"}; HTTP=${response?.code ?: "sem resposta HTTP"}.")
                    onStatus(Status.ERROR)
                    if (continuation.isActive) continuation.resumeWithException(
                        IOException("Conexão Bullx falhou: ${t.message ?: "erro de rede"}", t)
                    )
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    BullxDiagnostics.log("WebSocket fechado: código=$code; motivo=${reason.ifBlank { "(vazio)" }}.")
                    socket = null
                    onStatus(Status.DISCONNECTED)
                }
            }
            val ws = http.newWebSocket(wsRequest, listener)
            continuation.invokeOnCancellation { ws.cancel() }
        }
    }

    /**
     * Re-request the broker's Digital-options catalog while monitoring.
     * This is a read-only market-data request; it never submits an order.
     */
    fun refreshDigitalCatalog() {
        val ws = socket ?: return
        BullxDiagnostics.log("Varredura: solicitando atualização do catálogo de opções Digitais Bullx.")
        ws.send(JSONObject()
            .put("name", "sendMessage")
            .put("msg", JSONObject()
                .put("name", "get-initialization-data")
                .put("version", "4.0")
                .put("body", JSONObject()))
            .put("request_id", "demex-digital-rescan")
            .toString())
    }

    private fun subscribeAsset(asset: MarketAsset) {
        val ws = socket ?: return
        val activeId = asset.activeId
        if (!subscribedAssetIds.add(activeId)) return
        BullxDiagnostics.log("Inscrevendo ativo aberto: ${asset.displayName} (ID $activeId), candles ${timeframe.label}.")
        ws.send(JSONObject()
            .put("name", "subscribeMessage")
            .put("msg", JSONObject()
                .put("name", "candle-generated")
                .put("params", JSONObject().put("routingFilters",
                    JSONObject().put("active_id", activeId.toString()).put("size", timeframe.candleSeconds))))
            .put("request_id", "demex-sub-$activeId")
            .toString())
        ws.send(JSONObject()
            .put("name", "sendMessage")
            .put("msg", JSONObject()
                .put("name", "get-candles")
                .put("version", "2.0")
                .put("body", JSONObject()
                    .put("active_id", activeId)
                    .put("split_normalization", true)
                    .put("size", timeframe.candleSeconds)
                    .put("to", System.currentTimeMillis() / 1000)
                    .put("count", HISTORY_CANDLES)))
            .put("request_id", "demex-history-$activeId")
            .toString())
    }

    private fun parseAssetCatalog(msg: JSONObject) {
        val now = System.currentTimeMillis() / 1000
        val open = linkedMapOf<Int, MarketAsset>()
        val closed = linkedMapOf<Int, MarketAsset>()
        // Bullx's initialization payload may expose its Digital instruments
        // Digital options may appear under "digital" or the legacy "turbo" section.
        // Binary instruments are intentionally excluded from this digital-options scanner.
        val sections = listOf("digital", "turbo").mapNotNull { key ->
            msg.optJSONObject(key)?.optJSONObject("actives")?.let { key to it }
        }
        val mergedActives = JSONObject()
        sections.forEach { (_, actives) ->
            val keys = actives.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!mergedActives.has(key)) mergedActives.put(key, actives.opt(key))
            }
        }
        val catalogSection = if (sections.isNotEmpty()) JSONObject().put("actives", mergedActives) else null
        val catalogLabel = sections.joinToString("+") { it.first }.ifBlank { "not-found" }
        BullxDiagnostics.log(
            "Leitura do catálogo de opções Digitais: seção=$catalogLabel; " +
                "chaves-raiz=${msg.keys().asSequence().joinToString(",")}."
        )
        if (catalogSection == null) {
            BullxDiagnostics.log("Catálogo não reconhecido: initialization-data sem digital ou turbo; nenhum ativo será inventado.")
            onAssets(emptyList(), emptyList())
            return
        }
        run {
            val section = catalogSection
            val actives = section.optJSONObject("actives")
            if (actives == null) {
                BullxDiagnostics.log("Seção $catalogLabel recebida sem objeto actives; chaves da seção=${section.keys().asSequence().joinToString(",")}.")
                onAssets(emptyList(), emptyList())
                return
            }
            val keys = actives.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val activeId = key.toIntOrNull() ?: continue
                val item = actives.optJSONObject(key) ?: continue
                val rawName = item.optString("name").ifBlank { key }
                val code = rawName.substringAfter('.', rawName)
                // Exclude every non-OTC instrument before classifying it as available/unavailable.
                if (!isOtcAsset(code, rawName, item)) continue
                val enabled = item.optBoolean("enabled", false)
                val suspended = item.optBoolean("is_suspended", false)
                val schedule = item.optJSONArray("schedule")
                var inSchedule = true
                if (schedule != null && schedule.length() > 0) {
                    inSchedule = false
                    for (i in 0 until schedule.length()) {
                        val slot = schedule.opt(i)
                        val start: Long
                        val end: Long
                        when (slot) {
                            is JSONArray -> {
                                if (slot.length() < 2) continue
                                start = slot.optLong(0, 0L)
                                end = slot.optLong(1, 0L)
                            }
                            is JSONObject -> {
                                start = slot.optLong("open", 0L)
                                end = slot.optLong("close", 0L)
                            }
                            else -> continue
                        }
                        if (start <= now && now <= end) { inSchedule = true; break }
                    }
                }
                val isOpen = enabled && !suspended && inSchedule
                val asset = MarketAsset(code, code.replace('-', ' ').replace('_', ' '), activeId, isOpen)
                if (activeId > 0) {
                    if (isOpen) open[activeId] = asset else closed[activeId] = asset
                }
            }
        }
        // O limite de 80 vale somente para ativos disponíveis. Os indisponíveis
        // são separados à parte e não consomem vagas nem impedem a carga dos abertos.
        val selectedOpen = open.values
            .distinctBy { it.activeId }
            .sortedWith(
                compareByDescending<MarketAsset> { isCurrencyPair(it.code) }
                    .thenBy { it.activeId }
            )
            .take(MAX_AVAILABLE_ASSETS)
        val selectedClosed = closed.values.distinctBy { it.activeId }
        open.clear()
        closed.clear()
        selectedOpen.forEach { open[it.activeId] = it }
        selectedClosed.forEach { closed[it.activeId] = it }
        assetsById = open
        discoveredOpenAssets = open.values.toList()
        discoveredClosedAssets = closed.values.toList()
        BullxDiagnostics.log("Catálogo Bullx: ${discoveredOpenAssets.size} ativo(s) aberto(s), ${discoveredClosedAssets.size} fechado(s)/suspenso(s).")
        onAssets(discoveredOpenAssets, discoveredClosedAssets)
        // Subscribe only to the capped list of open assets. The ID guard
        // prevents catalog refreshes from requesting the same history repeatedly.
        discoveredOpenAssets.forEach(::subscribeAsset)
        BullxDiagnostics.log("Assinaturas de candles ${timeframe.label} enviadas somente para ${discoveredOpenAssets.size} ativos disponíveis; ${discoveredClosedAssets.size} indisponíveis; limite total=$MAX_AVAILABLE_ASSETS; timeframe=${timeframe.label}.")
        if (open.isEmpty()) BullxDiagnostics.log("Nenhum ativo Digital está aberto neste momento.")
    }

    private fun handleMessage(root: JSONObject) {
        val rootName = root.optString("name")
        val rawMsg = root.opt("msg")
        val outerMsg = when (rawMsg) {
            is JSONObject -> rawMsg
            is String -> runCatching { JSONObject(rawMsg) }.getOrNull()
            else -> null
        }
        // Accept both direct events and the sendMessage/subscribeMessage envelope.
        val nestedName = outerMsg?.optString("name").orEmpty()
        val isEnvelope = rootName == "sendMessage" || rootName == "subscribeMessage"
        val name = if (isEnvelope && nestedName.isNotBlank()) nestedName else rootName
        val msg = if (isEnvelope && nestedName.isNotBlank()) {
            outerMsg?.optJSONObject("msg") ?: outerMsg?.optJSONObject("body") ?: outerMsg
        } else outerMsg

        val requestId = root.optString("request_id")
        val requestAssetId = Regex("demex-history-(\\d+)").find(requestId)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val activeId = msg?.optInt("active_id", -1)?.takeIf { it > 0 }
            ?: outerMsg?.optInt("active_id", -1)?.takeIf { it > 0 }
            ?: root.optInt("active_id", -1).takeIf { it > 0 }
            ?: requestAssetId
        val asset = activeId?.let { id -> assetsById[id]?.code }

        if (msg == null) {
            val rootKeys = root.keys().asSequence().joinToString(",")
            val msgType = rawMsg?.javaClass?.simpleName ?: "ausente"
            BullxDiagnostics.log("Diagnóstico da resposta '$name': campos raiz=$rootKeys; tipo de msg=$msgType; início de msg=${rawMsg?.toString()?.take(240) ?: "ausente"}.")
            return
        }

        when (name) {
            "initialization-data" -> {
                val containers = listOf("digital", "turbo").mapNotNull { key -> msg.optJSONObject(key)?.let { key to it } }
                BullxDiagnostics.log(
                    "Estrutura do catálogo: chaves-raiz=${msg.keys().asSequence().joinToString(",")}; " +
                        "seções=${containers.map { it.first }}; total-actives=${containers.sumOf { it.second.optJSONObject("actives")?.length() ?: 0 }}."
                )
                parseAssetCatalog(msg)
            }
            "candles" -> {
                val payload = sequenceOf("candles", "data", "history", "result").mapNotNull { key -> msg.opt(key) }.firstOrNull()
                val parsed = when (payload) {
                    is JSONArray -> parseCandles(payload)
                    is JSONObject -> {
                        val nested = sequenceOf("candles", "data", "history", "items").mapNotNull { key -> payload.opt(key) }.firstOrNull()
                        when (nested) {
                            is JSONArray -> parseCandles(nested)
                            is JSONObject -> parseCandleMap(nested)
                            else -> parseCandleMap(payload)
                        }
                    }
                    else -> parseCandleMap(msg)
                }
                BullxDiagnostics.log(
                    "Histórico Bullx recebido: ativo=${asset ?: "não identificado"}; request_id=${requestId.ifBlank { "ausente" }}; " +
                        "tipo=${payload?.javaClass?.simpleName ?: "msg-direta"}; chaves=${msg.keys().asSequence().joinToString(",")}; " +
                        "candles válidos=${parsed.size}; amostra=${msg.toString().take(320)}."
                )
                if (asset != null && parsed.isNotEmpty()) onCandles(asset, parsed, false)
                else if (asset == null) BullxDiagnostics.log("Histórico recebido sem identificação do ativo; não será associado a um par incorreto.")
            }
            "candle-generated" -> {
                if (asset == null) return
                val candle = parseCandle(msg) ?: return
                BullxDiagnostics.log("Atualização de candle recebida para $asset.")
                onCandles(asset, listOf(candle), true)
            }
            "candles-generated" -> {
                if (asset == null) return
                val payload = msg.opt("candles")
                val parsed = when (payload) {
                    is JSONObject -> parseCandleMap(payload)
                    is JSONArray -> parseCandles(payload)
                    else -> emptyList()
                }
                BullxDiagnostics.log("Candles gerados recebidos para $asset: ${parsed.size} válidos.")
                if (parsed.isNotEmpty()) onCandles(asset, parsed, true)
            }
            else -> BullxDiagnostics.log("Mensagem '$name' recebida; campos de msg=${msg.keys().asSequence().joinToString(",")}.")
        }
    }

    private fun parseCandleMap(candles: JSONObject): List<BrokerCandle> {
        val result = mutableListOf<BrokerCandle>()
        val keys = candles.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = candles.optJSONObject(key) ?: continue
            parseCandle(item, key.toLongOrNull())?.let(result::add)
        }
        return result.sortedBy { it.timestampSeconds }
    }

    private fun parseCandles(array: JSONArray): List<BrokerCandle> =
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            parseCandle(item)
        }

    private fun parseCandle(item: JSONObject, timestampFallback: Long? = null): BrokerCandle? {
        val time = item.optLong("from", 0L).takeIf { it > 0L }
            ?: item.optLong("at", 0L).takeIf { it > 0L }
            ?: item.optLong("timestamp", 0L).takeIf { it > 0L }
            ?: timestampFallback
            ?: 0L
        val open = item.optDouble("open", Double.NaN)
        val high = item.optDouble("max", item.optDouble("high", Double.NaN))
        val low = item.optDouble("min", item.optDouble("low", Double.NaN))
        val explicitClose = item.optDouble("close", item.optDouble("value", Double.NaN))
        // Some Bullx candle snapshots omit close. Only accept phase as close
        // when it is genuinely numeric and lies inside the reported candle range.
        val phaseClose = item.optDouble("phase", Double.NaN)
        val close = when {
            explicitClose.isFinite() -> explicitClose
            phaseClose.isFinite() && low.isFinite() && high.isFinite() &&
                phaseClose >= low && phaseClose <= high -> phaseClose
            else -> Double.NaN
        }
        if (time <= 0L || !open.isFinite() || !close.isFinite() ||
            !high.isFinite() || !low.isFinite() || high < low) return null
        return BrokerCandle(time, open, high, low, close)
    }

    fun close() {
        socket?.close(1000, "DEMEX disconnect")
        socket = null
        sessionId = null
        assetsById = emptyMap()
        discoveredOpenAssets = emptyList()
        discoveredClosedAssets = emptyList()
        subscribedAssetIds.clear()
        onStatus(Status.DISCONNECTED)
    }
}

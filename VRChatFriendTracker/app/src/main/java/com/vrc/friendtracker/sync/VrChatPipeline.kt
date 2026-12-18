package com.vrc.friendtracker.sync

import com.vrc.friendtracker.data.api.Network
import com.vrc.friendtracker.data.repo.SettingsRepo
import com.vrc.friendtracker.data.security.TokenStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * VRChat Pipeline is an event channel used by VRCX and the official client.
 * It is not a replacement for the REST list: it is a best-effort accelerator.
 * Every connection failure falls back to the existing 5s friend poll.
 */
class VrChatPipeline(
    private val tokenStore: TokenStore,
    private val settingsRepo: SettingsRepo,
    private val onEvent: suspend (String, JsonObject) -> Unit,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null

    @Volatile
    private var running = false

    @Volatile
    private var connected = false

    private var attempt = 0

    fun start() {
        if (tokenStore.authToken == null) return
        synchronized(this) {
            running = true
            if (socket != null || reconnectJob?.isActive == true) return
            connect()
        }
    }

    fun stop() {
        synchronized(this) {
            running = false
            reconnectJob?.cancel()
            reconnectJob = null
            socket?.close(1000, "logout")
            socket = null
            connected = false
        }
    }

    private fun connect() {
        val token = tokenStore.authToken
        if (!running || token.isNullOrBlank()) return
        val endpoint = "wss://pipeline.vrchat.cloud/?authToken=" +
            URLEncoder.encode(token, "UTF-8")
        val request = Request.Builder()
            .url(endpoint)
            .header("User-Agent", Network.USER_AGENT)
            .header("Origin", "https://vrchat.com")
            .header(
                "Cookie",
                buildString {
                    append("auth=").append(token)
                    tokenStore.twoFactorToken?.let { append("; twoFactorAuth=").append(it) }
                },
            )
            .build()
        settingsRepo.logDiagnostic("PIPE", "连接实时事件通道")
        socket = client.newWebSocket(request, listener)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            connected = true
            attempt = 0
            settingsRepo.logDiagnostic("PIPE", "实时事件通道已连接")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleMessage(text)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            synchronized(this@VrChatPipeline) { socket = null }
            scheduleReconnect("closed $code")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            connected = false
            synchronized(this@VrChatPipeline) { socket = null }
            scheduleReconnect(t.message ?: response?.code?.toString() ?: "network")
        }
    }

    private fun handleMessage(text: String) {
        try {
            val root = Network.json.parseToJsonElement(text).jsonObject
            val type = root["type"]?.jsonPrimitive?.contentOrNull ?: return
            val content = root["content"] as? JsonObject ?: return
            scope.launch {
                try {
                    onEvent(type, content)
                } catch (e: Exception) {
                    settingsRepo.logDiagnostic(
                        "PIPE",
                        "事件处理失败 $type: " + (e.message ?: e.javaClass.simpleName),
                    )
                }
            }
        } catch (e: Exception) {
            settingsRepo.logDiagnostic("PIPE", "消息解析失败: " + (e.message ?: "格式错误"))
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (!running || tokenStore.authToken == null) return
        synchronized(this) {
            if (reconnectJob?.isActive == true) return
            attempt++
            if (attempt <= 3 || attempt % 10 == 0) {
                settingsRepo.logDiagnostic("PIPE", "连接断开($reason)，准备重连 #$attempt")
            }
            val waitMs = (5_000L shl (attempt - 1).coerceAtMost(4))
                .coerceAtMost(60_000L)
            reconnectJob = scope.launch {
                delay(waitMs)
                if (running) connect()
            }
        }
    }
}

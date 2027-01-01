package cn.evolvefield.onebot.client.connection

import cn.evolvefield.onebot.client.config.BotConfig
import cn.evolvefield.onebot.client.core.Bot
import cn.evolvefield.onebot.client.handler.ActionHandler
import cn.evolvefield.onebot.client.handler.EventHolder
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import net.mamoe.mirai.event.events.BotOfflineEvent
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake
import org.slf4j.Logger
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

/**
 * Project: onebot-client
 * Author: cnlimiter
 * Date: 2023/4/4 2:20
 * Description:
 */
internal class WSClient(
    override val scope: CoroutineScope,
    private val config: BotConfig,
    uri: URI,
    override val logger: Logger,
    override val actionHandler: ActionHandler,
    private val retryTimes: Int = 5,
    private val retryWaitMills: Long = 5000L,
    private val retryRestMills: Long = 60000L,
    header: Map<String, String> = mapOf(),
) : WebSocketClient(uri, Draft_6455(), header, 10_000), IAdapter {
    internal var botConsumer: suspend (Bot) -> Unit = {}
    override val eventsHolder: MutableMap<Long, MutableList<EventHolder>> = mutableMapOf()
    private val startLock = Any()
    private val connectDef = CompletableDeferred<Boolean>()
    private val socketEvents = Channel<Boolean>(Channel.UNLIMITED)
    private val manualRetry = Channel<Unit>(Channel.CONFLATED)
    private var loginBot: Bot? = null
    private var stopped = false
    private var stoppedActively = false
    private val connectionJob = (config.parentJob?.let { scope + it } ?: scope)
        .launch(Dispatchers.IO, start = CoroutineStart.LAZY) { runConnectionLoop() }

    init {
        connectionLostTimeout = Math.max(0, config.heartbeatCheckSeconds)
        setDnsResolver { address ->
            // 此时库已创建 socket；即使停止早于 socket 创建，也不再发起 TCP 连接。
            synchronized(startLock) {
                if (stopped || !connectionJob.isActive) {
                    runCatching { socket?.close() }
                    throw UnknownHostException("WebSocket 连接已停止")
                }
            }
            InetAddress.getByName(address.host)
        }
        @OptIn(InternalCoroutinesApi::class)
        connectionJob.invokeOnCompletion(onCancelling = true) { finish(active = it is CancellationException) }
    }

    suspend fun createBot(): Bot {
        val bot = Bot(this, this, config, actionHandler)
        botConsumer.invoke(bot)
        val active = synchronized(startLock) {
            if (!stopped) {
                loginBot = bot
                return bot
            }
            stoppedActively
        }
        notifyOffline(bot, active)
        return bot
    }

    suspend fun connectSuspend(): Boolean {
        connectionJob.start()
        return try {
            connectDef.await()
        } catch (e: CancellationException) {
            stop()
            throw e
        }
    }

    fun requestReconnect(): Boolean = manualRetry.trySend(Unit).isSuccess

    fun stop() {
        connectionJob.cancel()
        finish(active = true)
    }

    override fun connect() {
        synchronized(startLock) {
            if (!stopped && connectionJob.isActive) super.connect()
        }
    }

    override fun onOpen(handshakedata: ServerHandshake) {
        if (!connectionJob.isActive || !socketEvents.trySend(true).isSuccess) {
            super.close()
            return
        }
        logger.info("▌ 已连接到服务器 ┈━═☆")
    }

    override fun onMessage(message: String) = onReceiveMessage(message)

    override fun onClose(code: Int, reason: String, remote: Boolean) {
        logger.info(
            "▌ 服务器连接因 {} 已关闭 (关闭码: {})",
            reason.ifEmpty { "未知原因" },
            CloseCode.valueOf(code) ?: code
        )
        unlockMutex()

        socketEvents.trySend(false)
    }

    private suspend fun runConnectionLoop() {
        var attempts = 0
        try {
            connect()
            while (currentCoroutineContext().isActive) {
                var manual = false
                if (socketEvents.receive()) {
                    attempts = 0
                    connectDef.complete(true)
                    manual = select {
                        socketEvents.onReceive { false }
                        manualRetry.onReceive { true }
                    }
                    if (manual) {
                        super.close()
                        // 协议端不回应关闭握手时，也不能永远卡在手动重连。
                        if (withTimeoutOrNull(5_000) { socketEvents.receive() } == null) {
                            socket?.close()
                            socketEvents.receive()
                        }
                    }
                }

                if (!manual) manual = manualRetry.tryReceive().isSuccess
                if (!manual) {
                    val wait = when {
                        retryTimes < 1 || retryWaitMills < 0 -> {
                            logger.warn("连接失败，未开启自动重连，放弃连接")
                            return
                        }
                        attempts < retryTimes -> {
                            logger.warn("等待 ${String.format("%.1f", retryWaitMills / 1000.0)} 秒后重连 (第 ${attempts + 1}/$retryTimes 次)")
                            retryWaitMills
                        }
                        retryRestMills < 0 -> {
                            logger.warn("重连次数耗尽，放弃重试")
                            return
                        }
                        else -> {
                            attempts = 0
                            logger.warn("重连次数耗尽，休息 ${String.format("%.1f", retryRestMills / 1000.0)} 秒后重试")
                            retryRestMills
                        }
                    }
                    manual = withTimeoutOrNull(wait) { manualRetry.receive() } != null
                }

                if (manual) attempts = 0 else attempts++
                currentCoroutineContext().ensureActive()
                logger.info("正在重连...")
                super.reconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("WebSocket 连接流程异常，停止重试", e)
        }
    }

    private fun finish(active: Boolean) {
        val bot = synchronized(startLock) {
            if (stopped) return
            stopped = true
            stoppedActively = active
            loginBot.also { loginBot = null }
        }
        manualRetry.close()
        socketEvents.close()
        connectDef.complete(false)
        if (isOpen) super.close()
        runCatching { socket?.close() }
        bot?.let { notifyOffline(it, active) }
    }

    private fun notifyOffline(bot: Bot, active: Boolean) {
        bot.eventDispatcher {
            broadcastAsync(if (active) BotOfflineEvent.Active(it, null) else BotOfflineEvent.Dropped(it, null))
        }
    }

    override fun onError(ex: Exception) {
        logger.error("▌ 出现错误 {} 或未连接 ┈━═☆", ex.localizedMessage)
    }

    companion object {
        suspend fun createAndConnect(
            scope: CoroutineScope,
            config: BotConfig,
            uri: URI,
            logger: Logger,
            actionHandler: ActionHandler,
            retryTimes: Int,
            retryWaitMills: Long,
            retryRestMills: Long,
            header: Map<String, String> = mapOf()
        ): WSClient? {
            val ws =
                WSClient(scope, config, uri, logger, actionHandler, retryTimes, retryWaitMills, retryRestMills, header)
            return ws.takeIf { ws.connectSuspend() }
        }

        fun create(
            scope: CoroutineScope,
            config: BotConfig,
            uri: URI,
            logger: Logger,
            actionHandler: ActionHandler,
            retryTimes: Int,
            retryWaitMills: Long,
            retryRestMills: Long,
            header: Map<String, String> = mapOf()
        ): WSClient {
            return WSClient(
                scope,
                config,
                uri,
                logger,
                actionHandler,
                retryTimes,
                retryWaitMills,
                retryRestMills,
                header
            )
        }
    }
}

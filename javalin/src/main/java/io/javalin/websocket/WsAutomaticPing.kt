package io.javalin.websocket

import io.javalin.util.ConcurrencyUtil
import io.javalin.util.javalinLazy
import kotlin.LazyThreadSafetyMode.SYNCHRONIZED
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

object PingManager {

    private val executor: ScheduledExecutorService by javalinLazy(SYNCHRONIZED) { ConcurrencyUtil.newSingleThreadScheduledExecutor("JavalinWebSocketPingThread") }
    internal val pingFutures: ConcurrentHashMap<WsContext, ScheduledFuture<*>> by javalinLazy(SYNCHRONIZED) { ConcurrentHashMap() }

    fun enableAutomaticPings(ctx: WsContext, interval: Long, unit: TimeUnit) {
        pingFutures.compute(ctx) { _, existing ->
            existing?.cancel(false)
            executor.scheduleAtFixedRate({ ctx.sendPing() }, interval, interval, unit)
        }
    }

    fun disableAutomaticPings(ctx: WsContext) {
        pingFutures.remove(ctx)?.cancel(false)
    }

}

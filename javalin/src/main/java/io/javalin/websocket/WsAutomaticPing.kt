package io.javalin.websocket

import io.javalin.config.Key
import io.javalin.util.ConcurrencyUtil
import io.javalin.util.javalinLazy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Per-app state for automatic websocket pings. One instance is registered in the
 * app's appData; its executor is shut down on SERVER_STOPPED (see [io.javalin.config.JavalinState]).
 */
class WsPingManager {

    companion object {
        @JvmStatic val WsPingManagerKey = Key<WsPingManager>("javalin-ws-ping-manager")
    }

    private val executor: ScheduledExecutorService by javalinLazy { ConcurrencyUtil.newSingleThreadScheduledExecutor("JavalinWebSocketPingThread") }
    internal val pingFutures: ConcurrentHashMap<WsContext, ScheduledFuture<*>> by javalinLazy { ConcurrentHashMap() }

    fun enableAutomaticPings(ctx: WsContext, interval: Long, unit: TimeUnit) {
        pingFutures.compute(ctx) { _, existing ->
            existing?.cancel(false)
            executor.scheduleAtFixedRate({ ctx.sendPing() }, interval, interval, unit)
        }
    }

    fun disableAutomaticPings(ctx: WsContext) {
        pingFutures.remove(ctx)?.cancel(false)
    }

    /** Cancels all ping futures and terminates the ping thread. Called once on SERVER_STOPPED. */
    internal fun shutdown() {
        pingFutures.values.forEach { it.cancel(false) }
        pingFutures.clear()
        // safe for a never-used manager: a fresh pool spawns no thread, shutdownNow keeps it that way
        executor.shutdownNow()
    }

}

/** Facade for the app-scoped ping state, kept for source compatibility. */
object PingManager {
    private fun manager(ctx: WsContext): WsPingManager = ctx.upgradeCtx.appData(WsPingManager.WsPingManagerKey)

    @JvmStatic
    fun enableAutomaticPings(ctx: WsContext, interval: Long, unit: TimeUnit) = manager(ctx).enableAutomaticPings(ctx, interval, unit)

    @JvmStatic
    fun disableAutomaticPings(ctx: WsContext) = manager(ctx).disableAutomaticPings(ctx)
}

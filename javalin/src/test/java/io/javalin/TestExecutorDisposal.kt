/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */
package io.javalin

import io.javalin.testing.HttpUtil
import io.javalin.websocket.WsClient
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.jetty.websocket.client.ClientUpgradeRequest
import org.eclipse.jetty.websocket.client.WebSocketClient
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Item 3 of the Javalin 8 audit (#2628): Javalin-owned executors must be shut down on
 * stop(), so repeated create/start/stop cycles don't accumulate live threads.
 * Uses the same named-thread assertions as the rate limiter shutdown test (#2722).
 */
class TestExecutorDisposal {

    private fun liveThreadNames(prefix: String): List<String> =
        Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith(prefix) }.map { it.name }

    private fun awaitNoLiveThreads(prefix: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (liveThreadNames(prefix).isNotEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        assertThat(liveThreadNames(prefix)).describedAs("live threads starting with '$prefix'").isEmpty()
    }

    @Test
    fun `ws ping executor does not survive server stop`() {
        val app = Javalin.create { cfg ->
            cfg.routes.ws("/ws") { ws -> ws.onConnect { ctx -> ctx.enableAutomaticPings(20, TimeUnit.MILLISECONDS) } }
        }.start(0)
        val wsClient = WebSocketClient()
        try {
            wsClient.start()
            val client = WsClient()
            wsClient.connect(client, ClientUpgradeRequest(URI("ws://localhost:${app.port()}/ws"))).get(5, TimeUnit.SECONDS)
            assertThat(client.nextPing()).isNotNull() // proves the ping thread is up
            assertThat(liveThreadNames("JavalinWebSocketPingThread")).describedAs("ping thread should be live while pings run").isNotEmpty()
            client.close()
            wsClient.stop()
            app.stop()
            awaitNoLiveThreads("JavalinWebSocketPingThread")
        } finally {
            runCatching { wsClient.stop() }
            runCatching { app.stop() }
        }
    }

    @Test
    fun `async and piped streaming pools do not survive server stop cycles`() {
        repeat(2) { cycle ->
            val app = Javalin.create { cfg ->
                cfg.routes.get("/async") { ctx -> ctx.async { ctx.result("ok") } }
                cfg.routes.get("/stream") { ctx -> ctx.jsonStream(listOf("a", "b")) }
            }.start(0)
            val http = HttpUtil(app.port())
            assertThat(http.getBody("/async")).isEqualTo("ok")
            assertThat(http.getBody("/stream")).isEqualTo("""["a","b"]""")
            assertThat(liveThreadNames("JavalinDefaultAsyncThreadPool")).describedAs("cycle $cycle: async pool thread should be live right after use").isNotEmpty()
            assertThat(liveThreadNames("JavalinPipedStreamingThreadPool")).describedAs("cycle $cycle: piped streaming thread should be live right after use").isNotEmpty()
            app.stop()
            awaitNoLiveThreads("JavalinDefaultAsyncThreadPool")
            awaitNoLiveThreads("JavalinPipedStreamingThreadPool")
        }
    }

}

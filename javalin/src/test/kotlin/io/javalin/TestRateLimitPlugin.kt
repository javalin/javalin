/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin

import io.javalin.http.Header.X_FORWARDED_FOR
import io.javalin.http.HttpStatus.OK
import io.javalin.http.HttpStatus.TOO_MANY_REQUESTS
import io.javalin.http.HttpResponseException
import io.javalin.http.TooManyRequestsResponse
import io.javalin.plugin.bundled.RateLimitPlugin
import io.javalin.testing.TestUtil
import io.javalin.testing.httpCode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class TestRateLimitPlugin {

    @Test
    fun `a zero request limit rejects the first request`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/zero") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(0, TimeUnit.HOURS)
                ctx.result("OK")
            }
        }
    ) { _, http ->
        assertThat(http.get("/zero").httpCode()).isEqualTo(TOO_MANY_REQUESTS)
        assertThat(http.get("/zero").httpCode()).isEqualTo(TOO_MANY_REQUESTS)
    }

    @Test
    fun `rate limiting kicks in when request limit is exceeded`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(3, TimeUnit.HOURS)
                ctx.result("OK")
            }
        }
    ) { _, http ->
        repeat(3) { assertThat(http.get("/").httpCode()).isEqualTo(OK) }
        assertThat(http.get("/").httpCode()).isEqualTo(TOO_MANY_REQUESTS)
    }

    @Test
    fun `rate limiting throws generic HttpResponseException by default`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(1, TimeUnit.HOURS)
                ctx.result("OK")
            }
            config.routes.exception(HttpResponseException::class.java) { e, ctx ->
                ctx.result(e.javaClass.simpleName)
            }
        }
    ) { _, http ->
        assertThat(http.get("/").httpCode()).isEqualTo(OK)
        assertThat(http.getBody("/")).isEqualTo("HttpResponseException")
    }

    @Test
    fun `rate limiting exception can be configured`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { cfg ->
                cfg.exceptionFunction = { _, _ -> TooManyRequestsResponse() }
            })
            config.routes.get("/") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(1, TimeUnit.HOURS)
                ctx.result("OK")
            }
            config.routes.exception(TooManyRequestsResponse::class.java) { e, ctx ->
                ctx.result(e.javaClass.simpleName)
            }
        }
    ) { _, http ->
        assertThat(http.get("/").httpCode()).isEqualTo(OK)
        assertThat(http.getBody("/")).isEqualTo("TooManyRequestsResponse")
    }

    @Test
    fun `rate limiting is scoped to path and method`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/api") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(2, TimeUnit.HOURS)
                ctx.result("OK")
            }
            config.routes.post("/api") { ctx -> ctx.result("post ok") }
            config.routes.get("/other") { ctx -> ctx.result("other ok") }
        }
    ) { _, http ->
        repeat(2) { assertThat(http.get("/api").httpCode()).isEqualTo(OK) }
        assertThat(http.get("/api").httpCode()).isEqualTo(TOO_MANY_REQUESTS)
        assertThat(http.post("/api").asString().httpCode()).isEqualTo(OK)
        assertThat(http.get("/other").httpCode()).isEqualTo(OK)
    }

    @Test
    fun `rate limiting works for dynamic paths`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/users/{id}") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(2, TimeUnit.HOURS)
                ctx.result("OK")
            }
        }
    ) { _, http ->
        assertThat(http.get("/users/1").httpCode()).isEqualTo(OK)
        assertThat(http.get("/users/2").httpCode()).isEqualTo(OK)
        assertThat(http.get("/users/3").httpCode()).isEqualTo(TOO_MANY_REQUESTS)
    }

    @Test
    fun `rate limiter is cleared by scheduled executor`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(1, TimeUnit.MILLISECONDS)
                ctx.result("OK")
            }
        }
    ) { _, http ->
        assertThat(http.get("/").httpCode()).isEqualTo(OK)
        Thread.sleep(50)
        assertThat(http.get("/").httpCode()).isEqualTo(OK)
    }

    @Test
    fun `custom key function can be configured`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { cfg ->
                cfg.keyFunction = { ctx -> ctx.path() }
            })
            config.routes.get("/api") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(2, TimeUnit.HOURS)
                ctx.result("OK")
            }
            config.routes.post("/api") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(2, TimeUnit.HOURS)
                ctx.result("OK")
            }
        }
    ) { _, http ->
        assertThat(http.get("/api").httpCode()).isEqualTo(OK)
        assertThat(http.post("/api").asString().httpCode()).isEqualTo(OK)
        assertThat(http.get("/api").httpCode()).isEqualTo(TOO_MANY_REQUESTS)
        assertThat(http.post("/api").asString().httpCode()).isEqualTo(TOO_MANY_REQUESTS)
    }

    @Test
    fun `getCurrentCount returns correct count`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/count") { ctx ->
                val currentCount = ctx.with(RateLimitPlugin::class).getCurrentCount(TimeUnit.HOURS)
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(5, TimeUnit.HOURS)
                ctx.result("Count: $currentCount")
            }
        }
    ) { _, http ->
        assertThat(http.getBody("/count")).isEqualTo("Count: 0")
        assertThat(http.getBody("/count")).isEqualTo("Count: 1")
        assertThat(http.getBody("/count")).isEqualTo("Count: 2")
    }

    @Test
    fun `X-Forwarded-For header is ignored by default`() = TestUtil.test(
        Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(1, TimeUnit.HOURS)
                ctx.result("OK")
            }
        }
    ) { _, http ->
        assertThat(http.get("/").httpCode()).isEqualTo(OK)
        assertThat(http.get("/").httpCode()).isEqualTo(TOO_MANY_REQUESTS)
        assertThat(http.get("/", mapOf(X_FORWARDED_FOR to "1.2.3.4")).httpCode()).isEqualTo(TOO_MANY_REQUESTS)
        assertThat(http.get("/", mapOf(X_FORWARDED_FOR to "5.6.7.8")).httpCode()).isEqualTo(TOO_MANY_REQUESTS)
    }

    @Test
    fun `configured contextResolver ip is used for the key`() = TestUtil.test(
        Javalin.create { config ->
            // behind one trusted proxy, the last entry is the client address
            config.contextResolver.ip = { ctx ->
                ctx.header(X_FORWARDED_FOR)?.substringAfterLast(",")?.trim() ?: ctx.req().remoteAddr
            }
            config.registerPlugin(RateLimitPlugin { })
            config.routes.get("/") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(1, TimeUnit.HOURS)
                ctx.result("OK")
            }
        }
    ) { _, http ->
        assertThat(http.get("/", mapOf(X_FORWARDED_FOR to "spoofed, 1.2.3.4")).httpCode()).isEqualTo(OK)
        assertThat(http.get("/", mapOf(X_FORWARDED_FOR to "other-spoof, 1.2.3.4")).httpCode()).isEqualTo(TOO_MANY_REQUESTS)
        assertThat(http.get("/", mapOf(X_FORWARDED_FOR to "spoofed, 5.6.7.8")).httpCode()).isEqualTo(OK)
    }

    @Test
    fun `rate limit executor thread is shut down when server stops`() {
        val executorName = "TestRateLimitStop-${System.nanoTime()}"
        val app = Javalin.create { config ->
            config.registerPlugin(RateLimitPlugin { it.executorName = executorName })
            config.routes.get("/") { ctx ->
                ctx.with(RateLimitPlugin::class).requestPerTimeUnit(10, TimeUnit.MINUTES)
                ctx.result("OK")
            }
        }.start(0)

        val http = io.javalin.testing.HttpUtil(app.port())
        assertThat(http.getBody("/")).isEqualTo("OK")

        assertThat(Thread.getAllStackTraces().keys.any { it.isAlive && it.name.startsWith(executorName) }).isTrue()

        app.stop()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (Thread.getAllStackTraces().keys.any { it.isAlive && it.name.startsWith(executorName) } && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        assertThat(Thread.getAllStackTraces().keys.none { it.isAlive && it.name.startsWith(executorName) }).isTrue()
    }
}

package io.javalin

import io.javalin.json.JavalinJackson
import io.javalin.json.JavalinJackson3
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class TestConcurrentStartup {

    @Test
    fun `concurrent JavalinJackson mapper initialization is thread-safe`() {
        val threads = 16
        val executor = Executors.newFixedThreadPool(threads)
        try {
            repeat(50) { iteration ->
                val jackson = JavalinJackson()
                val barrier = CyclicBarrier(threads)
                val errors = Collections.synchronizedList(mutableListOf<Throwable>())
                val mappers = Collections.synchronizedSet(mutableSetOf<Any>())

                val futures = (0 until threads).map {
                    executor.submit {
                        try {
                            barrier.await()
                            mappers.add(jackson.mapper)
                        } catch (t: Throwable) {
                            errors.add(t)
                        }
                    }
                }
                futures.forEach { it.get(10, TimeUnit.SECONDS) }

                assertThat(errors)
                    .`as`("iteration %d errors", iteration)
                    .isEmpty()
                assertThat(mappers)
                    .`as`("iteration %d distinct mappers", iteration)
                    .hasSize(1)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent JavalinJackson3 mapper initialization is thread-safe`() {
        val threads = 16
        val executor = Executors.newFixedThreadPool(threads)
        try {
            repeat(50) { iteration ->
                val jackson3 = JavalinJackson3()
                val barrier = CyclicBarrier(threads)
                val errors = Collections.synchronizedList(mutableListOf<Throwable>())
                val mappers = Collections.synchronizedSet(mutableSetOf<Any>())

                val futures = (0 until threads).map {
                    executor.submit {
                        try {
                            barrier.await()
                            mappers.add(jackson3.mapper)
                        } catch (t: Throwable) {
                            errors.add(t)
                        }
                    }
                }
                futures.forEach { it.get(10, TimeUnit.SECONDS) }

                assertThat(errors)
                    .`as`("iteration %d errors", iteration)
                    .isEmpty()
                assertThat(mappers)
                    .`as`("iteration %d distinct mappers", iteration)
                    .hasSize(1)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent cold-start json requests never return 500`() {
        val threads = 16
        val executor = Executors.newFixedThreadPool(threads)
        val httpClient = HttpClient.newHttpClient()
        try {
            repeat(10) { iteration ->
                val app = Javalin.create { config ->
                    config.routes.get("/json") { ctx -> ctx.json(mapOf("ok" to true)) }
                }.start(0)
                try {
                    val uri = URI.create("http://127.0.0.1:${app.port()}/json")
                    val barrier = CyclicBarrier(threads)
                    val errors = Collections.synchronizedList(mutableListOf<Throwable>())
                    val statuses = Collections.synchronizedList(mutableListOf<Int>())

                    val futures = (0 until threads).map {
                        executor.submit {
                            try {
                                val request = HttpRequest.newBuilder(uri).GET().build()
                                barrier.await()
                                val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
                                statuses.add(response.statusCode())
                            } catch (t: Throwable) {
                                errors.add(t)
                            }
                        }
                    }
                    futures.forEach { it.get(15, TimeUnit.SECONDS) }

                    assertThat(errors)
                        .`as`("iteration %d errors", iteration)
                        .isEmpty()
                    assertThat(statuses)
                        .`as`("iteration %d statuses", iteration)
                        .containsOnly(200)
                } finally {
                    app.stop()
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

}

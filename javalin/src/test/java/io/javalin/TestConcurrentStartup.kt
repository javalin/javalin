package io.javalin

import io.javalin.json.JavalinJackson
import io.javalin.json.JavalinJackson3
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class TestConcurrentStartup {

    @Test
    fun `concurrent mapper initialization returns a single instance`() {
        val threads = 16
        val executor = Executors.newFixedThreadPool(threads)
        val mapperFactories = listOf<() -> () -> Any>(
            { val jackson = JavalinJackson(); { jackson.mapper } },
            { val jackson3 = JavalinJackson3(); { jackson3.mapper } },
        )
        try {
            for (createGetter in mapperFactories) {
                repeat(50) {
                    val getMapper = createGetter()
                    val barrier = CyclicBarrier(threads)
                    val futures = (0 until threads).map {
                        executor.submit(Callable { barrier.await(); getMapper() })
                    }
                    val mappers = futures.map { it.get(10, TimeUnit.SECONDS) }
                    assertThat(mappers).allMatch { it === mappers.first() }
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

}

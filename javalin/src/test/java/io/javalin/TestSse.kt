package io.javalin

import io.javalin.apibuilder.ApiBuilder.path
import io.javalin.apibuilder.ApiBuilder.sse
import io.javalin.http.Header
import io.javalin.http.HttpStatus.OK
import io.javalin.http.sse.SseClient
import io.javalin.security.RouteRole
import io.javalin.testing.SerializableObject
import io.javalin.testing.TestUtil

import io.javalin.testing.httpCode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TestSse {

    private val event = "HI"
    private val data = "Hello, world!"

    private fun SseClient.doAndClose(runnable: Runnable) = runnable.run().also { this.close() }

    @Test
    fun `sending events works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, data) } }
        val body = http.sse("/sse").get().body
        assertThat(body).contains("event: $event")
        assertThat(body).contains("data: $data")
    }

    @Test
    fun `sending input stream works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, "MY DATA".byteInputStream()) } }
        assertThat(http.sse("/sse").get().body).contains("data: MY DATA")
    }

    @Test
    fun `sending json works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, SerializableObject()) } }
        assertThat(http.sse("/sse").get().body).contains("""data: {"value1":"FirstValue","value2":"SecondValue"}""")
    }

    @Test
    fun `sending events with ID works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, data, id = "SOME_ID") } }
        val body = http.sse("/sse").get().body
        assertThat(body).contains("id: SOME_ID")
        assertThat(body).contains("event: $event")
        assertThat(body).contains("data: $data")
    }

    @Test
    fun `sending events to multiple clients works`() = TestUtil.test { app, http ->
        val eventSources: MutableList<SseClient> = ArrayList()
        app.unsafe.routes.sse("/sse") {
            eventSources.add(it)
            it.sendEvent(event, data + eventSources.size)
            it.close()
        }
        val bodyClient1 = http.sse("/sse").get().body
        val bodyClient2 = http.sse("/sse").get().body
        assertThat(bodyClient1).isNotEqualTo(bodyClient2)
        assertThat(eventSources[0]).isNotEqualTo(eventSources[1])
    }

    @Test
    fun `all headers are correctly configured`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, data) } }
        val headers = http.sse("/sse").get().headers // Headers extends HashMap<String, List<String>>
        assertThat(headers.getFirst(Header.CONNECTION)).containsIgnoringCase("close")
        assertThat(headers.getFirst(Header.CONTENT_TYPE)).containsIgnoringCase("text/event-stream")
        assertThat(headers.getFirst(Header.CONTENT_TYPE)).containsIgnoringCase("charset=utf-8")
        assertThat(headers.getFirst(Header.CACHE_CONTROL)).containsIgnoringCase("no-cache")
    }

    @Test
    fun `can check if SseClient has been terminated`() = TestUtil.test { app, http ->
        var terminated = false
        app.unsafe.routes.sse("/sse") {
            it.close()
            terminated = it.terminated()
        }
        http.sse("/sse").get().body
        assertThat(terminated).isTrue()
    }

    @Test
    fun `default http status is 200`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, data) } }
        val status = http.sse("/sse").get().httpCode()
        assertThat(status).isEqualTo(OK)
    }

    @Test
    fun `getting queryParam in sse handler works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, it.ctx().queryParam("qp")!!) } }
        val body = http.sse("/sse?qp=my-qp").get().body
        assertThat(body).contains("event: $event")
        assertThat(body).contains("data: " + "my-qp")
    }

    @Test
    fun `sending Comment works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendComment("test comment works") } }
        val body = http.sse("/sse?qp=my-qp").get().body
        assertThat(body).isEqualTo(": test comment works\n")
    }

    @Test
    fun `sending empty Comment works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendComment("") } }
        val body = http.sse("/sse?qp=my-qp").get().body
        assertThat(body).isEqualTo(": \n")
    }

    @Test
    fun `sending multi line Comment works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendComment("a\nb") } }
        val body = http.sse("/sse?qp=my-qp").get().body
        assertThat(body).isEqualTo(": a\n: b\n")
    }

    @Test
    fun `sending multi line data works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent("a\nb") } }
        val body = http.sse("/sse").get().body
        assertThat(body).isEqualTo("event: message\ndata: a\ndata: b\n\n")
    }

    @Test
    fun `sending event with empty data works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent("done", "") } }
        val body = http.sse("/sse").get().body
        assertThat(body).isEqualTo("event: done\ndata: \n\n")
    }

    @Test
    fun `sending event with empty input stream works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent("done", "".byteInputStream()) } }
        val body = http.sse("/sse").get().body
        assertThat(body).isEqualTo("event: done\ndata: \n\n")
    }

    @Test
    fun `sending empty plain data works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendData("") } }
        val body = http.sse("/sse").get().body
        assertThat(body).isEqualTo("data: \n\n")
    }

    @Test
    fun `event name with newline is stripped to prevent SSE injection`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent("evil\ndata: injected", "payload") } }
        val body = http.sse("/sse").get().body
        // Newline must be stripped so the attacker cannot close the event line
        // and inject an extra `data:` frame.
        assertThat(body).contains("event: evildata: injected\n")
        assertThat(body).doesNotContain("evil\n")
    }

    @Test
    fun `event id with CR-LF is stripped to prevent SSE injection`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, data, id = "1\r\nevent: spoof") } }
        val body = http.sse("/sse").get().body
        assertThat(body).contains("id: 1event: spoof")
        assertThat(body).doesNotContain("id: 1\r")
        assertThat(body).doesNotContain("id: 1\n")
    }

    @Test
    fun `sending async data is properly processed`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") {
            it.sendEvent("Sync event")
            it.ctx().async {
                Thread.sleep(100)
                it.sendEvent("Async event")
            }
        }

        val body = http.sse("/sse").get().body

        assertThat(body.trim()).isEqualTo(
            """
            event: message
            data: Sync event

            event: message
            data: Async event
            """.trimIndent().trim()
        )
    }

    @Test
    fun `user can freeze sse handler to leak sse client outside the handler`() = TestUtil.test { app, http ->
        val clients = mutableListOf<SseClient>()

        Executors.newSingleThreadScheduledExecutor().scheduleAtFixedRate({
            clients.forEach {
                it.sendComment("Emitted and closed!")
                it.close()
            }
        }, 50L, 50L, TimeUnit.MILLISECONDS)

        app.unsafe.routes.sse("/sse") { client ->
            clients.add(client)
            client.keepAlive()
        }

        assertThat(http.sse("/sse").get().body.trim()).isEqualTo(": Emitted and closed!")
    }

    @Test
    fun `sending plain data works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendData(data) } }
        val body = http.sse("/sse").get().body
        assertThat(body).doesNotContain("event:")
        assertThat(body).contains("data: $data")
    }

    @Test
    fun `sending plain data with id works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendData(data, id = "ID1") } }
        val body = http.sse("/sse").get().body
        assertThat(body).doesNotContain("event:")
        assertThat(body).contains("id: ID1")
        assertThat(body).contains("data: $data")
    }

    @Test
    fun `sending plain data as json works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendData(SerializableObject()) } }
        val body = http.sse("/sse").get().body
        assertThat(body).doesNotContain("event:")
        assertThat(body).contains("""data: {"value1":"FirstValue","value2":"SecondValue"}""")
    }

    @Test
    fun `sending plain data as input stream works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendData("MY DATA".byteInputStream()) } }
        val body = http.sse("/sse").get().body
        assertThat(body).doesNotContain("event:")
        assertThat(body).contains("data: MY DATA")
    }

    @Test
    fun `sending multi line plain data works`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendData("a\nb") } }
        val body = http.sse("/sse").get().body
        assertThat(body).isEqualTo("data: a\ndata: b\n\n")
    }

    private enum class MyRole : RouteRole { ROLE_ONE }

    @Test
    fun `sse works from ApiBuilder`() {
        val app = Javalin.create {
            it.routes.apiBuilder {
                path("/sse") {
                    sse({ it.doAndClose { it.sendEvent(event, data) } }, MyRole.ROLE_ONE)
                }
                path("/sse2") {
                    sse { it.doAndClose { it.sendEvent(event, data) } }
                }
            }
        }
        TestUtil.test(app) { app, http ->
            val body = http.sse("/sse").get().body
            assertThat(body).contains("event: $event")
            assertThat(body).contains("data: $data")
        }
    }

    @Test
    fun `sse works with Accept header containing text-event-stream and other types`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, data) } }
        val body = http.getBody("/sse", mapOf(Header.ACCEPT to "text/event-stream, text/html, application/json"))
        assertThat(body).contains("event: $event")
        assertThat(body).contains("data: $data")
    }

    @Test
    fun `sse works with Accept header containing only text-event-stream`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, data) } }
        val body = http.getBody("/sse", mapOf(Header.ACCEPT to "text/event-stream"))
        assertThat(body).contains("event: $event")
        assertThat(body).contains("data: $data")
    }

    @Test
    fun `concurrent data and comment emits do not interleave within a frame`() = TestUtil.test { app, http ->
        val iterations = 300
        fun runConcurrently(vararg tasks: Runnable) {
            tasks.map { task -> Thread { repeat(iterations) { task.run() } } }
                .onEach { it.start() }
                .onEach { it.join() }
        }
        app.unsafe.routes.sse("/sse") { client ->
            runConcurrently(
                { client.sendEvent("message", "D\nD\nD\nD\nD") },
                { client.sendComment("c\nc\nc") }
            )
            client.close()
        }

        val body = http.sse("/sse").get().body
        assertThat(body).contains("data: D") // sanity: data frames were actually emitted
        assertThat(body).contains(": c") // sanity: comments were actually emitted
        // A comment line (":") must never appear inside an event frame (between an
        // event/data line and its terminating blank line); if the two emit() overloads
        // interleave, a comment lands in the middle of a data frame.
        var insideFrame = false
        body.split("\n").forEach { line ->
            when {
                line.isEmpty() -> insideFrame = false
                line.startsWith("data:") || line.startsWith("event:") || line.startsWith("id:") -> insideFrame = true
                line.startsWith(":") -> assertThat(insideFrame)
                    .describedAs("comment interleaved inside an event frame: <%s>", line)
                    .isFalse()
            }
        }
    }

    @Test
    fun `carriage return in a comment cannot inject a field`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendComment("hello\rdata: forged") } }
        val body = http.getBody("/sse", mapOf(Header.ACCEPT to "text/event-stream"))
        assertThat(body.split("\r\n", "\r", "\n").filter { it.startsWith("data:") }).isEmpty()
    }

    @Test
    fun `using sse client after server shutdown does not resume a recycled request`() {
        val connected = CompletableFuture<SseClient>()
        val failures = ConcurrentLinkedQueue<Exception>()
        val app = Javalin.create { config ->
            config.routes.sse("/sse") { client ->
                client.keepAlive()
                client.sendEvent("ready")
                connected.complete(client)
            }
            config.routes.exception(Exception::class.java) { exception, _ -> failures.add(exception) }
        }.start(0)
        Socket("localhost", app.port()).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().write("GET /sse HTTP/1.1\r\nHost: localhost\r\nAccept: text/event-stream\r\n\r\n".toByteArray())
            val reader = socket.getInputStream().bufferedReader()
            assertThat(generateSequence { reader.readLine() }.firstOrNull { it == "data: ready" }).isNotNull()
            val client = connected.get(5, TimeUnit.SECONDS)
            app.stop()
            client.sendEvent("late event")
            client.close()
            assertThat(failures).isEmpty()
        }
    }

    @Test
    fun `sse does not work without text-event-stream in Accept header`() = TestUtil.test { app, http ->
        app.unsafe.routes.sse("/sse") { it.doAndClose { it.sendEvent(event, data) } }
        val body = http.getBody("/see", mapOf(Header.ACCEPT to "text/html, application/json"))
        assertThat(body).doesNotContain("event: $event")
        assertThat(body).doesNotContain("data: $data")
    }

}

/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 *
 */

package io.javalin

import io.javalin.http.ContentType
import io.javalin.http.Header
import io.javalin.http.HttpStatus
import io.javalin.http.HttpStatus.IM_A_TEAPOT
import io.javalin.http.HttpStatus.MOVED_PERMANENTLY
import io.javalin.http.HttpStatus.SEE_OTHER
import io.javalin.http.util.SeekableWriter
import io.javalin.plugin.bundled.CorsPlugin
import io.javalin.testing.TestUtil

import io.javalin.testing.httpCode
import kong.unirest.HttpMethod
import kong.unirest.Unirest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIOException
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TestResponse {

    @TempDir
    lateinit var workingDirectory: File

    @Test
    fun `setting a String result works`() = TestUtil.test { app, http ->
        val myBody = """
            This is my body, and I live in it. It's 31 and 6 months old.
            It's changed a lot since it was new. It's done stuff it wasn't built to do.
            I often try to fill if up with wine. - Tim Minchin
        """
        app.unsafe.routes.get("/hello") { ctx ->
            ctx.status(IM_A_TEAPOT).result(myBody).header("X-HEADER-1", "my-header-1").header("X-HEADER-2", "my-header-2")
        }
        val response = http.call(HttpMethod.GET, "/hello")
        assertThat(response.httpCode()).isEqualTo(IM_A_TEAPOT)
        assertThat(response.body).isEqualTo(myBody)
        assertThat(response.headers.getFirst("X-HEADER-1")).isEqualTo("my-header-1")
        assertThat(response.headers.getFirst("X-HEADER-2")).isEqualTo("my-header-2")
    }

    @Test
    fun `setting a byte array result works`() = TestUtil.test { app, http ->
        val bytes = ByteArray(512)

        for (i in 0 until 512) {
            bytes[i] = (i % 256).toByte()
        }

        app.unsafe.routes.get("/hello") { it.result(bytes) }
        val response = Unirest.get("${http.origin}/hello").asBytes()
        assertThat(response.status).isEqualTo(HttpStatus.OK.code)
        assertThat(response.body.size).isEqualTo(bytes.size)
        assertThat(bytes).isEqualTo(response.body)
    }

    @Test
    fun `setting an InputStream result works`() = TestUtil.test { app, http ->
        val buf = ByteArray(65537) // big and not on a page boundary
        Random().nextBytes(buf)
        app.unsafe.routes.get("/stream") { it.result(ByteArrayInputStream(buf)) }
        val response = Unirest.get("${http.origin}/stream").asBytes()
        assertThat(response.status).isEqualTo(HttpStatus.OK.code)
        assertThat(response.body.size).isEqualTo(buf.size)
        assertThat(buf).isEqualTo(response.body)
    }

    @Test
    fun `setting an InputStream result works and InputStream is closed`() = TestUtil.test { app, http ->
        val file = File(workingDirectory, "my-file.txt").also {
            it.printWriter().use { out ->
                out.print("Hello, World!")
            }
        }
        val inputStream = file.inputStream()

        app.unsafe.routes.get("/file") { ctx ->
            ctx.result(inputStream)
        }

        val response = http.get("/file")
        assertThat(response.status).isEqualTo(HttpStatus.OK.code)
        assertThat(response.body).isEqualTo("Hello, World!")
        // Expecting an IOException for reading a closed stream
        assertThatIOException()
            .isThrownBy { inputStream.read() }
    }

    @Disabled("https://github.com/tipsy/javalin/pull/1413")
    @Test
    fun `gh-1409 entrypoint to analyze compression strategy lifecycle`() {
        val longString = Array(Short.MAX_VALUE.toInt()) { "0" }.joinToString()
        val javalin = Javalin.create { javalinConfig ->
            javalinConfig.registerPlugin(CorsPlugin { cors -> cors.addRule { it.reflectClientOrigin = true } })
            javalinConfig.startup.showJavalinBanner = false
            javalinConfig.http.maxRequestSize = 5_000_000
            javalinConfig.routes.get("/route") { ctx -> ctx.result(longString) }
        }.start(9005)
        while (true) {
            // should be requested by external tool
        }
    }

    @Test
    fun `setting a header works`() = TestUtil.test { app, http ->
        val headerValue = UUID.randomUUID().toString()
        app.unsafe.routes.get("/") { it.header(Header.EXPIRES, headerValue) }
        val response = http.get("/")
        assertThat(response.status).isEqualTo(HttpStatus.OK.code)
        assertThat(response.headers.getFirst(Header.EXPIRES)).isEqualTo(headerValue)
    }

    @Test
    fun `adding a header appends values`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/") {
            it.addHeader("X-Test", "v1")
            it.addHeader("X-Test", "v2")
        }
        assertThat(http.get("/").headers.get("X-Test")).containsExactly("v1", "v2")
    }

    @Test
    fun `setting a header overwrites previous values`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/") {
            it.addHeader("X-Test", "v1")
            it.header("X-Test", "v2")
        }
        assertThat(http.get("/").headers.get("X-Test")).containsExactly("v2")
    }

    @Test
    fun `removing a set header works`() = TestUtil.test { app, http ->
        val headerValue = UUID.randomUUID().toString()
        app.unsafe.routes.get("/") {
            it.header(Header.EXPIRES, headerValue)
            it.removeHeader(Header.EXPIRES)
        }
        val response = http.get("/")
        assertThat(response.status).isEqualTo(HttpStatus.OK.code)
        assertThat(response.headers.getFirst(Header.EXPIRES)).isBlank()
    }

    @Test
    fun `redirect in before-handler works`() = TestUtil.test { app, http ->
        app.unsafe.routes.before("/before") { it.redirect("/redirected") }
        app.unsafe.routes.get("/redirected") { it.result("Redirected") }
        assertThat(http.getStatus("/before")).isEqualTo(HttpStatus.OK)
        assertThat(http.getBody("/before")).isEqualTo("Redirected")
    }

    @Test
    fun `redirect in beforeMatched-handler works`() = TestUtil.test { app, http ->
        app.unsafe.routes.beforeMatched("/beforeMatched") { it.redirect("/redirected") }
        app.unsafe.routes.get("/beforeMatched") { it.result("Should not reach") }
        app.unsafe.routes.get("/redirected") { it.result("Redirected") }
        assertThat(http.getStatus("/beforeMatched")).isEqualTo(HttpStatus.OK)
        assertThat(http.getBody("/beforeMatched")).isEqualTo("Redirected")
    }

    @Test
    fun `redirect in exception-mapper works`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/get") { throw Exception() }
        app.unsafe.routes.exception(Exception::class.java) { _, ctx -> ctx.redirect("/redirected") }
        app.unsafe.routes.get("/redirected") { it.result("Redirected") }
        assertThat(http.getStatus("/get")).isEqualTo(HttpStatus.OK)
        assertThat(http.getBody("/get")).isEqualTo("Redirected")
    }

    @Test
    fun `redirect in normal handler works`() = TestUtil.test { app, http ->
        http.disableUnirestRedirects()
        app.unsafe.routes.get("/hello") { it.redirect("/hello-2") }
        app.unsafe.routes.get("/hello-2") { it.result("Woop!") }
        val response = http.get("/hello")
        assertThat(response.body).isEqualTo("Redirected")
        assertThat(response.status).isEqualTo(HttpStatus.FOUND.code)
        http.enableUnirestRedirects()
    }

    @Test
    fun `redirect with status works`() = TestUtil.test { app, http ->
        http.disableUnirestRedirects()
        app.unsafe.routes.get("/hello") { it.redirect("/hello-2", MOVED_PERMANENTLY) }
        app.unsafe.routes.get("/hello-2") { it.result("Redirected") }
        assertThat(http.call(HttpMethod.GET, "/hello").httpCode()).isEqualTo(MOVED_PERMANENTLY)
        assertThat(http.call(HttpMethod.GET, "/hello").body).isEqualTo("Redirected")
        http.enableUnirestRedirects()
    }

    @Test
    fun `redirect to absolute path works`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/hello-abs") { it.redirect("${http.origin}/hello-abs-2", SEE_OTHER) }
        app.unsafe.routes.get("/hello-abs-2") { it.result("Redirected") }
        http.disableUnirestRedirects()
        assertThat(http.call(HttpMethod.GET, "/hello-abs").httpCode()).isEqualTo(SEE_OTHER)
        http.enableUnirestRedirects()
        assertThat(http.call(HttpMethod.GET, "/hello-abs").body).isEqualTo("Redirected")
    }

    // Fix for https://github.com/tipsy/javalin/issues/543
    @Test
    fun `reading the result string resets the stream`() = TestUtil.test { app, http ->
        val result = "Hello World"

        app.unsafe.routes.get("/test") { context ->
            context.result(result)
            context.result()
        }

        assertThat(http.getStatus("/test")).isEqualTo(HttpStatus.OK)
        assertThat(http.getBody("/test")).isEqualTo(result)
    }

    private fun getSeekableInput(repeats: Int = SeekableWriter.chunkSize) = object : ByteArrayInputStream(
        setOf("a", "b", "c").joinToString("") { it.repeat(repeats) }.toByteArray(Charsets.UTF_8)
    ) {
        val closedLatch = CountDownLatch(1)

        override fun close() {
            super.close()
            closedLatch.countDown()
        }
    }

    @Test
    fun `seekable - non audio and video downloading from start works`() = TestUtil.test { app, http ->
        val input = getSeekableInput(1)
        app.unsafe.routes.get("/seekable-noaudiovideo") { it.writeSeekableStream(input, ContentType.APPLICATION_OCTET_STREAM.toString()) }
        val response = Unirest.get(http.origin + "/seekable-noaudiovideo").asString()

        assertThat(response.body).isEqualTo("abc")
        assertThat(input.closedLatch.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(response.httpCode()).isEqualTo(HttpStatus.OK)
    }

    @Test
    fun `seekable - non audio and video download resuming works`() = TestUtil.test { app, http ->
        val input = getSeekableInput()
        val avaliable = input.available()

        app.unsafe.routes.get("/seekable-noaudiovideo-2") { it.writeSeekableStream(input, ContentType.APPLICATION_OCTET_STREAM.toString()) }
        val response = Unirest.get(http.origin + "/seekable-noaudiovideo-2")
            .headers(mapOf(Header.RANGE to "bytes=${SeekableWriter.chunkSize}-"))
            .asString()

        assertThat(response.headers.getFirst(Header.CONTENT_RANGE)).isEqualTo("bytes ${SeekableWriter.chunkSize}-${avaliable-1}/${avaliable}")
        assertThat(response.headers.getFirst(Header.CONTENT_LENGTH).toInt()).isEqualTo(avaliable-SeekableWriter.chunkSize)
        assertThat(input.closedLatch.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(response.httpCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT)
    }

    @Test
    fun `seekable - non audio and video range returns only the requested bytes`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/seekable-noaudiovideo-3") { it.writeSeekableStream(getSeekableInput(repeats = 50), ContentType.APPLICATION_OCTET_STREAM.toString()) }
        listOf("0-1" to "aa", "49-50" to "ab", "148-149" to "cc").forEach { (range, expectedBody) ->
            val response = Unirest.get(http.origin + "/seekable-noaudiovideo-3").header(Header.RANGE, "bytes=$range").asString()
            assertThat(response.httpCode()).describedAs(range).isEqualTo(HttpStatus.PARTIAL_CONTENT)
            assertThat(response.headers.getFirst(Header.CONTENT_RANGE)).describedAs(range).isEqualTo("bytes $range/150")
            assertThat(response.headers.getFirst(Header.CONTENT_LENGTH)).describedAs(range).isEqualTo("${expectedBody.length}")
            assertThat(response.body).describedAs(range).isEqualTo(expectedBody)
        }
    }

    @Test
    fun `seekable - audio, video range works and input stream closed`() = TestUtil.test { app, http ->
        val input = getSeekableInput()
        app.unsafe.routes.get("/seekable") { it.writeSeekableStream(input, ContentType.VIDEO_MPEG.toString()) }
        val response = Unirest.get(http.origin + "/seekable")
            .headers(mapOf(Header.RANGE to "bytes=${SeekableWriter.chunkSize}-${SeekableWriter.chunkSize * 2 - 1}"))
            .asString()
        assertThat(response.body).doesNotContain("a").contains("b").doesNotContain("c")
        assertThat(input.closedLatch.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(response.httpCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT)
    }

    @Test
    fun `seekable - audio, video no-range works and input stream closed`() = TestUtil.test { app, http ->
        val input = getSeekableInput()
        val available = input.available()
        app.unsafe.routes.get("/seekable-2") { it.writeSeekableStream(input, ContentType.PLAIN) }
        val response = Unirest.get(http.origin + "/seekable-2").asString()
        assertThat(response.body.length).isEqualTo(available)
        assertThat(input.closedLatch.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(response.headers).matches({ it.containsKey(Header.ACCEPT_RANGES) }, "contains accept-ranges header")
    }

    @Test
    fun `seekable - input stream is closed when a no-range download fails`() = TestUtil.test { app, http ->
        val input = getSeekableInput()
        val failing = object : FilterInputStream(input) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException()
        }
        app.unsafe.routes.get("/seekable-failing") { it.writeSeekableStream(failing, ContentType.PLAIN) }
        http.get("/seekable-failing")
        assertThat(input.closedLatch.await(2, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun `seekable - audio, video overreaching range works`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/seekable-3") { it.writeSeekableStream(getSeekableInput(), ContentType.PLAIN) }
        val response = Unirest.get(http.origin + "/seekable-3")
            .headers(mapOf(Header.RANGE to "bytes=0-${SeekableWriter.chunkSize * 4}"))
            .asBytes()
        assertThat(response.body.size).isEqualTo(SeekableWriter.chunkSize * 3)
    }

    @Test
    fun `seekable - audio, video file smaller than chunksize works`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/seekable-4") { it.writeSeekableStream(getSeekableInput(repeats = 50), ContentType.PLAIN) }
        val response = Unirest.get(http.origin + "/seekable-4")
            .headers(mapOf(Header.RANGE to "bytes=0-${SeekableWriter.chunkSize}"))
            .asString().body
        assertThat(response.length).isEqualTo(150)
    }

    @Test
    fun `seekable - audio, video large file works`() = TestUtil.test { app, http ->
        val prefixSize = 1L shl 31 //2GB
        val contentSize = 100L
        app.unsafe.routes.get("/seekable-5") { it.writeSeekableStream(LargeSeekableInput(prefixSize, contentSize), ContentType.PLAIN, prefixSize + contentSize) }
        val response = Unirest.get(http.origin + "/seekable-5")
            .headers(mapOf(Header.RANGE to "bytes=${prefixSize}-${prefixSize + contentSize - 1}"))
            .asString()

        assertThat(response.headers[Header.CONTENT_RANGE]?.get(0)).isEqualTo("bytes ${prefixSize}-${prefixSize + contentSize - 1}/${prefixSize + contentSize}")
        val responseBody = response.body
        assertThat(responseBody.length).isEqualTo(contentSize)
        assertThat(responseBody).doesNotContain(" ")
    }

    @Test
    fun `seekable - suffix range returns the last bytes`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/seekable-suffix") { it.writeSeekableStream(getSeekableInput(), ContentType.VIDEO_MPEG.toString()) }
        val total = SeekableWriter.chunkSize * 3
        val response = Unirest.get(http.origin + "/seekable-suffix").header(Header.RANGE, "bytes=-10").asString()
        assertThat(response.httpCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT)
        assertThat(response.headers.getFirst(Header.CONTENT_RANGE)).isEqualTo("bytes ${total - 10}-${total - 1}/$total")
        assertThat(response.body).isEqualTo("c".repeat(10))
    }

    @Test
    fun `seekable - audio, video range close to the end of the file stops at the requested position`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/seekable-end") { it.writeSeekableStream(getSeekableInput(repeats = 50), ContentType.VIDEO_MPEG.toString()) }
        listOf("0-1" to "aa", "49-50" to "ab", "140-145" to "cccccc").forEach { (range, expectedBody) ->
            val response = Unirest.get(http.origin + "/seekable-end").header(Header.RANGE, "bytes=$range").asString()
            assertThat(response.httpCode()).describedAs(range).isEqualTo(HttpStatus.PARTIAL_CONTENT)
            assertThat(response.headers.getFirst(Header.CONTENT_RANGE)).describedAs(range).isEqualTo("bytes $range/150")
            assertThat(response.headers.getFirst(Header.CONTENT_LENGTH)).describedAs(range).isEqualTo("${expectedBody.length}")
            assertThat(response.body).describedAs(range).isEqualTo(expectedBody)
        }
    }

    @Test
    fun `seekable - range starting after the end returns 416`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/seekable-416") { it.writeSeekableStream(getSeekableInput(), ContentType.VIDEO_MPEG.toString()) }
        val total = SeekableWriter.chunkSize * 3
        val response = Unirest.get(http.origin + "/seekable-416").header(Header.RANGE, "bytes=$total-").asString()
        assertThat(response.httpCode()).isEqualTo(HttpStatus.RANGE_NOT_SATISFIABLE)
        assertThat(response.headers.getFirst(Header.CONTENT_RANGE)).isEqualTo("bytes */$total")
    }

    @Test
    fun `seekable - invalid or unknown range is ignored`() = TestUtil.test { app, http ->
        val total = SeekableWriter.chunkSize * 3
        listOf("bytes=abc", "bytes= x-1", "items=0-10", "bytes=10-5", "bytes").forEachIndexed { i, range ->
            app.unsafe.routes.get("/seekable-ignored-$i") { it.writeSeekableStream(getSeekableInput(), ContentType.VIDEO_MPEG.toString()) }
            val response = Unirest.get(http.origin + "/seekable-ignored-$i").header(Header.RANGE, range).asString()
            assertThat(response.httpCode()).describedAs(range).isEqualTo(HttpStatus.OK)
            assertThat(response.headers.getFirst(Header.CONTENT_RANGE)).describedAs(range).isEmpty()
            assertThat(response.body.length).describedAs(range).isEqualTo(total)
        }
    }

    @Test
    fun `GH-1956 seekable request with no RANGE header contains Content-Length and Accept-Ranges`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/seekable-6") { it.writeSeekableStream(getSeekableInput(), ContentType.PLAIN) }
        val response = Unirest.get(http.origin + "/seekable-6").asString()
        assertThat(response.headers[Header.CONTENT_LENGTH]?.get(0)).isGreaterThan("0")
        assertThat(response.headers[Header.ACCEPT_RANGES]?.get(0)).isEqualTo("bytes")
    }

    @Test
    @Timeout(10)
    fun `seekable - range works on a stream whose skip returns nothing`() = TestUtil.test { app, http ->
        val nonSkippable = object : FilterInputStream(getSeekableInput()) {
            override fun skip(n: Long) = 0L // seeking to the range must not spin forever
        }
        app.unsafe.routes.get("/seekable-noskip") { it.writeSeekableStream(nonSkippable, ContentType.VIDEO_MPEG.toString()) }
        val response = Unirest.get(http.origin + "/seekable-noskip")
            .headers(mapOf(Header.RANGE to "bytes=${SeekableWriter.chunkSize}-${SeekableWriter.chunkSize * 2 - 1}"))
            .asString()
        assertThat(response.httpCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT)
        assertThat(response.body).doesNotContain("a").contains("b").doesNotContain("c")
    }

}

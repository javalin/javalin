package io.javalin.http

import io.javalin.Javalin
import io.javalin.http.HttpStatus.OK
import io.javalin.http.staticfiles.JavalinStaticResourceHandler
import io.javalin.http.staticfiles.Location
import io.javalin.jetty.JettyResourceHandler
import io.javalin.testing.TestUtil
import io.javalin.testing.httpCode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.util.stream.Stream

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ContentTypeTest {

    @Test
    fun `fetching content type by mime type should get the right type`() {
        ContentType.entries.forEach {
            val found = ContentType.contentType(it.mimeType)
            assertThat(found).isNotNull()
            assertThat(found!!.mimeType).isEqualTo(it.mimeType)
        }
    }

    @Test
    fun `fetching content type by its extension should get the right type`() {
        ContentType.entries.forEach { type ->
            type.extensions.forEach { extension ->
                assertThat(ContentType.contentTypeByExtension(extension)).isEqualTo(type)
                assertThat(ContentType.mimeTypeByExtension(extension)).isEqualTo(type.mimeType)
            }
        }
    }

    @Test
    fun `string representation should return mime type`() {
        assertThat(ContentType.TEXT_PLAIN.toString()).isEqualTo(ContentType.TEXT_PLAIN.mimeType)
    }

    @Test
    fun `file should be served even if content type isn't set`() {
        val precompressingApp = Javalin.create { config ->
            config.staticFiles.add {
                it.precompressMaxSize = 2 * 1024 * 1024
                it.directory = "/markdown"
            }
        }
        TestUtil.test(precompressingApp) { _, http ->
            val response = http.get("/test.md")
            assertThat(response.httpCode()).isEqualTo(OK)
            assertThat(response.body).contains("# Hello Markdown!")
            assertThat(response.headers.getFirst(Header.CONTENT_TYPE)).isEqualTo("")
        }
    }

    @Test
    fun `weba files are served as WebM audio`(@TempDir dir: File) {
        File(dir, "sound.weba").writeText("weba")
        listOf(JavalinStaticResourceHandler(), JettyResourceHandler()).forEach { handler ->
            val app = Javalin.create { config ->
                config.resourceHandler(handler)
                config.staticFiles.add {
                    it.directory = dir.canonicalPath
                    it.location = Location.EXTERNAL
                    if (handler is JettyResourceHandler) it.mimeTypes.add(ContentType.AUDIO_WEBA)
                }
            }
            TestUtil.test(app) { _, http ->
                assertThat(http.get("/sound.weba").headers.getFirst(Header.CONTENT_TYPE)).isEqualTo("audio/webm")
            }
        }
    }

    fun contentTypes(): Stream<Arguments?> {
        return Stream.of(
            Arguments.of("application/json;charset=utf-8"),
            Arguments.of("application/json;charset=UTF-8"),
            Arguments.of("application/json;Charset=\"utf-8\" "),
            Arguments.of("application/json; charset=\"utf-8\""),
        )
    }

    @ParameterizedTest
    @MethodSource("contentTypes")
    fun `quoted charset parameter should be handled successfully`(contentType: String) {
        TestUtil.test { app, http ->
            app.unsafe.routes.post("/foo") { ctx ->
                ctx.result(ctx.body())
            }
            val result = http.post("/foo")
                .header("Content-type", contentType)
                .body("{}")
                .asString()
            assertThat(result.httpCode()).isEqualTo(OK)
        }
    }

}

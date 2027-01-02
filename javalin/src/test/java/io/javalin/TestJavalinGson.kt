/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin

import com.google.gson.Gson
import java.io.IOException
import java.io.InputStream
import org.assertj.core.api.Assertions.assertThatThrownBy
import io.javalin.testing.httpCode
import io.javalin.json.fromJsonStream
import io.javalin.json.fromJsonString
import io.javalin.json.readRequestBody
import io.javalin.http.HttpStatus.INTERNAL_SERVER_ERROR
import io.javalin.http.HttpStatus.BAD_REQUEST
import io.javalin.http.BadRequestResponse
import io.javalin.http.bodyStreamAsClass
import io.javalin.http.bodyAsClass
import io.javalin.json.JavalinGson
import io.javalin.testing.SerializableObject
import io.javalin.testing.TestUtil
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class TestJavalinGson {

    fun appWithGson() = Javalin.create {
        it.jsonMapper(JavalinGson())
    }

    @Test
    fun `JavalinGson can convert a small Stream to JSON`() {
        TestJsonMapper.convertSmallStreamToJson(JavalinGson())
    }

    @Test
    fun `JavalinGson can convert a large Stream to JSON`() {
        TestJsonMapper.convertLargeStreamToJson(JavalinGson())
    }

    @Test
    fun `user can serialize objects using gson mapper`() = TestUtil.test(appWithGson()) { app, http ->
        app.unsafe.routes.get("/") { it.json(SerializableObject()) }
        assertThat(http.getBody("/")).isEqualTo(Gson().toJson(SerializableObject()))
    }

    @Test
    fun `user can deserialize objects using gson mapper`() = TestUtil.test(appWithGson()) { app, http ->
        app.unsafe.routes.post("/") { it.result(it.bodyAsClass<SerializableObject>().value1) }
        assertThat(http.post("/").body(Gson().toJson(SerializableObject())).asString().body).isEqualTo(SerializableObject().value1)
    }

    @Test
    fun `JavalinGson properly handles json stream`() = TestUtil.test(appWithGson()) { app, http ->
        app.unsafe.routes.get("/") { it.jsonStream(arrayOf("1")) }
        assertThat(http.get("/").body).isEqualTo("[\"1\"]")
    }

    @Test
    fun `toJsonStream treats Strings as already being json`() = TestUtil.test(appWithGson()) { app, http ->
        app.unsafe.routes.get("/") { it.jsonStream("{a:b}") }
        assertThat(http.getBody("/")).isEqualTo("{a:b}")
    }

    @Test
    fun `toJson treats Strings as already being json`() = TestUtil.test(appWithGson()) { app, http ->
        app.unsafe.routes.get("/") { it.json("{a:b}") }
        assertThat(http.getBody("/")).isEqualTo("{a:b}")
    }

    @Test
    fun `malformed json is a bad request`() = TestUtil.test(appWithGson()) { app, http ->
        app.unsafe.routes.post("/string") { it.bodyAsClass<Map<String, Any>>() }
        app.unsafe.routes.post("/stream") { it.bodyStreamAsClass<Map<String, Any>>() }
        app.unsafe.routes.post("/object") { it.bodyAsClass<SerializableObject>() }
        listOf("""{"text":""", """{"a":[1,""", """{"a":"b""", """{"a":{"b":}}""").forEach { body ->
            listOf("/string", "/stream").forEach { path ->
                assertThat(http.post(path).body(body).asString().httpCode()).describedAs("$path $body").isEqualTo(BAD_REQUEST)
            }
        }
        assertThat(http.post("/object").body("""{"value1":""").asString().httpCode()).isEqualTo(BAD_REQUEST)
        listOf("""{"a":1}}""", """{"a":1} {}""").forEach { body ->
            assertThat(http.post("/string").body(body).asString().httpCode()).describedAs(body).isEqualTo(BAD_REQUEST)
        }
    }

    @Test
    fun `well-formed json of the wrong type is still a server error`() = TestUtil.test(appWithGson()) { app, http ->
        app.unsafe.routes.post("/string") { it.bodyAsClass<Array<Int>>() }
        app.unsafe.routes.post("/stream") { it.bodyStreamAsClass<Array<Int>>() }
        listOf("""{"a":1}""", """["a"]""").forEach { body ->
            listOf("/string", "/stream").forEach { path ->
                assertThat(http.post(path).body(body).asString().httpCode()).describedAs("$path $body").isEqualTo(INTERNAL_SERVER_ERROR)
            }
        }
    }

    @Test
    fun `parsing directly through the mapper keeps the library exception`() {
        assertThatThrownBy { JavalinGson().fromJsonString<Map<String, Any>>("""{"a":""") }
            .isInstanceOf(com.google.gson.JsonSyntaxException::class.java)
        assertThatThrownBy { JavalinGson().fromJsonStream<Map<String, Any>>("""{"a":""".byteInputStream()) }
            .isInstanceOf(com.google.gson.JsonSyntaxException::class.java)
    }

    @Test
    fun `io errors while reading json are not turned into bad requests`() {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("connection lost")
        }
        assertThatThrownBy { JavalinGson().readRequestBody { it.fromJsonStream<Map<String, Any>>(failing) } }
            .isNotInstanceOf(BadRequestResponse::class.java)
            .hasStackTraceContaining("connection lost")
    }
}

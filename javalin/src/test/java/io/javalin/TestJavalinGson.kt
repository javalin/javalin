/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin

import com.google.gson.Gson
import io.javalin.http.bodyAsClass
import io.javalin.http.queryParamAsClass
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
    fun `validation errors are returned as json with a 400`() = TestUtil.test(appWithGson()) { app, http ->
        app.unsafe.routes.get("/") { it.queryParamAsClass<Int>("age").get() }
        val response = http.get("/?age=abc")
        assertThat(response.status).isEqualTo(400)
        assertThat(response.body).isEqualTo("""{"age":[{"message":"TYPE_CONVERSION_FAILED","args":{},"value":"abc"}]}""")
    }

}

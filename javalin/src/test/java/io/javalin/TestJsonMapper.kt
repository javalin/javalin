/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin

import io.javalin.Javalin
import io.javalin.json.JavalinJackson
import io.javalin.json.JavalinJackson3
import io.javalin.json.JsonMapper
import io.javalin.json.toJsonString
import org.assertj.core.api.Assertions.assertThat
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.URLClassLoader
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.io.OutputStream
import kotlin.streams.asStream

class TestJsonMapper {

    companion object {

        data class Foo(val value: Long)

        fun convertSmallStreamToJson(jsonMapper: JsonMapper) {
            val source = listOf(Foo(1_000_000), Foo(1_000_001))
            val baos = ByteArrayOutputStream()
            jsonMapper.writeToOutputStream(source.stream(), baos)
            assertThat("""[{"value":1000000},{"value":1000001}]""").isEqualTo(baos.toString())
        }

        fun convertLargeStreamToJson(jsonMapper: JsonMapper) {
            val countingOutputStream = CountingOutputStream()
            var valueLength = 1_000_000L // we will increment this up 1_050_000L
            val oneElementLength = jsonMapper.toJsonString(Foo(valueLength)).length
            val numElements = 50_000
            val seq = generateSequence { Foo(valueLength++) }
            jsonMapper.writeToOutputStream(seq.take(numElements).asStream(), countingOutputStream)
            val expectedCharacterCount = 2 + // bookend brackets
                (numElements - 1) + // commas
                oneElementLength * numElements // elements
            assertThat(expectedCharacterCount).isEqualTo(countingOutputStream.count)
        }

    }

    private class CountingOutputStream : OutputStream() {
        var count: Long = 0
        override fun write(b: Int) {
            count++
        }
    }

    @Test
    fun `missing json library is reported when reading a request body`() {
        val urls = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }
        val hidden = listOf("com.fasterxml.jackson.", "tools.jackson.")
        val loader = object : URLClassLoader(urls.toTypedArray(), getPlatformClassLoader()) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (hidden.any { name.startsWith(it) }) throw ClassNotFoundException(name) else super.loadClass(name, resolve)
        }
        val previous = Thread.currentThread().contextClassLoader
        try {
            Thread.currentThread().contextClassLoader = loader
            val probe = loader.loadClass(MissingJsonLibraryProbe::class.java.name).getMethod("run", String::class.java)
            listOf("JavalinJackson" to "jackson-databind", "JavalinJackson3" to "jackson-databind").forEach { (mapper, artifact) ->
                assertThat(probe.invoke(null, "io.javalin.json.$mapper") as String).startsWith("500 ").contains(artifact)
            }
        } finally {
            Thread.currentThread().contextClassLoader = previous
            loader.close()
        }
    }
}

object MissingJsonLibraryProbe {
    @JvmStatic
    fun run(mapperClass: String): String {
        val app = Javalin.create {
            it.jsonMapper(if (mapperClass.endsWith("JavalinJackson")) JavalinJackson() else JavalinJackson3())
            it.routes.post("/string") { ctx -> ctx.bodyAsClass(Map::class.java) }
            it.routes.post("/stream") { ctx -> ctx.bodyStreamAsClass<Any>(Map::class.java) }
        }.start(0)
        try {
            val responses = listOf("/string", "/stream").map { path ->
                val request = HttpRequest.newBuilder(URI("http://localhost:${app.port()}$path"))
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build()
                val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
                "${response.statusCode()} ${response.body()}"
            }
            return responses.distinct().joinToString("\n")
        } finally {
            app.stop()
        }
    }
}

/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin


import com.github.luben.zstd.ZstdInputStream
import io.javalin.compression.Brotli
import io.javalin.compression.CompressionStrategy
import io.javalin.compression.CompressionType
import io.javalin.compression.Compressor
import io.javalin.compression.Gzip
import io.javalin.compression.Zstd
import io.javalin.compression.ZstdCompressor
import io.javalin.compression.forType
import io.javalin.config.JavalinConfig
import io.javalin.http.ContentType
import io.javalin.http.Handler
import io.javalin.http.Header
import io.javalin.http.staticfiles.Location
import io.javalin.http.util.AsyncUtil
import io.javalin.json.JavalinGson
import io.javalin.json.JavalinJackson
import io.javalin.json.JavalinJackson3
import io.javalin.staticfiles.testStaticFiles
import io.javalin.testing.TestDependency
import io.javalin.testing.TestUtil
import io.javalin.util.FileUtil
import kong.unirest.Unirest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.streams.asStream
import com.aayushatharva.brotli4j.decoder.BrotliInputStream as Brotli4jInputStream

class TestCompression {

    private data class SillyObject(var fieldOne: String, var fieldTwo: String, var fieldThree: String)

    private fun getSomeObjects(numberOfObjects: Int) = (1..numberOfObjects).map { i -> SillyObject("f$i", "f$i", "f$i") }.toList()
    private val tinyLength = getSomeObjects(10).toString().length
    private val hugeLength = getSomeObjects(1000).toString().length

    private val testDocument = FileUtil.readResource("/public/html.html")

    private fun customCompressionConfig(limit: Int): (JavalinConfig) -> Unit = { cfg ->
        cfg.http.compressionStrategy.defaultMinSizeForCompression = limit
        cfg.staticFiles.add("/public", Location.CLASSPATH)
    }

    private val superCompressingConfig: (JavalinConfig) -> Unit = { cfg ->
        cfg.http.compressionStrategy = CompressionStrategy(Brotli(), Gzip()).apply { defaultMinSizeForCompression = 1 }
        cfg.staticFiles.add("/public", Location.CLASSPATH)
    }

    private val brotliDisabledConfig: (JavalinConfig) -> Unit = { cfg ->
        cfg.http.compressionStrategy = CompressionStrategy(null, Gzip()).apply { defaultMinSizeForCompression = testDocument.length }
        cfg.staticFiles.add("/public", Location.CLASSPATH)
    }

    private val zstdOnlyConfig: (JavalinConfig) -> Unit = { cfg ->
        cfg.http.compressionStrategy = CompressionStrategy(null, null, Zstd()).apply { defaultMinSizeForCompression = 1 }
        cfg.staticFiles.add("/public", Location.CLASSPATH)
    }

    private val etagConfig: (JavalinConfig) -> Unit = { cfg ->
        cfg.http.compressionStrategy.defaultMinSizeForCompression = testDocument.length
        cfg.staticFiles.add("/public", Location.CLASSPATH)
        cfg.http.generateEtags = true
    }

    private fun Javalin.addTestEndpoints() = this.apply {
        unsafe.routes.get("/huge") { it.result(getSomeObjects(1000).toString()) }
        unsafe.routes.get("/tiny") { it.result(getSomeObjects(10).toString()) }
    }

    private fun preferredCompressorsConfig(prefCompressors: List<CompressionType>): (JavalinConfig) -> Unit = { cfg ->
        cfg.http.compressionStrategy = CompressionStrategy(Brotli(), Gzip()).apply { preferredCompressors = prefCompressors }
        cfg.staticFiles.add("/public", Location.CLASSPATH)
    }

    @Test
    fun `Compresssor interface works`() {
        val comp = object : Compressor {
            override fun encoding() = "enc"
            override fun compress(out: OutputStream): OutputStream =
                out.apply { "xyz".byteInputStream().copyTo(this) }
        }
        assertThat(comp.encoding()).isEqualTo("enc")
        assertThat(ByteArrayOutputStream().apply { comp.compress(this) }.toByteArray()).isEqualTo("xyz".toByteArray())
    }

    @Test
    fun `levels are enforced`() {
        assertThatExceptionOfType(IllegalArgumentException::class.java).isThrownBy { Gzip(-1) }
        assertThatExceptionOfType(IllegalArgumentException::class.java).isThrownBy { Gzip(10) }
        assertThatExceptionOfType(IllegalArgumentException::class.java).isThrownBy { Brotli(-1) }
        assertThatExceptionOfType(IllegalArgumentException::class.java).isThrownBy { Brotli(12) }
        assertThatExceptionOfType(IllegalArgumentException::class.java).isThrownBy { Zstd(-1) }
        assertThatExceptionOfType(IllegalArgumentException::class.java).isThrownBy { Zstd(23) }
    }

    @Test
    fun `compression availability and strategy behavior`() {
        // Test availability checking methods
        assertThat(CompressionStrategy.brotli4jPresent()).isTrue()
        assertThat(CompressionStrategy.zstdJniPresent()).isTrue()

        // Test strategy creation with different combinations
        val allFormats = CompressionStrategy(Brotli(4), Gzip(6), Zstd(3))
        assertThat(allFormats.compressors).hasSizeGreaterThanOrEqualTo(2) // at least gzip + one other

        val gzipOnly = CompressionStrategy(null, Gzip(6), null)
        assertThat(gzipOnly.compressors).hasSize(1)
        assertThat(gzipOnly.compressors[0].encoding()).isEqualTo("gzip")

        // Test backward compatibility constructor
        val backwardCompat = CompressionStrategy(Brotli(4), Gzip(6))
        assertThat(backwardCompat.compressors).hasSizeGreaterThanOrEqualTo(1)

        // Test compression type selection
        val compressors = allFormats.compressors
        assertThat(compressors.forType("gzip")).isNotNull()
        assertThat(compressors.forType("GZIP")).isNotNull() // case insensitive
        if (CompressionStrategy.brotliImplAvailable()) {
            assertThat(compressors.forType("br")).isNotNull()
        }
        if (CompressionStrategy.zstdImplAvailable()) {
            assertThat(compressors.forType("zstd")).isNotNull()
        }
        assertThat(compressors.forType("unknown")).isNull()
    }

    @Test
    @EnabledIf("zstdAvailable")
    fun `ZstdCompressor implementation works correctly`() {
        // Test compressor creation and properties
        val compressor = ZstdCompressor(5)
        assertThat(compressor.level).isEqualTo(5)
        assertThat(compressor.encoding()).isEqualTo("zstd")
        assertThat(compressor.extension()).isEqualTo(".zst")

        // Test level validation
        assertThatExceptionOfType(IllegalArgumentException::class.java).isThrownBy { ZstdCompressor(-1) }
        assertThatExceptionOfType(IllegalArgumentException::class.java).isThrownBy { ZstdCompressor(23) }

        // Test compression actually works
        val testData = "Hello World!".repeat(100)
        val outputStream = ByteArrayOutputStream()
        val compressedStream = compressor.compress(outputStream)
        compressedStream.write(testData.toByteArray())
        compressedStream.close()

        assertThat(outputStream.size()).isGreaterThan(0)
        assertThat(outputStream.size()).isLessThan(testData.length) // should be compressed

        // Test decompression to verify correctness
        val decompressedStream = ZstdInputStream(outputStream.toByteArray().inputStream())
        val decompressed = String(decompressedStream.readBytes())
        assertThat(decompressed).isEqualTo(testData)
    }

    @Test
    fun `doesn't compress when Accept-Encoding is not set`() = testStaticFiles(superCompressingConfig) { app, http ->
        app.addTestEndpoints()
        Unirest.get(http.origin + "/huge").header(Header.ACCEPT_ENCODING, "null").asString().let { response -> // dynamic
            assertThat(response.body.length).isEqualTo(hugeLength)
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEmpty()
        }
        Unirest.get(http.origin + "/html.html").header(Header.ACCEPT_ENCODING, "null").asString().let { response -> // static
            assertThat(response.body.length).isEqualTo(testDocument.length)
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEmpty()
        }
    }

    @Test
    fun `honours quality values in Accept-Encoding`() {
        val strategy = CompressionStrategy(null, Gzip())
        assertThat(strategy.findMatchingCompressor("gzip;q=0.8")?.encoding()).isEqualTo("gzip")
        assertThat(strategy.findMatchingCompressor("gzip ; q=1.0")?.encoding()).isEqualTo("gzip")
        assertThat(strategy.findMatchingCompressor("gzip;q=0")).isNull()
        assertThat(strategy.findMatchingCompressor("gzip;q=0.000")).isNull()
        assertThat(strategy.findMatchingCompressor("br, gzip;q=0")).isNull()
    }

    @Test
    fun `doesn't compress when response is too small`() = testStaticFiles(customCompressionConfig(tinyLength + 1)) { app, http ->
        app.addTestEndpoints()
        Unirest.get(http.origin + "/tiny").header(Header.ACCEPT_ENCODING, "br, gzip").asString().let { response -> // dynamic
            assertThat(response.body.length).isEqualTo(tinyLength)
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEmpty()
        }
        Unirest.get(http.origin + "/html.html").header(Header.ACCEPT_ENCODING, "br, gzip").asString().let { response -> // static
            assertThat(response.body.length).isEqualTo(testDocument.length)
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEmpty()
        }
    }

    @Test
    fun `doesn't compress when compression is disabled`() = TestUtil.test(
        Javalin.create { it.http.compressionStrategy = CompressionStrategy.NONE }.addTestEndpoints()
    ) { _, http ->
        Unirest.get(http.origin + "/huge").header(Header.ACCEPT_ENCODING, "br, gzip").asString().let { response -> // dynamic
            assertThat(response.body.length).isEqualTo(hugeLength)
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEmpty()
        }
    }

    @Test
    fun `does gzip when Accept-Encoding header is set and size is big enough`() = testStaticFiles(superCompressingConfig) { app, http ->
        app.addTestEndpoints()
        getResponse(http.origin, "/huge", "gzip").let { response -> // dynamic
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("gzip")
            assertThat(response.body!!.contentLength()).isEqualTo(7740L) // hardcoded because lazy
        }
        getResponse(http.origin, "/html.html", "gzip").let { response -> // static
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("gzip")
            assertThat(response.body!!.contentLength()).isBetween(170L, 180L) // hardcoded because lazy
        }
    }

    @Test
    @EnabledIf("brotliAvailable")
    fun `does brotli when Accept-Encoding header is set and size is big enough`() = testStaticFiles(superCompressingConfig) { app, http ->
        app.addTestEndpoints()
        getResponse(http.origin, "/huge", "br").let { response -> // dynamic
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("br")
            assertThat(response.body!!.contentLength()).isEqualTo(2235L) // hardcoded because lazy
        }
        getResponse(http.origin, "/html.html", "br").let { response -> // static
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("br")
            assertThat(response.body!!.contentLength()).isBetween(130L, 150L) // hardcoded because lazy
        }
    }

    @Test
    fun `doesn't gzip when gzip is disabled`() = testStaticFiles({ cfg ->
        cfg.http.compressionStrategy = CompressionStrategy(brotli = Brotli())
        cfg.staticFiles.add("/public", Location.CLASSPATH)
    }) { app, http ->
        app.addTestEndpoints()
        Unirest.get(http.origin + "/huge").header(Header.ACCEPT_ENCODING, "gzip").asString().let { response -> // dynamic
            assertThat(response.body.length).isEqualTo(hugeLength)
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEmpty()
        }
    }

    @Test
    fun `doesn't brotli when brotli is disabled`() = testStaticFiles(brotliDisabledConfig) { app, http ->
        app.addTestEndpoints()
        Unirest.get(http.origin + "/huge").header(Header.ACCEPT_ENCODING, "bz").asString().let { response -> // dynamic
            assertThat(response.body.length).isEqualTo(hugeLength)
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEmpty()
        }
    }

    @Test
    @EnabledIf("brotliAvailable")
    fun `chooses brotli when both enabled and supported`() = testStaticFiles(superCompressingConfig) { app, http ->
        app.addTestEndpoints()
        getResponse(http.origin, "/huge", "br, gzip").let { response -> // dynamic
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("br")
            assertThat(response.body!!.contentLength()).isEqualTo(2235L) // hardcoded because lazy
        }
    }

    @Test
    fun `does gzip when brotli disabled, but both requested`() = testStaticFiles(brotliDisabledConfig) { app, http ->
        app.addTestEndpoints()
        getResponse(http.origin, "/huge", "br, gzip").let { response -> // dynamic
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("gzip")
            assertThat(response.body!!.contentLength()).isEqualTo(7740L) // hardcoded because lazy
        }
    }

    @Test
    fun `does gzip when CompressionStrategy not set`() = TestUtil.test(Javalin.create().addTestEndpoints()) { _, http ->
        getResponse(http.origin, "/huge", "br, gzip").let { response -> // dynamic
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("gzip")
            assertThat(response.body!!.contentLength()).isEqualTo(7740L) // hardcoded because lazy
        }
    }

    @Test
    fun `writes ETag when uncompressed`() = testStaticFiles(etagConfig) { app, http ->
        app.addTestEndpoints()
        getResponse(http.origin, "/huge", "null").let { response -> // dynamic
            assertThat(response.headers[Header.CONTENT_ENCODING]).isNull()
            assertThat(response.headers[Header.ETAG]).isNotNull()
        }
        getResponse(http.origin, "/html.html", "null").let { response -> // static
            assertThat(response.headers[Header.CONTENT_ENCODING]).isNull()
            assertThat(response.headers[Header.ETAG]).isNotNull()
        }
    }

    @Test
    fun `writes ETag when compressed`() = testStaticFiles(etagConfig) { app, http ->
        app.addTestEndpoints()
        getResponse(http.origin, "/huge", "gzip").let { response -> // dynamic
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("gzip")
            assertThat(response.headers[Header.ETAG]).isNotNull()
        }
        getResponse(http.origin, "/html.html", "gzip").let { response -> // static
            assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("gzip")
            assertThat(response.headers[Header.ETAG]).isNotNull()
        }
    }

    @Test
    fun `dynamic handler responds with 304 when ETag is set`() = testStaticFiles(etagConfig) { app, http ->
        app.addTestEndpoints()
        val firstRes = getResponse(http.origin, "/huge", "br, gzip")
        val etag = firstRes.headers[Header.ETAG] ?: ""
        val secondRes = getResponseWithEtag(http.origin, "/huge", "gzip", etag)
        assertThat(secondRes.code).isEqualTo(304)
    }

    @Test
    fun `static handler responds with 304 when ETag is set`() = testStaticFiles(etagConfig) { _, http ->
        val firstRes = getResponse(http.origin, "/html.html", "br, gzip")
        val etag = firstRes.headers[Header.ETAG] ?: ""
        val secondRes = getResponseWithEtag(http.origin, "/html.html", "gzip", etag)
        assertThat(secondRes.code).isEqualTo(304)
    }

    @Test
    fun `gzip works for large static files`() {
        val path = "/webjars/swagger-ui/${TestDependency.swaggerVersion}/swagger-ui-bundle.js"
        testStaticFiles({ cfg ->
            cfg.http.compressionStrategy = CompressionStrategy.GZIP
            cfg.staticFiles.enableWebjars()
        }) { _, http ->
            assertValidGzipResponse(http.origin, path)
        }
    }

    @Test
    fun `svg images are compressed by default`() = testStaticFiles({ cfg ->
        cfg.staticFiles.add("/public", Location.CLASSPATH)
        cfg.http.compressionStrategy = CompressionStrategy(Brotli(), Gzip())
    }) { _, http ->
        assertValidGzipResponse(http.origin, "/svg.svg")
        assertValidBrotliResponse(http.origin, "/svg.svg")
    }

    @Test
    fun `svg compression can be disabled`() = testStaticFiles({ cfg ->
        cfg.staticFiles.add("/public", Location.CLASSPATH)
        cfg.http.compressionStrategy = CompressionStrategy(Brotli(), Gzip()).apply { allowedMimeTypes = listOf() }
    }) { _, http ->
        getResponse(http.origin, "/svg.svg", "gzip").let { response ->
            assertThat(response.headers[Header.CONTENT_ENCODING]).isNull()
        }
    }

    @Test
    @EnabledIf("brotliAvailable")
    fun `brotli works for large static files`() {
        val path = "/webjars/swagger-ui/${TestDependency.swaggerVersion}/swagger-ui-bundle.js"
        testStaticFiles({ cfg ->
            cfg.http.compressionStrategy = CompressionStrategy(Brotli())
            cfg.staticFiles.enableWebjars()
        }) { _, http ->
            assertValidBrotliResponse(http.origin, path)
        }
    }

    @Test
    @EnabledIf("brotliAvailable")
    fun `brotli works for dynamic responses of different sizes`() = testStaticFiles(superCompressingConfig) { app, http ->
        listOf(10, 100, 1000, 10_000).forEach { size ->
            app.unsafe.routes.get("/$size") { it.result(testDocument.repeat(size)) }
            assertValidBrotliResponse(http.origin, "/$size")
        }
    }

    @Test
    @EnabledIf("zstdAvailable")
    fun `zstd compression works comprehensively`() {
        // Test basic zstd compression with dynamic content of various sizes
        testStaticFiles(zstdOnlyConfig) { app, http ->
            app.addTestEndpoints()
            // Test different response sizes - small, medium, large
            listOf(10, 100, 1000, 10_000).forEach { size ->
                app.unsafe.routes.get("/$size") { it.result(testDocument.repeat(size)) }
                assertValidZstdResponse(http.origin, "/$size")
            }

            // Test large dynamic response
            getResponse(http.origin, "/huge", "zstd").let { response ->
                assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("zstd")
                assertThat(response.body!!.contentLength()).isLessThan(10000L) // should be compressed
            }

            // Test static file compression
            getResponse(http.origin, "/html.html", "zstd").let { response ->
                assertThat(response.headers[Header.CONTENT_ENCODING]).isEqualTo("zstd")
            }
        }

        // Test zstd with large static files (Webjars)
        testStaticFiles({ cfg ->
            cfg.http.compressionStrategy = CompressionStrategy(zstd = Zstd())
            cfg.staticFiles.enableWebjars()
        }) { _, http ->
            val path = "/webjars/swagger-ui/${TestDependency.swaggerVersion}/swagger-ui-bundle.js"
            assertValidZstdResponse(http.origin, path)
        }

        // Test priority when multiple formats available (zstd should be chosen over others)
        testStaticFiles({ cfg ->
            cfg.staticFiles.add("/public", Location.CLASSPATH)
            cfg.http.compressionStrategy = CompressionStrategy(Brotli(), Gzip(), Zstd()).apply {
                defaultMinSizeForCompression = 1
            }
        }) { _, http ->
            // Test that all formats work
            assertValidGzipResponse(http.origin, "/svg.svg")
            assertValidBrotliResponse(http.origin, "/svg.svg")
            assertValidZstdResponse(http.origin, "/svg.svg")

            // Test preference order - browser usually sends multiple encodings
            getResponse(http.origin, "/svg.svg", "gzip, deflate, br, zstd").let { response ->
                // Should choose one of the available formats
                assertThat(response.headers[Header.CONTENT_ENCODING]).isIn("gzip", "br", "zstd")
            }
        }
    }

    @Test
    fun `compression handles edge cases and error scenarios`() {
        // Test CompressionStrategy with null values
        val emptyStrategy = CompressionStrategy(null, null, null)
        assertThat(emptyStrategy.compressors).isEmpty()

        // Test NONE strategy
        assertThat(CompressionStrategy.NONE.compressors).isEmpty()

        // Test GZIP strategy
        assertThat(CompressionStrategy.GZIP.compressors).hasSize(1)
        assertThat(CompressionStrategy.GZIP.compressors[0].encoding()).isEqualTo("gzip")

        // Test that unknown compression types return null
        val gzipOnlyStrategy = CompressionStrategy(null, Gzip(), null)
        assertThat(gzipOnlyStrategy.compressors.forType("unknown")).isNull()
        assertThat(gzipOnlyStrategy.compressors.forType("")).isNull()

        // Test case insensitive compression type matching
        assertThat(gzipOnlyStrategy.compressors.forType("GZIP")).isNotNull()
        assertThat(gzipOnlyStrategy.compressors.forType("gzip")).isNotNull()
        assertThat(gzipOnlyStrategy.compressors.forType("GZip")).isNotNull()

        // Test that Zstd configuration has sensible defaults
        val defaultZstd = Zstd()
        assertThat(defaultZstd.level).isEqualTo(3)

        // Test CompressionType enum values
        assertThat(CompressionType.ZSTD.typeName).isEqualTo("zstd")
        assertThat(CompressionType.ZSTD.extension).isEqualTo(".zst")
        assertThat(CompressionType.GZIP.typeName).isEqualTo("gzip")
        assertThat(CompressionType.GZIP.extension).isEqualTo(".gz")
        assertThat(CompressionType.BR.typeName).isEqualTo("br")
        assertThat(CompressionType.BR.extension).isEqualTo(".br")
        assertThat(CompressionType.NONE.typeName).isEqualTo("")
        assertThat(CompressionType.NONE.extension).isEqualTo("")
    }

    @Test
    fun `gzip works for dynamic responses of different sizes`() = testStaticFiles(superCompressingConfig) { app, http ->
        listOf(10, 100, 1000, 10_000).forEach { size ->
            app.unsafe.routes.get("/$size") { it.result(testDocument.repeat(size)) }
            assertValidGzipResponse(http.origin, "/$size")
        }
    }

    @Test
    fun `doesn't compress media files`() = testStaticFiles({ cfg ->
        cfg.staticFiles.add("/upload-test", Location.CLASSPATH)
    }) { _, http ->
        assertUncompressedResponse(http.origin, "/image.png")
        assertUncompressedResponse(http.origin, "/sound.mp3")
    }

    @Test
    fun `doesn't compress pre-compressed files`() = testStaticFiles({ cfg ->
        cfg.staticFiles.add("/public", Location.CLASSPATH)
        cfg.staticFiles.enableWebjars()
    }) { _, http ->
        assertUncompressedResponse(http.origin, "/webjars/swagger-ui/${TestDependency.swaggerVersion}/swagger-ui.js.gz")
        assertUncompressedResponse(http.origin, "/readme.md.br")
    }

    @Test
    fun `doesn't compress when static files were pre-compressed`() {
        val path = "/script.js"
        testStaticFiles({ cfg ->
            cfg.http.compressionStrategy = CompressionStrategy.GZIP
            cfg.staticFiles.enableWebjars()
            cfg.staticFiles.add { staticFiles ->
                staticFiles.precompressMaxSize = 2 * 1024 * 1024
                staticFiles.directory = "/public"
                staticFiles.location = Location.CLASSPATH
            }
            cfg.http.compressionStrategy.defaultMinSizeForCompression = 0 // minSize to enable automatic compress
        }) { _, http ->
            assertValidGzipResponse(http.origin, path)
        }
    }

    @Test
    fun `writeJsonStream doesn't flush the elements`() {
        listOf(JavalinJackson(), JavalinJackson3(), JavalinGson()).forEach { mapper ->
            TestUtil.test(Javalin.create {
                it.jsonMapper(mapper)
                it.routes.get("/") { ctx -> ctx.writeJsonStream(listOf("a", "b").stream()) }
                it.routes.after { ctx -> ctx.header("Committed", ctx.res().isCommitted.toString()) }
            }) { _, http ->
                val response = getResponse(http.origin, "/", "null")
                assertThat(response.header("Committed")).isEqualTo("false")
                assertThat(response.body!!.string()).isEqualTo("""["a","b"]""")
            }
        }
    }

    private fun buildSampleJson(chunksOf20Chars: Int): String {
        val obj = """{"value":123456789}""" // 19 chars, will be 20 with comma
        return List(chunksOf20Chars) { obj }.joinToString(",", "[", "]")
    }
    private val sampleJson100 = buildSampleJson(5)
    private val sampleJson10k = buildSampleJson(500)
    private fun testValidCompressionHandler(handler: Handler) {
        val gzipTestApp = Javalin.create {
            it.http.compressionStrategy = CompressionStrategy.GZIP
            it.routes.get("/gzip-test", handler)
        }
        TestUtil.test(gzipTestApp) { _, http ->
            assertValidGzipResponse(http.origin, "/gzip-test")
        }
        val brotliTestApp = Javalin.create {
            it.http.compressionStrategy = CompressionStrategy(Brotli())
            it.routes.get("/brotli-test", handler)
        }
        TestUtil.test(brotliTestApp) { _, http ->
            assertValidBrotliResponse(http.origin, "/brotli-test")
        }
    }
    private fun testValidUncompressedHandler(handler: Handler) {
        val uncompressedTestApp = Javalin.create {
            it.http.compressionStrategy = CompressionStrategy.GZIP // compression is enabled so that we can test minSizeForCompression thresholds
            it.routes.get("/uncompressed-test", handler)
        }
        TestUtil.test(uncompressedTestApp) { _, http ->
            assertUncompressedResponse(http.origin, "/uncompressed-test")
        }
    }

    @Test
    fun `compresses a large string of JSON`() {
        testValidCompressionHandler { ctx ->
            ctx.contentType(ContentType.APPLICATION_JSON).result(sampleJson10k)
        }
        testValidUncompressedHandler { ctx ->
            ctx.minSizeForCompression(sampleJson10k.length + 1)
            ctx.contentType(ContentType.APPLICATION_JSON).result(sampleJson10k)
        }
    }

    @Test
    fun `compresses a large string of JSON with direct single byte writes to outputStream`() {
        testValidCompressionHandler { ctx ->
            ctx.contentType(ContentType.APPLICATION_JSON)
            ctx.minSizeForCompression(0) // must force compression to use single byte writes
            val out = ctx.outputStream()
            sampleJson10k.forEach { out.write(it.code) }
        }
        testValidUncompressedHandler { ctx ->
            ctx.contentType(ContentType.APPLICATION_JSON)
            val out = ctx.outputStream()
            sampleJson10k.forEach { out.write(it.code) } // first write is one byte, so no compression
        }
    }

    @Test
    fun `compresses a large string of JSON with direct byte array writes to outputStream`() {
        testValidCompressionHandler { ctx ->
            ctx.contentType(ContentType.APPLICATION_JSON)
            val out = ctx.outputStream()
            sampleJson10k.map { it.code.toByte() }.toByteArray().let { bytes -> out.write(bytes) }
        }
        testValidUncompressedHandler { ctx ->
            ctx.contentType(ContentType.APPLICATION_JSON)
            ctx.minSizeForCompression(sampleJson10k.length + 1)
            val out = ctx.outputStream()
            sampleJson10k.map { it.code.toByte() }.toByteArray().let { bytes -> out.write(bytes) }
        }
    }

    @Test
    fun `compresses a small string of JSON with direct byte array writes to outputStream`() {
        testValidCompressionHandler { ctx ->
            ctx.contentType(ContentType.APPLICATION_JSON)
            ctx.minSizeForCompression(0) // must force compression since small string is below default threshold
            val out = ctx.outputStream()
            sampleJson100.map { it.code.toByte() }.toByteArray().let { bytes -> out.write(bytes) }
        }
        testValidUncompressedHandler { ctx ->
            ctx.contentType(ContentType.APPLICATION_JSON)
            val out = ctx.outputStream()
            sampleJson100.map { it.code.toByte() }.toByteArray().let { bytes -> out.write(bytes) }
        }
    }

    @Test
    fun `disableCompression disables compression even if size is big`() = testStaticFiles(superCompressingConfig) { app, http ->
        app.unsafe.routes.get("/disabled-compression") { ctx ->
            ctx.disableCompression()
            ctx.result("a".repeat(10_000))
        }

        val response = getResponse(http.origin, "/disabled-compression", "br, gzip")

        assertThat(response.header(Header.CONTENT_ENCODING)).isNull()
    }

    @Test
    fun `compresses a large Stream of JSON`() {
        data class Foo(val value: Long) // will become 19 chars in JSON, 20 with comma separator
        fun createLargeJsonStream() = generateSequence { Foo(123456789) }.take(500).asStream() // > 10,000 chars
        testValidCompressionHandler { ctx ->
            ctx.writeJsonStream(createLargeJsonStream())
        }
        // no test for uncompressed since writing a Stream<T> forces compression
    }

    @Test
    fun `flush sends the data written to outputStream so far`() {
        val firstChunk = "a".repeat(2_000)
        // not "br", because Brotli4jInputStream holds back data until it has read more input
        listOf("null", "gzip", "zstd").forEach { encoding ->
            val firstChunkReceived = CountDownLatch(1)
            var receivedBeforeEnd = false
            TestUtil.test(Javalin.create {
                it.http.compressionStrategy = CompressionStrategy(null, Gzip(), Zstd())
                it.routes.get("/") { ctx ->
                    ctx.outputStream().write(firstChunk.toByteArray())
                    ctx.outputStream().flush()
                    receivedBeforeEnd = firstChunkReceived.await(3, TimeUnit.SECONDS)
                    ctx.outputStream().write("end".toByteArray())
                }
            }) { _, http ->
                val response = getResponse(http.origin, "/", encoding)
                assertThat(response.header(Header.CONTENT_ENCODING) ?: "null").isEqualTo(encoding)
                val body = decompressedStream(response)
                val received = ByteArray(firstChunk.length).also { buffer -> body.readNBytes(buffer, 0, buffer.size) }
                assertThat(String(received)).isEqualTo(firstChunk)
                firstChunkReceived.countDown()
                assertThat(String(body.readBytes())).isEqualTo("end")
            }
            assertThat(receivedBeforeEnd).describedAs("first chunk received before the end of the response ($encoding)").isTrue()
        }
    }

    @Test
    fun `only compresses when it can still be decided before the response is committed`() = TestUtil.test(Javalin.create {
        it.http.compressionStrategy = CompressionStrategy.GZIP
        it.routes.get("/flush") { ctx ->
            ctx.outputStream().flush()
            ctx.outputStream().write(sampleJson10k.toByteArray())
        }
        it.routes.get("/forced") { ctx ->
            ctx.minSizeForCompression(0)
            ctx.outputStream().flush()
            ctx.outputStream().write(sampleJson10k.toByteArray())
        }
        it.routes.get("/flush-buffer") { ctx ->
            ctx.res().flushBuffer()
            ctx.result(sampleJson10k)
        }
    }) { _, http ->
        listOf("/flush", "/flush-buffer").forEach { path ->
            val response = getResponse(http.origin, path, "gzip")
            assertThat(response.header(Header.CONTENT_ENCODING)).isNull()
            assertThat(response.body!!.string()).isEqualTo(sampleJson10k)
        }
        assertValidGzipResponse(http.origin, "/forced")
    }

    @Test
    fun `async request is completed when the client disconnects from a compressed stream`() {
        val completed = CountDownLatch(1)
        TestUtil.test(Javalin.create {
            it.http.compressionStrategy = CompressionStrategy.GZIP
            it.routes.get("/") { ctx ->
                ctx.async {
                    ctx.req().asyncContext.addListener(AsyncUtil.newAsyncListener(onComplete = { completed.countDown() }))
                    while (true) { // until the write fails
                        ctx.outputStream().write(sampleJson10k.toByteArray())
                        ctx.outputStream().flush()
                        Thread.sleep(10)
                    }
                }
            }
        }) { app, _ ->
            Socket("localhost", app.port()).use { socket ->
                socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\nAccept-Encoding: gzip\r\n\r\n".toByteArray())
                socket.getInputStream().read()
            }
            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue()
        }
    }

    @Test
    fun `outputStream can be flushed after it is closed`() {
        listOf("null", "gzip", "br", "zstd").forEach { encoding ->
            var failure: Throwable? = null
            TestUtil.test(Javalin.create {
                it.http.compressionStrategy = CompressionStrategy(Brotli(), Gzip(), Zstd())
                it.routes.get("/") { ctx ->
                    ctx.outputStream().use { out -> out.write(sampleJson10k.toByteArray()) }
                    failure = runCatching { ctx.outputStream().flush() }.exceptionOrNull()
                }
            }) { _, http ->
                val response = getResponse(http.origin, "/", encoding)
                assertThat(response.header(Header.CONTENT_ENCODING) ?: "null").isEqualTo(encoding)
                assertThat(response.body!!.bytes()).isNotEmpty()
            }
            assertThat(failure).describedAs(encoding).isNull()
        }
    }

    @Test
    @EnabledIf("brotliAvailable")
    fun `assure preferred compressor is respected (br)`() = testStaticFiles(preferredCompressorsConfig(listOf(
        CompressionType.BR, CompressionType.GZIP
    ))) { app, http ->
        app.addTestEndpoints()
        getResponse(http.origin, "/huge", "gzip, br").let { response -> // dynamic
            assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("br")
        }
        getResponse(http.origin, "/svg.svg", "gzip, br").let { response -> // static
            assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("br")
        }

        getResponse(http.origin, "/huge", "br, gzip").let { response -> // dynamic
            assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("br")
        }
        getResponse(http.origin, "/svg.svg", "br, gzip").let { response -> // static
            assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("br")
        }

        getResponse(http.origin, "/huge", "").let { response -> // dynamic
            assertThat(response.header(Header.CONTENT_ENCODING)).isNull()
        }
        getResponse(http.origin, "/svg.svg", "").let { response -> // static
            assertThat(response.header(Header.CONTENT_ENCODING)).isNull()
        }
    }

    @Test
    @EnabledIf("brotliAvailable")
    fun `assure preferred compressor is respected (gzip)`() = testStaticFiles(preferredCompressorsConfig(listOf(
        CompressionType.GZIP, CompressionType.BR
    ))) { app, http ->
        app.addTestEndpoints()
        getResponse(http.origin, "/huge", "gzip, br").let { response -> // dynamic
            assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("gzip")
        }
        getResponse(http.origin, "/svg.svg", "gzip, br").let { response -> // static
            assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("gzip")
        }

        getResponse(http.origin, "/huge", "br, gzip").let { response -> // dynamic
            assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("gzip")
        }
        getResponse(http.origin, "/svg.svg", "br, gzip").let { response -> // static
            assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("gzip")
        }

        getResponse(http.origin, "/huge", "").let { response -> // dynamic
            assertThat(response.header(Header.CONTENT_ENCODING)).isNull()
        }
        getResponse(http.origin, "/svg.svg", "").let { response -> // static
            assertThat(response.header(Header.CONTENT_ENCODING)).isNull()
        }
    }

    private fun assertUncompressedResponse(origin: String, url: String) {
        val response = getResponse(origin, url, "br, gzip, zstd")
        assertThat(response.code).isLessThan(400)
        assertThat(response.header(Header.CONTENT_ENCODING)).isNull()
        val uncompressedResponse = getResponse(origin, url, "null").body!!.string()
        assertThat(response.body!!.string()).isEqualTo(uncompressedResponse)
    }

    private fun assertValidBrotliResponse(origin: String, url: String) {
        val response = getResponse(origin, url, "br")
        assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("br")
        val brotliInputStream = when {
            CompressionStrategy.brotli4jAvailable() -> Brotli4jInputStream(response.body!!.byteStream())
            else -> throw RuntimeException("No brotli implementation found")
        }
        val decompressed = String(brotliInputStream.readBytes())
        val uncompressedResponse = getResponse(origin, url, "null").body!!.string()
        assertThat(decompressed).isEqualTo(uncompressedResponse)
    }

    private fun assertValidGzipResponse(origin: String, url: String) {
        val response = getResponse(origin, url, "gzip")
        assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("gzip")
        val gzipInputStream = GZIPInputStream(response.body!!.byteStream())
        val decompressed = String(gzipInputStream.readBytes())
        val uncompressedResponse = getResponse(origin, url, "null").body!!.string()
        assertThat(decompressed).isEqualTo(uncompressedResponse)
    }

    private fun assertValidZstdResponse(origin: String, url: String) {
        val response = getResponse(origin, url, "zstd")
        assertThat(response.header(Header.CONTENT_ENCODING)).isEqualTo("zstd")
        val zstdInputStream = ZstdInputStream(response.body!!.byteStream())
        val decompressed = String(zstdInputStream.readBytes())
        val uncompressedResponse = getResponse(origin, url, "null").body!!.string()
        assertThat(decompressed).isEqualTo(uncompressedResponse)
    }

    private fun decompressedStream(response: Response): InputStream {
        val stream = response.body!!.byteStream()
        return when (response.header(Header.CONTENT_ENCODING)) {
            "gzip" -> GZIPInputStream(stream)
            "zstd" -> ZstdInputStream(stream)
            else -> stream
        }
    }

    // we need to use okhttp, because unirest omits the content-encoding header
    private fun getResponse(origin: String, url: String, encoding: String) = OkHttpClient()
        .newCall(
            Request.Builder()
                .url(origin + url)
                .header(Header.ACCEPT_ENCODING, encoding)
                .build()
        ).execute()

    // allows passing of multiple headers via string pairs
    private fun getResponseWithEtag(origin: String, url: String, encoding: String, etag: String): Response = OkHttpClient().newCall(
        Request.Builder()
            .url(origin + url)
            .header(Header.ACCEPT_ENCODING, encoding)
            .header(Header.IF_NONE_MATCH, etag)
            .build()
    ).execute()

    private fun brotliAvailable() = CompressionStrategy.brotliImplAvailable()

    private fun zstdAvailable() = CompressionStrategy.zstdImplAvailable()

}

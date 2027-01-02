/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin.staticfiles

import io.javalin.Javalin
import io.javalin.http.HttpStatus.NOT_FOUND
import io.javalin.http.HttpStatus.OK
import io.javalin.http.HttpStatus.UNAUTHORIZED
import io.javalin.http.UnauthorizedResponse
import io.javalin.http.staticfiles.JavalinStaticResourceHandler
import io.javalin.http.staticfiles.Location
import io.javalin.testing.TestEnvironment
import io.javalin.testing.TestUtil

import io.javalin.util.FileUtil
import okhttp3.OkHttpClient
import okhttp3.Protocol.H2_PRIOR_KNOWLEDGE
import okhttp3.Request
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory
import org.eclipse.jetty.server.HttpConnectionFactory
import org.eclipse.jetty.server.SecureRequestCustomizer
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.server.SslConnectionFactory
import org.eclipse.jetty.util.ssl.SslContextFactory
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.X509TrustManager
import kotlin.io.path.Path

class TestStaticFilesEdgeCases {

    @TempDir
    lateinit var workingDirectory: File

    @Test
    fun `server doesn't start for non-existent classpath folder`() = TestUtil.runLogLess {
        assertThatExceptionOfType(RuntimeException::class.java)
            .isThrownBy { Javalin.create { it.staticFiles.add("classpath-fake-folder", Location.CLASSPATH) }.start(0) }
            .withMessageContaining("Static resource directory with path: 'classpath-fake-folder' does not exist.")
    }

    @Test
    fun `server doesn't start for non-existent external folder`() = TestUtil.runLogLess {
        val workingDirectory = Path(System.getProperty("user.dir"))
        val fullExternalFakeFolderPath = workingDirectory.resolve("external-fake-folder")
        assertThatExceptionOfType(RuntimeException::class.java)
            .isThrownBy { Javalin.create { it.staticFiles.add("external-fake-folder", Location.EXTERNAL) }.start(0) }
            .withMessageContaining("Static resource directory with path: '$fullExternalFakeFolderPath' does not exist.")
    }

    @Test
    fun `server doesn't start for empty classpath folder`() = TestUtil.runLogLess {
        assertThatExceptionOfType(RuntimeException::class.java)
            .isThrownBy { Javalin.create { it.staticFiles.add(workingDirectory.absolutePath, Location.CLASSPATH) }.start(0) }
            .withMessageContaining("Static resource directory with path: '${workingDirectory.absolutePath}' does not exist.")
            .withMessageContaining("Depending on your setup, empty folders might not get copied to classpath.")
    }

    @Test
    fun `server starts for empty external folder`() = TestUtil.runLogLess {
        Javalin.create { it.staticFiles.add(workingDirectory.absolutePath, Location.EXTERNAL) }.start(0).stop()
    }

    @Test
    fun `test FileUtil`() {
        assertThat(FileUtil.readFile("src/test/external/html.html")).contains("<h1>HTML works</h1>")
        assertThat(FileUtil.readResource("/public/html.html")).contains("<h1>HTML works</h1>")
    }

    @Test
    fun `external files with encoded characters in their path are served`() {
        val files = mapOf(
            "/a%20b.txt" to "a b.txt",
            "/Einf%C3%BChrung%20Januar.txt" to "Einführung Januar.txt",
            "/100%25.txt" to "100%.txt",
            "/a%2520b.txt" to "a%20b.txt",
            "/a+b.txt" to "a+b.txt",
            "/%23%5B1%5D.txt" to "#[1].txt",
            "/sub%20dir/" to "sub dir/index.html",
        )
        files.values.forEach { File(workingDirectory, it).apply { parentFile.mkdirs() }.writeText(it) }
        for (maxSize in listOf(-1, 1000)) { // without and with precompression
            testStaticFiles({ cfg ->
                cfg.staticFiles.add {
                    it.hostedPath = "/hosted"
                    it.directory = workingDirectory.toPath().toRealPath().toString()
                    it.location = Location.EXTERNAL
                    it.precompressMaxSize = maxSize
                }
            }) { _, http ->
                files.forEach { (path, content) ->
                    assertThat(http.get("/hosted$path").body).describedAs(path).isEqualTo(content)
                }
                assertThat(http.get("/hosted/missing%20file.txt").status).isEqualTo(NOT_FOUND.code)
            }
        }
    }

    @Test
    fun `classpath files with encoded characters in their path are served`() = testStaticFiles({ it.staticFiles.add("/public") }) { _, http ->
        val response = http.get("/file%20with%20spaces.txt")
        assertThat(response.status).isEqualTo(OK.code)
        assertThat(response.body).contains("Spaces work")
    }

    @Test
    fun `before-handler with an encoded path runs before static files with that path`() {
        File(workingDirectory, "sub dir").mkdirs()
        File(workingDirectory, "sub dir/a.txt").writeText("content")
        testStaticFiles({
            it.staticFiles.add(workingDirectory.toPath().toRealPath().toString(), Location.EXTERNAL)
            it.routes.before("/sub%20dir/*") { throw UnauthorizedResponse() }
        }) { _, http ->
            assertThat(http.get("/sub%20dir/a.txt").status).isEqualTo(UNAUTHORIZED.code)
        }
    }

    @Test
    fun `JavalinStaticResourceHandler only serves a file through one spelling of its path`() {
        File(workingDirectory, "@dir/ü").mkdirs()
        File(workingDirectory, "@dir/ü/a+b.txt").writeText("content")
        TestUtil.test(Javalin.create {
            it.resourceHandler(JavalinStaticResourceHandler())
            it.staticFiles.add(workingDirectory.toPath().toRealPath().toString(), Location.EXTERNAL)
        }) { _, http ->
            assertThat(http.get("/@dir/%C3%BC/a+b.txt").body).isEqualTo("content")
            for (alias in listOf("/%40dir/%C3%BC/a+b.txt", "/@dir/%c3%bc/a+b.txt", "/@dir/%C3%BC/a%2Bb.txt", "/@dir%5C%C3%BC/a+b.txt")) {
                assertThat(http.get(alias).status).describedAs(alias).isEqualTo(NOT_FOUND.code)
            }
        }
    }

    @Test
    fun `static files works on http2 no ssl `() {
        // test http1 first:
        val http1App = Javalin.create { it.staticFiles.add("/public") }
        TestUtil.test(http1App) { _, http ->
            val response = http.get("/styles.css")
            assertThat(response.status).isEqualTo(OK.code)
            assertThat(response.body).contains("CSS works")
        }
        // then test http2:
        val port = ServerSocket(0).use { it.localPort }
        Javalin.create {
            it.staticFiles.add("/public")
            it.jetty.addConnector { server, httpConfiguration ->
                val http11 = HttpConnectionFactory(httpConfiguration)
                val http2 = HTTP2CServerConnectionFactory(httpConfiguration)
                ServerConnector(server, http11, http2).apply {
                    this.port = port
                }
            }
        }.start().also {
            val http2client = listOf(H2_PRIOR_KNOWLEDGE).let { OkHttpClient.Builder().protocols(it).build() }
            val path = "http://localhost:$port/styles.css"
            val response = http2client.newCall(Request.Builder().url(path).build()).execute()
            assertThat(response.code).isEqualTo(200)
            assertThat(response.protocol).isEqualTo(H2_PRIOR_KNOWLEDGE)
            assertThat(response.body?.string()).contains("CSS works")
        }.stop()
    }

    @Test
    fun `static files works on http2 with ssl and ALPN`() {
        val port = ServerSocket(0).use { it.localPort }
        Javalin.create {
            it.staticFiles.add("/public")
            it.jetty.addConnector { server, httpConfiguration ->
                httpConfiguration.addCustomizer(SecureRequestCustomizer(false))
                val http11 = HttpConnectionFactory(httpConfiguration)
                val http2 = HTTP2ServerConnectionFactory(httpConfiguration)
                val alpn = ALPNServerConnectionFactory()
                alpn.setDefaultProtocol(http11.protocol)
                val sslContextFactory = SslContextFactory.Server().apply {
                    keyStorePath = this::class.java.getResource("/keystore.jks")!!.toExternalForm()
                    keyStorePassword = "localhost"
                }
                val tlsHttp2 = SslConnectionFactory(sslContextFactory, alpn.protocol)
                ServerConnector(server, tlsHttp2, alpn, http2, http11).apply { this.port = port }
            }
        }.start().also {
            assertThat(untrustedHttpsCall(port, "/idontexist.css").code).isEqualTo(404)
            val response = untrustedHttpsCall(port, "/styles.css")
            assertThat(response.code).isEqualTo(200)
            assertThat(response.body?.string()).contains("CSS works")
        }.stop()
    }

    @Test
    fun `static files works on https`() {
        if (TestEnvironment.isMac && TestEnvironment.isCiServer) return // TODO: no idea why this fails on mac ci
        val port = ServerSocket(0).use { it.localPort }
        Javalin.create {
            it.staticFiles.add("/public")
            it.jetty.addConnector { server, _ ->
                ServerConnector(server, SslContextFactory.Server().apply {
                    keyStorePath = this::class.java.getResource("/keystore.jks")!!.toExternalForm()
                    keyStorePassword = "localhost"
                }).apply { this.port = port }
            }
            it.jetty.addConnector { server, _ ->
                ServerConnector(server).apply { this.port = 0 }
            }
        }.start().also {
            val response = untrustedHttpsCall(port, "/styles.css")
            assertThat(response.code).isEqualTo(200)
            assertThat(response.body?.string()).contains("CSS works")
        }.stop()
    }

    private fun untrustedHttpsCall(port: Int, path: String) = untrustedClient().newCall(
        Request.Builder().url("https://localhost:$port$path").build()
    ).execute()

    /** Needed to accept self-signed certificates in okhttp... */
    private fun untrustedClient(): OkHttpClient {
        val trustAllCerts = arrayOf<X509TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(a: Array<X509Certificate>, b: String) {}
            override fun checkServerTrusted(a: Array<X509Certificate>, b: String) {}
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        })
        val sslContext = SSLContext.getInstance("SSL")
            .also { it.init(null, trustAllCerts, SecureRandom()) }
        return OkHttpClient.Builder().apply {
            sslSocketFactory(sslContext.socketFactory, trustAllCerts[0])
            hostnameVerifier { _: String?, _: SSLSession? -> true }
        }.build()
    }

}

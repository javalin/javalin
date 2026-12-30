/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin

import io.javalin.http.Header
import io.javalin.http.HttpStatus
import io.javalin.http.HttpStatus.IM_A_TEAPOT
import io.javalin.http.HttpStatus.MOVED_PERMANENTLY
import io.javalin.http.HttpStatus.NOT_FOUND
import io.javalin.plugin.bundled.RedirectToLowercasePathPlugin
import io.javalin.testing.TestUtil
import io.javalin.testing.httpCode
import kong.unirest.HttpResponse
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.assertj.core.api.Assertions.assertThatIllegalStateException
import org.junit.jupiter.api.Test

class TestRedirectToLowercasePathPlugin {

    private val testApp by lazy {
        Javalin.create {
            it.registerPlugin(RedirectToLowercasePathPlugin())
        }
    }

    @Test
    fun `exception is thrown when using non-lowercase paths with RedirectToLowercasePathPlugin`() = TestUtil.test(testApp) { app, _ ->
        assertThatIllegalArgumentException()
            .isThrownBy { app.unsafe.routes.get("/TEST") { } }
            .withMessage("Paths must be lowercase when using RedirectToLowercasePathPlugin")

        // complex segments are handled differently internally
        assertThatIllegalArgumentException()
            .isThrownBy { app.unsafe.routes.get("/HI-{world}") { } }
            .withMessage("Paths must be lowercase when using RedirectToLowercasePathPlugin")
    }

    @Test
    fun `exception is NOT thrown when using uppercase path params with RedirectToLowercasePathPlugin`() = TestUtil.test(testApp) { app, _ ->
        app.unsafe.routes.get("/{TEST}") { }
    }

    @Test
    fun `exception is thrown when using plugin with caseInsensitiveRoutes`() = TestUtil.test(testApp) { _, _ ->
        assertThatIllegalStateException()
            .isThrownBy {
                Javalin.create {
                    it.router.caseInsensitiveRoutes = true
                    it.registerPlugin(RedirectToLowercasePathPlugin())
                }
            }
            .withMessage("RedirectToLowercasePathPlugin is not compatible with caseInsensitiveRoutes")
    }

    @Test
    fun `only wrong cased requests are redirected`() = TestUtil.test(testApp) { app, http ->
        app.unsafe.routes.get("/my-endpoint") { it.status(IM_A_TEAPOT) }
        http.disableUnirestRedirects()
        assertThat(http.get("/my-endpoint").httpCode()).isEqualTo(IM_A_TEAPOT)
        assertThat(http.get("/my-eNdPOinT").httpCode()).isEqualTo(MOVED_PERMANENTLY)
        http.enableUnirestRedirects()
        assertThat(http.get("/my-eNdPOinT").httpCode()).isEqualTo(IM_A_TEAPOT)
    }

    @Test
    fun `only wrong cased requests are redirected complex segments edition`() = TestUtil.test(testApp) { app, http ->
        app.unsafe.routes.get("/my-{endpoint}") { it.status(IM_A_TEAPOT).result(it.pathParam("endpoint")) }
        http.disableUnirestRedirects()
        http.get("/my-endpoint").assertStatusAndBodyMatch(IM_A_TEAPOT, "endpoint")
        http.get("/my-ENDPOINT").assertStatusAndBodyMatch(IM_A_TEAPOT, "ENDPOINT")
        http.get("/MY-eNdPOinT").assertStatusAndBodyMatch(MOVED_PERMANENTLY, "Redirected")
        http.enableUnirestRedirects()
        http.get("/MY-eNdPOinT").assertStatusAndBodyMatch(IM_A_TEAPOT, "eNdPOinT")
    }

    @Test
    fun `non-lowercase path-params are not redirected`() = TestUtil.test(testApp) { app, http ->
        app.unsafe.routes.get("/path/{param}") { it.status(IM_A_TEAPOT) }
        http.disableUnirestRedirects()
        assertThat(http.get("/path/OnE").httpCode()).isEqualTo(IM_A_TEAPOT)
        http.enableUnirestRedirects()
    }

    @Test
    fun `query params are kept after redirect`() = TestUtil.test(testApp) { app, http ->
        app.unsafe.routes.get("/lowercase") { it.result(it.queryParam("qp")!!) }
        assertThat(http.getBody("/LOWERCASE?qp=UPPERCASE")).isEqualTo("UPPERCASE")
    }

    @Test
    fun `path params and query params work as expected`() = TestUtil.test(testApp) { app, http ->
        app.unsafe.routes.get("/user/{userId}") { it.result(it.pathParam("userId") + " " + it.queryParam("qp")!!) }
        assertThat(http.getBody("/UsEr/pkkummermo?qp=GladGutt")).isEqualTo("pkkummermo GladGutt")
    }

    @Test
    fun `path params follow by splat works`() = TestUtil.test(testApp) { app, http ->
        app.unsafe.routes.get("/{param}/*") { it.result(it.path()) }
        assertThat(http.getBody("/PaRaM/sPlAt")).isEqualTo("/PaRaM/sPlAt")
    }

    @Test
    fun `redirect keeps the context path`() = TestUtil.test(Javalin.create {
        it.router.contextPath = "/blog"
        it.registerPlugin(RedirectToLowercasePathPlugin())
    }) { app, http ->
        app.unsafe.routes.get("/users/{name}") { it.status(IM_A_TEAPOT) }
        http.disableUnirestRedirects()
        val response = http.get("/blog/Users/John")
        http.enableUnirestRedirects()
        assertThat(response.httpCode()).isEqualTo(MOVED_PERMANENTLY)
        assertThat(response.headers.getFirst(Header.LOCATION)).isEqualTo("/blog/users/John")
    }

    @Test
    fun `redirect does not change the case of wildcard match part`() = TestUtil.test(Javalin.create {
        it.router.contextPath = "/files"
        it.registerPlugin(RedirectToLowercasePathPlugin())
    }) { app, http ->
        app.unsafe.routes.get("/cats/*/pic.jpg") { it.status(IM_A_TEAPOT) }
        http.disableUnirestRedirects()
        val response = http.get("/files/cats/a/B/PIC.jpg")
        http.enableUnirestRedirects()
        assertThat(response.httpCode()).isEqualTo(MOVED_PERMANENTLY)
        assertThat(response.headers.getFirst(Header.LOCATION)).isEqualTo("/files/cats/a/B/pic.jpg")
    }

    @Test
    fun `redirect does not change the case of path param match part`() = TestUtil.test(Javalin.create {
        it.router.contextPath = "/files"
        it.registerPlugin(RedirectToLowercasePathPlugin())
    }) { app, http ->
        app.unsafe.routes.get("/cats/<path>/pic.jpg") { it.result(it.pathParam("path")) }
        http.disableUnirestRedirects()
        val response = http.get("/files/cats/a/B/PIC.jpg")
        http.enableUnirestRedirects()
        assertThat(response.httpCode()).isEqualTo(MOVED_PERMANENTLY)
        assertThat(response.headers.getFirst(Header.LOCATION)).isEqualTo("/files/cats/a/B/pic.jpg")
        assertThat(http.getBody("/files/cats/a/B/PIC.jpg")).isEqualTo("a/B")
    }

    @Test
    fun `redirect path always starts with a single slash`() = TestUtil.test(testApp) { app, http ->
        app.unsafe.routes.get("/<path>/files") { it.status(IM_A_TEAPOT) }
        http.disableUnirestRedirects()
        val response = http.get("//evil.com/FILES")
        http.enableUnirestRedirects()
        assertThat(response.httpCode()).isEqualTo(MOVED_PERMANENTLY)
        assertThat(response.headers.getFirst(Header.LOCATION)).isEqualTo("/evil.com/files")
    }

    @Test
    fun `plugin does nothing if lowercase path not found`() = TestUtil.test(testApp) { app, http ->
        app.unsafe.routes.get("/banana") { it.status(IM_A_TEAPOT) }
        http.disableUnirestRedirects()
        val response = http.get("/ananas")
        http.enableUnirestRedirects()
        assertThat(response.httpCode()).isEqualTo(NOT_FOUND)
    }

    private fun HttpResponse<String?>.assertStatusAndBodyMatch(status: HttpStatus, body: String) {
        assertThat(this.httpCode()).isEqualTo(status)
        assertThat(this.body).isNotNull.isEqualTo(body)
    }

}

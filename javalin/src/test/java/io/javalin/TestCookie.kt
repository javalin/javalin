package io.javalin

import io.javalin.http.Cookie
import io.javalin.http.Header
import io.javalin.http.HttpStatus
import io.javalin.http.SameSite
import io.javalin.testing.TestUtil
import kong.unirest.Unirest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.entry
import org.junit.jupiter.api.Test

class TestCookie {

    @Test
    fun `cookie set on unspecified path is set to root URL`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/cookie") { it.cookie(Cookie("key", "value")) }

        val setCookieResponse = http.get("/cookie")
        val cookiePath = setCookieResponse.headers.getFirst(Header.SET_COOKIE).split(";")[1].replaceFirst(" ", "")

        assertThat(cookiePath).isEqualTo("Path=/")
    }

    @Test
    fun `removing cookie without specifying path will remove cookie set to root URL`() = TestUtil.test { app, http ->
        val cookie = Cookie("key", "value")
        app.unsafe.routes.get("/cookie") { it.cookie(cookie) }
        app.unsafe.routes.get("/cookie-remove") { it.removeCookie(cookie.name) }
        val setCookieResponse = http.get("/cookie")
        assertThat(setCookieResponse.headers.getFirst(Header.SET_COOKIE)).isEqualTo("key=value; Path=/")

        val removeCookieResponse = http.get("/cookie-remove")

        assertThat(cookieIsEffectivelyRemoved(removeCookieResponse.headers.getFirst(Header.SET_COOKIE), "/")).isTrue
    }

    @Test
    fun `removing a __Host- or __Secure- cookie sends the Secure attribute`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/remove-host") { it.removeCookie("__Host-session") }
        app.unsafe.routes.get("/remove-secure") { it.removeCookie("__Secure-session") }
        app.unsafe.routes.get("/remove-plain") { it.removeCookie("session") }
        val sendsSecure = listOf("/remove-host", "/remove-secure", "/remove-plain").associateWith { http.get(it).headers.getFirst(Header.SET_COOKIE).contains("; Secure") }
        assertThat(sendsSecure).containsOnly(entry("/remove-host", true), entry("/remove-secure", true), entry("/remove-plain", false))
    }

    @Test
    fun `removing cookie without specifying path will not remove cookie set to non-root URL`() = TestUtil.test { app, http ->
        val cookie = Cookie("key", "value", path = "/some-path")
        app.unsafe.routes.get("/cookie") { it.cookie(cookie) }
        app.unsafe.routes.get("/cookie-remove") { it.removeCookie(cookie.name) }
        val setCookieResponse = http.get("/cookie")
        assertThat(setCookieResponse.headers.getFirst(Header.SET_COOKIE)).isEqualTo("key=value; Path=/some-path")

        val removeCookieResponse = http.get("/cookie-remove")

        assertThat(cookieIsEffectivelyRemoved(removeCookieResponse.headers.getFirst(Header.SET_COOKIE), "/some-path")).isFalse
    }

    /*
     * Requests
     */
    @Test
    fun `single cookie returns null when missing`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/read-cookie-1") { it.result("" + it.cookie("my-cookie")) }
        assertThat(http.getStatus("/read-cookie-1")).isEqualTo(HttpStatus.OK)
        assertThat(http.getBody("/read-cookie-1")).isEqualTo("null")
    }

    @Test
    fun `single cookie works`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/read-cookie-2") { it.result(it.cookie("my-cookie")!!) }
        val response = Unirest.get("${http.origin}/read-cookie-2").header(Header.COOKIE, "my-cookie=my-cookie-value").asString()
        assertThat(response.body).isEqualTo("my-cookie-value")
    }

    @Test
    fun `cookie-map returns empty when no cookies are set`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/read-cookie-3") { it.result(it.cookieMap().toString()) }
        assertThat(http.getStatus("/read-cookie-3")).isEqualTo(HttpStatus.OK)
        assertThat(http.getBody("/read-cookie-3")).isEqualTo("{}")
    }

    @Test
    fun `cookie-map returns all cookies if cookies are set`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/read-cookie-4") { it.result(it.cookieMap().toString()) }
        val response = Unirest.get("${http.origin}/read-cookie-4").header(Header.COOKIE, "k1=v1;k2=v2;k3=v3").asString()
        assertThat(response.body).isEqualTo("{k1=v1, k2=v2, k3=v3}")
    }

    /*
     * Responses
     */
    @Test
    fun `setting a cookie works`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookie") { it.cookie("Test", "Tast") }
        app.unsafe.routes.get("/get-cookie") { it.result(it.cookie("Test")!!) }
        assertThat(http.get("/create-cookie").headers.getFirst(Header.SET_COOKIE)).isEqualTo("Test=Tast; Path=/")
        assertThat(http.getStatus("/get-cookie")).isEqualTo(HttpStatus.OK)
        assertThat(http.getBody("/get-cookie")).isEqualTo("Tast")
    }

    @Test
    fun `setting a Cookie object works`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookie") { it.cookie(Cookie("Hest", "Hast", maxAge = 7)) }
        assertThat(http.get("/create-cookie").headers.getFirst(Header.SET_COOKIE)).contains("Hest=Hast")
        assertThat(http.get("/create-cookie").headers.getFirst(Header.SET_COOKIE)).contains("Max-Age=7")
    }

    @Test
    fun `can't set duplicate cookies when other cookies set`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookies") {
            it.cookie("Test-1", "1")
            it.cookie("Test-2", "2")
            it.cookie("Test-3", "3")
            it.cookie("Test-3", "4")  // duplicate
        }
        val response = http.get("/create-cookies")
        assertThat(response.headers[Header.SET_COOKIE]!!).contains("Test-1=1; Path=/")
        assertThat(response.headers[Header.SET_COOKIE]!!).contains("Test-2=2; Path=/")
        assertThat(response.headers[Header.SET_COOKIE]!!).contains("Test-3=4; Path=/")
        assertThat(response.headers[Header.SET_COOKIE]!!.size).isEqualTo(3)
    }

    @Test
    fun `can't set duplicate cookies when no other cookies set`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookies") {
            it.cookie("MyCookie", "A")
            it.cookie("MyCookie", "B")  // duplicate
        }
        val response = http.get("/create-cookies")
        assertThat(response.headers[Header.SET_COOKIE]!!).contains("MyCookie=B; Path=/")
        assertThat(response.headers[Header.SET_COOKIE]!!.size).isEqualTo(1)
    }

    @Test
    fun `can't set duplicate cookies when the new value is part of the old cookie`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookies") {
            it.cookie(Cookie("Count", "10", path = "/create-cookies"))
            it.cookie(Cookie("Count", "1", path = "/create-cookies"))  // duplicate, "1" is part of "Count=10; Path=/create-cookies"
        }
        val response = http.get("/create-cookies")
        assertThat(response.headers[Header.SET_COOKIE]!!).containsExactly("Count=1; Path=/create-cookies")
    }

    @Test
    fun `can't set duplicate cookies when the new value is empty`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookies") {
            it.cookie(Cookie("Name", "value", path = "/create-cookies"))
            it.cookie(Cookie("Name", "", path = "/create-cookies"))  // duplicate, every string contains ""
        }
        val response = http.get("/create-cookies")
        assertThat(response.headers[Header.SET_COOKIE]!!).hasSize(1)
        assertThat(response.headers[Header.SET_COOKIE]!!.single()).startsWith("Name=;")
    }

    @Test
    fun `setting the same cookie twice sends it once`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookies") {
            it.cookie(Cookie("Same", "A", path = "/create-cookies"))
            it.cookie(Cookie("Same", "A", path = "/create-cookies"))  // duplicate with the same value
        }
        val response = http.get("/create-cookies")
        assertThat(response.headers[Header.SET_COOKIE]!!).containsExactly("Same=A; Path=/create-cookies")
    }

    @Test
    fun `cookies with the same name but a different path or domain are all sent`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/clear-cookies") {
            it.removeCookie("s")
            it.cookie(Cookie("s", "", path = "/", maxAge = 0, domain = "example.com"))  // same name and path, other domain
            it.cookie(Cookie("p", "1", path = "/a"))
            it.cookie(Cookie("p", "2", path = "/b"))  // same name, other path
        }
        val cookies = http.get("/clear-cookies").headers[Header.SET_COOKIE]!!
        assertThat(cookies.filter { it.startsWith("s=") }).hasSize(2)
        assertThat(cookies.filter { it.startsWith("s=") }).anyMatch { it.contains("Domain=example.com", ignoreCase = true) }
        assertThat(cookies.filter { it.startsWith("s=") }).anyMatch { !it.contains("Domain=", ignoreCase = true) }
        assertThat(cookies.filter { it.startsWith("p=") }).containsExactly("p=1; Path=/a", "p=2; Path=/b")
    }

    @Test
    fun `can set samesite easily`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookie") { it.cookie(Cookie("Test", "Tast", sameSite = SameSite.STRICT)) }
        val cookie = http.get("/create-cookie").headers.getFirst(Header.SET_COOKIE)
        assertThat(cookie).isEqualTo("Test=Tast; Path=/; SameSite=Strict")
    }

    @Test
    fun `can set samesite and other properties`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookie") { it.cookie(Cookie("Test", "Tast", sameSite = SameSite.NONE, isHttpOnly = true, domain = "localhost")) }
        val cookie = http.get("/create-cookie").headers.getFirst(Header.SET_COOKIE)
        assertThat(cookie).isEqualTo("Test=Tast; Path=/; Domain=localhost; HttpOnly; SameSite=None")
    }

    @Test
    fun `samesite is only applied to the cookie that sets it`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookies") {
            it.cookie(Cookie("Plain", "1"))                              // no SameSite
            it.cookie(Cookie("Strict", "2", sameSite = SameSite.STRICT)) // SameSite=Strict
        }
        val cookies = http.get("/create-cookies").headers[Header.SET_COOKIE]!!
        assertThat(cookies.first { it.startsWith("Plain=") }).isEqualTo("Plain=1; Path=/")
        assertThat(cookies.first { it.startsWith("Strict=") }).isEqualTo("Strict=2; Path=/; SameSite=Strict")
    }

    @Test
    fun `samesite does not leak to a same-name cookie with a different path`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookies") {
            it.cookie(Cookie("session", "1", path = "/a"))
            it.cookie(Cookie("session", "2", path = "/b", sameSite = SameSite.STRICT))
        }
        val cookies = http.get("/create-cookies").headers[Header.SET_COOKIE]!!
        assertThat(cookies).containsExactly("session=1; Path=/a", "session=2; Path=/b; SameSite=Strict")
    }

    @Test
    fun `samesite is applied to a cookie with an empty path`() = TestUtil.test { app, http ->
        app.unsafe.routes.get("/create-cookie") { it.cookie(Cookie("session", "1", path = "", sameSite = SameSite.STRICT)) }
        val cookie = http.get("/create-cookie").headers.getFirst(Header.SET_COOKIE)
        assertThat(cookie).isEqualTo("session=1; SameSite=Strict")
    }

    private fun cookieIsEffectivelyRemoved(cookie: String, path: String): Boolean {
        val parts = cookie.split(";")
        val pathMatches = parts[1].split("=")[1].trim() == path
        val expiresEpoch = parts[2].trim() == "Expires=Thu, 01 Jan 1970 00:00:00 GMT"
        val maxAgeZero = parts.size > 3 && parts[3].trim() == "Max-Age=0"
        return pathMatches && (expiresEpoch || maxAgeZero)
    }
}

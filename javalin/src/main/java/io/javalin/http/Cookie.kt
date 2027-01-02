package io.javalin.http

import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.Cookie as ServletCookie

const val SAME_SITE = "SameSite"

/**
 * Value to define the `SameSite` property of a cookie.
 */
enum class SameSite(val value: String) {
    /** Means that the browser sends the cookie with both cross-site and same-site requests.*/
    NONE("$SAME_SITE=None"),

    /**
     * Means that the browser sends the cookie only for same-site requests,
     * that is, requests originating from the same site that set the cookie.
     * If a request originates from a different domain or scheme (even with
     * the same domain), no cookies with the SameSite=Strict attribute are sent.
     */
    STRICT("$SAME_SITE=Strict"),

    /**
     * Means that the cookie is not sent on cross-site requests, such as on
     * requests to load images or frames, but is sent when a user is navigating
     * to the origin site from an external site (for example, when following a link).
     * This is the default behavior if the SameSite attribute is not specified.
     */
    LAX("$SAME_SITE=Lax");

    override fun toString() = this.value
}

/**
 * An HTTP cookie (web cookie, browser cookie) is a small piece of data that a server
 * sends to a user's web browser. The browser may store the cookie and send it back
 * to the same server with later requests. Typically, an HTTP cookie is used to tell
 * if two requests come from the same browser.
 *
 * @param name the name of the cookie
 * @param value the value of the cookie
 * @param path indicates the path that must exist in the requested URL for the browser to
 * send the Cookie header. (default = "/")
 * @param maxAge indicates the number of seconds until the cookie expires.
 * A negative value means that the cookie is not stored persistently and will be deleted
 * when the Web browser exits. A zero value causes the cookie to be deleted. (default = -1)
 * @param secure indicates that the cookie is sent to the server only when a request is
 * made with the https: scheme (except on localhost), and therefore, is more resistant
 * to man-in-the-middle attacks (default: false)
 * @param isHttpOnly if true, forbids JavaScript from accessing the cookie, for example,
 * through the `Document.cookie` property. (default: false)
 * @param domain defines the host to which the cookie will be sent. If null this attribute
 * defaults to the host of the current document URL, not including subdomains. (default: null)
 * @param sameSite controls whether or not a cookie is sent with cross-site requests,
 * providing some protection against cross-site request forgery attacks (CSRF). (default: null)
 */
data class Cookie @JvmOverloads constructor(
    var name: String,
    var value: String,
    var path: String = "/",
    var maxAge: Int = -1,
    var secure: Boolean = false,
    var isHttpOnly: Boolean = false,
    var domain: String? = null,
    var sameSite: SameSite? = null
)

fun HttpServletResponse.setJavalinCookie(javalinCookie: Cookie) {
    val cookie = ServletCookie(javalinCookie.name, javalinCookie.value).apply {
        this.path = javalinCookie.path
        this.maxAge = javalinCookie.maxAge
        this.secure = javalinCookie.secure
        this.isHttpOnly = javalinCookie.isHttpOnly
        if (javalinCookie.domain != null) {
            // Null check required as Servlet API does domain.toLowerCase()
            // with the amusing comment "IE allegedly needs this"
            this.domain = javalinCookie.domain
        }
    }
    this.addCookie(cookie) // we rely on this method for formatting the cookie header
    (this.getHeaders(Header.SET_COOKIE) ?: listOf()).toMutableList().let { cookies -> // mutable list of all cookies
        val newCookieIndex = cookies.indexOfLast { it.startsWith("${cookie.name}=") } // addCookie appends the new cookie
        val newCookieScope = cookies.getOrNull(newCookieIndex)?.cookieScope()
        cookies.indices.reversed()
            .filter { it != newCookieIndex && cookies[it].startsWith("${cookie.name}=") && cookies[it].cookieScope() == newCookieScope }
            .forEach { cookies.removeAt(it) } // remove old cookie if duplicate name, path and domain
        cookies.removeFirstOrNull()?.let { first -> this.setHeader(Header.SET_COOKIE, first.addSameSite(javalinCookie, newCookieScope)) } // remove first cookie and use it to clear the header
        cookies.forEach { remaining -> this.addHeader(Header.SET_COOKIE, remaining.addSameSite(javalinCookie, newCookieScope)) } // add all remaining cookies
    }

}

/**
 * The path and domain of a Set-Cookie header value. A browser keeps cookies with the same
 * name but a different path or domain apart, so only a cookie with the same name, path
 * and domain is a duplicate.
 */
private fun String.cookieScope(): Pair<String?, String?> {
    val attributes = split(';').drop(1).map { it.trim() }
    fun attribute(name: String) = attributes.firstOrNull { it.startsWith("$name=", ignoreCase = true) }?.substringAfter('=')
    return attribute("Path") to attribute("Domain")?.lowercase()
}

fun HttpServletResponse.removeCookie(name: String, path: String?) =
    this.addCookie(jakarta.servlet.http.Cookie(name, "").apply {
        this.path = path
        this.maxAge = 0
        this.secure = name.startsWith("__Secure-") || name.startsWith("__Host-")
    })

fun String.addSameSite(cookie: Cookie, scope: Pair<String?, String?>? = cookie.path to cookie.domain?.lowercase()): String {
    // Only add SameSite to this cookie's own Set-Cookie line — setJavalinCookie re-emits
    // every existing line, so without the name guard a later cookie's SameSite would leak
    // onto earlier cookies that didn't specify one.
    if (cookie.sameSite == null || !this.startsWith("${cookie.name}=") || this.cookieScope() != scope || this.contains(SAME_SITE)) return this
    return "$this; ${cookie.sameSite}"
}

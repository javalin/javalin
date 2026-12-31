/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin.http.servlet

import io.javalin.compression.CompressedOutputStream
import io.javalin.compression.CompressionStrategy
import io.javalin.config.AppDataManager
import io.javalin.config.JavalinState
import io.javalin.config.Key
import io.javalin.config.MultipartConfig
import io.javalin.http.ContentType
import io.javalin.http.Context
import io.javalin.http.HandlerType
import io.javalin.http.Header
import io.javalin.http.HttpStatus
import io.javalin.json.JsonMapper
import io.javalin.plugin.ContextPlugin
import io.javalin.plugin.PluginManager
import io.javalin.router.Endpoint
import io.javalin.router.Endpoints
import io.javalin.router.ParsedEndpoint
import io.javalin.security.BasicAuthCredentials
import io.javalin.security.RouteRole
import io.javalin.util.javalinLazy
import jakarta.servlet.ServletOutputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.FilterOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier
import java.util.stream.Stream
import kotlin.LazyThreadSafetyMode.PUBLICATION
import kotlin.LazyThreadSafetyMode.SYNCHRONIZED

data class JavalinServletContextConfig(
    val appDataManager: AppDataManager,
    val pluginManager: PluginManager,
    val compressionStrategy: CompressionStrategy,
    val requestLoggerEnabled: Boolean,
    val defaultContentType: String,
    val jsonMapper: JsonMapper,
    val strictContentTypes: Boolean,
    val multipartConfig: MultipartConfig
) {
    companion object {
        fun of(cfg: JavalinState): JavalinServletContextConfig =
            JavalinServletContextConfig(
                appDataManager = cfg.appDataManager,
                pluginManager = cfg.pluginManager,
                compressionStrategy = cfg.http.compressionStrategy,
                requestLoggerEnabled = cfg.httpRequestLoggers.isNotEmpty(),
                defaultContentType = cfg.http.defaultContentType,
                jsonMapper = cfg.jsonMapper.value,
                strictContentTypes = cfg.http.strictContentTypes,
                multipartConfig = cfg.jetty.multipartConfig,
            )
    }
}

open class JavalinServletContext(
    private val cfg: JavalinServletContextConfig,
    val tasks: Deque<Task> = ArrayDeque(8),
    var exceptionOccurred: Boolean = false,
    val responseWritten: AtomicBoolean = AtomicBoolean(false),
    private var req: HttpServletRequest,
    private val res: HttpServletResponse,
    private val startTimeNanos: Long? = if (cfg.requestLoggerEnabled) System.nanoTime() else null,
    private var routeRoles: Set<RouteRole> = emptySet(),
    internal var userFutureSupplier: Supplier<out CompletableFuture<*>>? = null,
    private var resultStream: InputStream? = null,
    private var minSizeForCompression: Int = cfg.compressionStrategy.defaultMinSizeForCompression,
) : Context {

    private val endpoints: Endpoints = Endpoints()

    // State: 0 = UNSET, 1 = TRUE, -1 = FALSE
    private var cachedWillMatchState: Int = 0

    @JvmSynthetic
    internal inline fun cachedWillMatch(lookup: () -> Boolean): Boolean {
        if (cachedWillMatchState == 0) {
            cachedWillMatchState = if (lookup()) 1 else -1
        }
        return cachedWillMatchState == 1
    }

    private var cachedHttpHandlerValue: Any? = UNSET

    @JvmSynthetic
    @Suppress("UNCHECKED_CAST")
    internal inline fun cachedHttpHandler(lookup: () -> ParsedEndpoint?): ParsedEndpoint? {
        if (cachedHttpHandlerValue === UNSET) {
            cachedHttpHandlerValue = lookup()
        }
        return cachedHttpHandlerValue as ParsedEndpoint?
    }

    @PublishedApi
    internal companion object {
        @PublishedApi
        internal val UNSET = Any()
    }

    init {
        contentType(cfg.defaultContentType)
    }

    fun executionTimeMs(): Float = if (startTimeNanos == null) -1f else (System.nanoTime() - startTimeNanos) / 1000000f

    fun update(endpoint: Endpoint, pathParams: Map<String, String> = emptyMap()) = also {
        endpoints.add(endpoint, pathParams)
    }

    override fun req(): HttpServletRequest = req
    override fun res(): HttpServletResponse = res

    override fun <T> appData(key: Key<T>): T = cfg.appDataManager.get(key)

    override fun <T> with(clazz: Class<out ContextPlugin<*, T>>) = cfg.pluginManager.getContextPlugin(clazz).createExtension(this)

    override fun jsonMapper(): JsonMapper = cfg.jsonMapper

    override fun multipartConfig(): MultipartConfig = cfg.multipartConfig

    private val characterEncoding by javalinLazy { super.characterEncoding() ?: "UTF-8" }
    override fun characterEncoding(): String = characterEncoding

    private val cookieStore by javalinLazy(PUBLICATION) { super.cookieStore() }
    override fun cookieStore() = cookieStore

    private val method by javalinLazy { super.method() }
    override fun method(): HandlerType = method

    override fun endpoints(): Endpoints = endpoints

    override fun endpoint(): Endpoint = endpoints.current()

    /** has to be cached, because we can read input stream only once */
    private val body by javalinLazy(SYNCHRONIZED) { super.bodyAsBytes() }
    override fun bodyAsBytes(): ByteArray = body

    /** using an additional map lazily so no new objects are created whenever ctx.formParam*() is called */
    private val formParams by javalinLazy { super.formParamMap() }
    override fun formParamMap(): Map<String, List<String>> = formParams

    override fun strictContentTypes(): Boolean {
        return cfg.strictContentTypes
    }

    override fun pathParamMap(): Map<String, String> =
        Collections.unmodifiableMap(endpoints.lastPathParams)

    override fun pathParam(key: String): String =
        pathParamOrThrow(endpoints.lastPathParams, key, endpoints.lastMatchedEndpoint?.path ?: "")

    /** using an additional map lazily so no new objects are created whenever ctx.formParam*() is called */
    private val queryParams by javalinLazy { super.queryParamMap() }
    override fun queryParamMap(): Map<String, List<String>> = queryParams

    internal val outputStreamWrapper = javalinLazy(SYNCHRONIZED) {
        CompressedOutputStream(minSizeForCompression, cfg.compressionStrategy, this)
    }

    override fun outputStream(): ServletOutputStream = outputStreamWrapper.value

    override fun minSizeForCompression(minSizeForCompression: Int) = also {
        this.minSizeForCompression = minSizeForCompression
    }

    override fun redirect(location: String, status: HttpStatus) {
        header(Header.LOCATION, location).status(status).result("Redirected")
        val method = endpoints.list().lastOrNull()?.method
        if (method == HandlerType.BEFORE || method == HandlerType.BEFORE_MATCHED || method == HandlerType.WEBSOCKET_BEFORE_UPGRADE) {
            tasks.removeIf { it.skipOnExceptionAndRedirect }
        }
    }

    override fun result(resultStream: InputStream): Context = apply {
        try { this.resultStream?.close() } catch (_: Exception) {} // avoid memory leaks for multiple result() calls
        this.resultStream = resultStream
    }

    override fun resultInputStream(): InputStream? = resultStream

    override fun future(future: Supplier<out CompletableFuture<*>>) {
        if (userFutureSupplier != null) throw IllegalStateException("Cannot override future from the same handler")
        userFutureSupplier = future
    }

    override fun skipRemainingHandlers(): Context = also {
        tasks.clear()
    }

    override fun routeRoles() = routeRoles
    internal fun setRouteRoles(routeRoles: Set<RouteRole>) {
        this.routeRoles = routeRoles
    }

    override fun writeJsonStream(stream: Stream<*>) {
        minSizeForCompression = 0
        // JSON libraries flush after every element, which is slow and hurts compression
        val unflushedStream = object : FilterOutputStream(this.contentType(ContentType.APPLICATION_JSON).outputStream()) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) = out.write(bytes, offset, length)
            override fun flush() {}
        }
        cfg.jsonMapper.writeToOutputStream(stream, unflushedStream)
    }
}

// this header is semicolon separated, like: "text/html; charset=UTF-8"
fun getRequestCharset(ctx: Context) = ctx.req().getHeader(Header.CONTENT_TYPE)?.let { value ->
    value.split(";").find { it.trim().startsWith("charset", ignoreCase = true) }
        ?.split("=")?.getOrNull(1)?.trim()?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() }
}

fun splitKeyValueStringAndGroupByKey(string: String, charset: String): Map<String, List<String>> =
    if (string.isEmpty()) mapOf() else string.split("&")
        .map { it.split("=", limit = 2).let { it.get(0) to it.getOrElse(1) { "" } } } // map missing values to empty strings
        .groupBy({ it.first.urlDecode(charset) }, { it.second.urlDecode(charset) })
        .mapNotNull { (k, v) -> k?.let { it to v.filterNotNull() } }.toMap()

private fun String.urlDecode(charset: String): String? =
    try { URLDecoder.decode(this, charset) } catch (_: Exception) { null }

fun pathParamOrThrow(pathParams: Map<String, String?>, key: String, url: String) =
    pathParams[key.removePrefix("{").removeSuffix("}")] ?: throw IllegalArgumentException("'$key' is not a valid path-param for '$url'.")

fun urlDecode(s: String) =
    if (!s.any { it == '+' || it == '%' }) s // Fast path: single-pass check, zero allocations
    else URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") // Slow path: protect literal '+' without corrupting double-encoded '%'

/**
 * @throws IllegalStateException if specified string is not valid Basic auth header
 */
fun getBasicAuthCredentials(authorizationHeader: String?): BasicAuthCredentials? =
    authorizationHeader
        ?.takeIf { authorizationHeader.startsWith("Basic ", ignoreCase = true) } // RFC 9110 §11.1: auth-scheme is case-insensitive
        ?.substring("Basic ".length)
        ?.let { Base64.getDecoder().decode(it).decodeToString() }
        ?.split(':', limit = 2)
        ?.let { (username, password) -> BasicAuthCredentials(username, password) }

fun acceptsHtml(ctx: Context) =
    ctx.header(Header.ACCEPT)?.contains(ContentType.HTML) == true

fun Context.isLocalhost() = try {
    URI.create(this.url()).toURL().host.let { it == "localhost" || it == "127.0.0.1" } &&
        this.ip().removeSurrounding("[", "]").let { it.startsWith("127.") || it.startsWith("::ffff:127.") || it == "::1" || it == "0:0:0:0:0:0:0:1" }
} catch (_: Exception) {
    false
}

const val SESSION_CACHE_KEY_PREFIX = "javalin-session-attribute-cache-"

fun cacheAndSetSessionAttribute(key: String, value: Any?, req: HttpServletRequest) {
    req.setAttribute("$SESSION_CACHE_KEY_PREFIX$key", value)
    if (value == null) req.getSession(false)?.removeAttribute(key) else req.session.setAttribute(key, value)
}

fun <T> getCachedRequestAttributeOrSessionAttribute(key: String, req: HttpServletRequest): T? {
    val cachedAttribute = req.getAttribute("$SESSION_CACHE_KEY_PREFIX$key")
    if (cachedAttribute == null) {
        req.setAttribute("$SESSION_CACHE_KEY_PREFIX$key", req.getSession(false)?.getAttribute(key))
    }
    @Suppress("UNCHECKED_CAST")
    return req.getAttribute("$SESSION_CACHE_KEY_PREFIX$key") as T?
}

fun <T> cachedSessionAttributeOrCompute(callback: (Context) -> T, key: String, ctx: Context): T? {
    if (getCachedRequestAttributeOrSessionAttribute<T?>(key, ctx.req()) == null) {
        cacheAndSetSessionAttribute(key, callback(ctx), ctx.req()) // set new value from callback
    }
    return getCachedRequestAttributeOrSessionAttribute(key, ctx.req()) // existing or computed (or null)
}

fun <T> attributeOrCompute(callback: (Context) -> T, key: String, ctx: Context): T? {
    if (ctx.attribute<T>(key) == null) {
        ctx.attribute(key, callback(ctx))
    }
    return ctx.attribute(key)
}

fun readAndResetStreamIfPossible(stream: InputStream?, charset: Charset) = try {
    stream?.apply { reset() }?.readBytes()?.toString(charset).also { stream?.reset() }
} catch (_: Exception) {
    "resultString unavailable (resultStream couldn't be reset)"
}

/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin.http

import io.javalin.config.ContextResolverConfig.Companion.ContextResolverKey
import io.javalin.config.Key
import io.javalin.http.ContentType.APPLICATION_JSON
import io.javalin.http.ContentType.APPLICATION_PROBLEM_JSON
import io.javalin.http.servlet.MaxRequestSize
import io.javalin.http.servlet.attributeOrCompute
import io.javalin.http.servlet.cacheAndSetSessionAttribute
import io.javalin.http.servlet.cachedSessionAttributeOrCompute
import io.javalin.http.servlet.getBasicAuthCredentials
import io.javalin.http.servlet.getCachedRequestAttributeOrSessionAttribute
import io.javalin.http.servlet.getRequestCharset
import io.javalin.http.servlet.readAndResetStreamIfPossible
import io.javalin.http.servlet.splitKeyValueStringAndGroupByKey
import io.javalin.http.util.AsyncExecutor.Companion.AsyncExecutorKey
import io.javalin.http.util.AsyncTaskConfig
import io.javalin.http.util.CookieStore
import io.javalin.http.util.MultipartUtil
import io.javalin.http.util.SeekableWriter
import io.javalin.json.JsonMapper
import io.javalin.json.readRequestBody
import io.javalin.plugin.ContextPlugin
import io.javalin.rendering.FileRenderer.Companion.FileRendererKey
import io.javalin.router.Endpoint
import io.javalin.router.Endpoints
import io.javalin.security.BasicAuthCredentials
import io.javalin.security.RouteRole
import io.javalin.util.function.ThrowingRunnable
import io.javalin.validation.BodyValidator
import io.javalin.validation.Validation.Companion.ValidationKey
import io.javalin.validation.Validator
import jakarta.servlet.ServletOutputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.InputStream
import java.lang.reflect.Type
import java.nio.charset.Charset
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.function.Consumer
import java.util.function.Supplier
import java.util.stream.Stream
import kotlin.reflect.KClass
import kotlin.reflect.javaType
import kotlin.reflect.typeOf

/**
 * Provides access to functions for handling the request and response
 *
 * @see <a href="https://javalin.io/documentation#context">Context in docs</a>
 */
// don't suppress warnings, since annotated classes are ignored by dokka (yeah...)
interface Context {

    /** Servlet request */
    fun req(): HttpServletRequest

    /** Servlet response */
    fun res(): HttpServletResponse

    /** Gets all endpoints visited during this request (in order) */
    fun endpoints(): Endpoints

    /** Gets the matched Endpoint */
    fun endpoint(): Endpoint

    ///////////////////////////////////////////////////////////////
    // Config-ish methods
    ///////////////////////////////////////////////////////////////

    /** Get app data by key */
    fun <T> appData(key: Key<T>): T

    /** Get configured [JsonMapper] */
    fun jsonMapper(): JsonMapper

    ///////////////////////////////////////////////////////////////
    // Plugin-related methods
    ///////////////////////////////////////////////////////////////

    /** Fetch the context extension for a plugin */
    fun <T> with(clazz: Class<out ContextPlugin<*, T>>): T
    fun <T> with(clazz: KClass<out ContextPlugin<*, T>>): T = with(clazz.java)

    ///////////////////////////////////////////////////////////////
    // Request-ish methods
    ///////////////////////////////////////////////////////////////

    /** Gets the request content length. */
    fun contentLength(): Int = req().contentLength

    /** Gets the request content type, or null. */
    fun contentType(): String? = req().contentType

    /** Gets the request method. Unrecognized methods resolve to a non-matching [HandlerType] (404) rather than throwing. */
    fun method(): HandlerType = HandlerType.findOrDefault(header(Header.X_HTTP_METHOD_OVERRIDE) ?: req().method)

    /** Gets the request path. */
    fun path(): String = req().requestURI

    /** Gets the request port. */
    fun port(): Int = req().serverPort

    /** Gets the request protocol. */
    fun protocol(): String = req().protocol

    /** Gets the request context path. */
    fun contextPath(): String = req().contextPath

    /** Gets the request user agent, or null. */
    fun userAgent(): String? = req().getHeader(Header.USER_AGENT)

    /** Try to obtain request encoding from [Header.CONTENT_TYPE] header */
    fun characterEncoding(): String? = getRequestCharset(this)

    /** Gets the request url. */
    fun url(): String = appData(ContextResolverKey).url.invoke(this)

    /** Gets the full request url, including query string (if present) */
    fun fullUrl(): String = appData(ContextResolverKey).fullUrl.invoke(this)

    /** Gets the request scheme. */
    fun scheme(): String = appData(ContextResolverKey).scheme.invoke(this)

    /** Gets the request host, or null. */
    fun host(): String? = appData(ContextResolverKey).host.invoke(this)

    /** Gets the request ip. */
    fun ip(): String = appData(ContextResolverKey).ip.invoke(this)

    /** Gets the request body as a [String]. */
    fun body(): String = bodyAsBytes().toString(Charset.forName(characterEncoding() ?: "UTF-8"))

    /**
     * Gets the request body as a [ByteArray].
     * Calling this method returns the body as a [ByteArray]. If [io.javalin.config.HttpConfig.maxRequestSize]
     * is set and body is bigger than its value, a [io.javalin.http.HttpResponseException] is throw,
     * with status 413 CONTENT_TOO_LARGE.
     */
    fun bodyAsBytes(): ByteArray {
        val maxRequestSize = appData(MaxRequestSize.MaxRequestSizeKey)
        return MaxRequestSize.readBytesWithLimit(req().inputStream, maxRequestSize)
    }

    /** Maps a JSON body to a Java/Kotlin class using the registered [io.javalin.json.JsonMapper] */
    fun <T> bodyAsClass(type: Type): T =  when {
        isJson() || !strictContentTypes() -> jsonMapper().readRequestBody { it.fromJsonString(body(), type) }
        else -> throw BadRequestResponse("Content-Type is not application/json")
    }

    /** Maps a JSON body to a Java/Kotlin class using the registered [io.javalin.json.JsonMapper] */
    fun <T> bodyAsClass(clazz: Class<T>): T = bodyAsClass(type = clazz as Type)

    /** Maps a JSON body to a Java/Kotlin class using the registered [io.javalin.json.JsonMapper] */
    fun <T> bodyStreamAsClass(type: Type): T = when {
        isJson() || !strictContentTypes() -> jsonMapper().readRequestBody { it.fromJsonStream(req().inputStream, type) }
        else -> throw BadRequestResponse("Content-Type is not application/json")
    }

    /** Gets the underlying [InputStream] for the request body */
    fun bodyInputStream(): InputStream = req().inputStream

    /** Creates a typed [BodyValidator] for the body() value */
    fun <T> bodyValidator(clazz: Class<T>): BodyValidator<T?> = BodyValidator(body(), clazz) { bodyAsClass(clazz) }

    /** Gets a form param if it exists, else null */
    fun formParam(key: String): String? = formParams(key).firstOrNull()

    /** Creates a typed [Validator] for the formParam() value */
    fun <T> formParamAsClass(key: String, clazz: Class<T>) = appData(ValidationKey).validator(key, clazz, formParam(key))

    /** Gets a list of form params for the specified key, or empty list. */
    fun formParams(key: String): List<String> = formParamMap()[key] ?: emptyList()

    /** Gets a list of form params for the specified key, or empty list. */
    fun <T : Any> formParamsAsClass(key: String, clazz: Class<T>): Validator<List<T>?> {
        val params = (formParamMap()[key] ?: emptyList()).map {
            appData(ValidationKey).validator(key, clazz, it).required().get()
        }

        return appData(ValidationKey).validator(key, params)
    }

    /** Gets a map with all the form param keys and values. */
    fun formParamMap(): Map<String, List<String>> = when {
        isMultipartFormData() -> MultipartUtil.fieldMap(req(), multipartConfig())
        isFormUrlencoded() || !strictContentTypes() -> splitKeyValueStringAndGroupByKey(body(), characterEncoding() ?: "UTF-8")
        else -> mapOf()
    }

    /** Gets the multipart configuration for this context */
    fun multipartConfig(): io.javalin.config.MultipartConfig

    fun strictContentTypes(): Boolean

    /**
     * Gets a path param by name (ex: pathParam("param").
     *
     * Ex: If the handler path is /users/{user-id},
     * and a browser GETs /users/123,
     * pathParam("user-id") will return "123"
     */
    fun pathParam(key: String): String

    /** Creates a typed [Validator] for the pathParam() value */
    fun <T> pathParamAsClass(key: String, clazz: Class<T>) = appData(ValidationKey).validator(key, clazz, pathParam(key))

    /** Gets a map of all the [pathParamAsClass] keys and values. */
    fun pathParamMap(): Map<String, String>

    /** Gets a query param if it exists, else null */
    fun queryParam(key: String): String? = queryParams(key).firstOrNull()

    /** Creates a typed [Validator] for the queryParam() value */
    fun <T> queryParamAsClass(key: String, clazz: Class<T>) = appData(ValidationKey).validator(key, clazz, queryParam(key))

    /** Gets a list of query params for the specified key, or empty list. */
    fun queryParams(key: String): List<String> = queryParamMap()[key] ?: emptyList()

    /** Gets a list of query params for the specified key, or empty list. */
    fun <T : Any> queryParamsAsClass(key: String, clazz: Class<T>): Validator<List<T>?> {
        val params = (queryParamMap()[key] ?: emptyList()).map {
            appData(ValidationKey).validator(key, clazz, it).required().get()
        }

        return appData(ValidationKey).validator(key, params)
    }

    /** Gets a map with all the query param keys and values. */
    fun queryParamMap(): Map<String, List<String>> = splitKeyValueStringAndGroupByKey(queryString() ?: "", characterEncoding() ?: "UTF-8")

    /** Gets the request query string, or null. */
    fun queryString(): String? = req().queryString

    /** Sets an attribute for the user session. */
    fun sessionAttribute(key: String, value: Any?) {
        if (value == null) req().getSession(false)?.removeAttribute(key) else req().session.setAttribute(key, value)
    }

    /** Gets specified attribute from the user session, or null. */
    @Suppress("UNCHECKED_CAST")
    fun <T> sessionAttribute(key: String): T? = req().getSession(false)?.getAttribute(key) as? T

    /** Get session attribute, and set value to null */
    fun <T> consumeSessionAttribute(key: String): T? = sessionAttribute<T?>(key).also { this.sessionAttribute(key, null) }

    /** Sets an attribute for the user session, and caches it on the request */
    fun cachedSessionAttribute(key: String, value: Any?) = cacheAndSetSessionAttribute(key, value, req())

    /** Gets specified attribute from the request attribute cache, or the user session, or null. */
    fun <T> cachedSessionAttribute(key: String): T? = getCachedRequestAttributeOrSessionAttribute(key, req())

    /** Gets specified attribute from the request attribute cache, or the user session, or computes the value from callback. */
    fun <T> cachedSessionAttributeOrCompute(key: String, callback: (Context) -> T): T? = cachedSessionAttributeOrCompute(callback, key, this)

    /** Gets a map of all the attributes in the user session. */
    fun sessionAttributeMap(): Map<String, Any?> =
        req().getSession(false)?.attributeNames?.asSequence()?.associateWith { sessionAttribute(it) } ?: emptyMap()

    /** Sets an attribute on the request(). Attributes are available to other handlers in the request lifecycle */
    fun attribute(key: String, value: Any?) = req().setAttribute(key, value)

    /** Gets the specified attribute from the request(). */
    @Suppress("UNCHECKED_CAST")
    fun <T> attribute(key: String): T? = req().getAttribute(key) as? T

    /** Gets specified [attribute], or computes the value from callback (and sets the attribute) */
    fun <T> attributeOrCompute(key: String, callback: (Context) -> T): T? = attributeOrCompute(callback, key, this)

    /** Gets a map with all the attribute keys and values on the request(). */
    fun attributeMap(): Map<String, Any?> = req().attributeNames.asSequence().associateWith { attribute(it) as Any? }

    /** Gets cookie store used by this request */
    fun cookieStore(): CookieStore = CookieStore(this)

    /** Gets a request cookie by name, or null. */
    fun cookie(name: String): String? = req().cookies?.find { it.name == name }?.value

    /** Gets a map with all the cookie keys and values on the request(). */
    fun cookieMap(): Map<String, String> = req().cookies?.associate { it.name to it.value } ?: emptyMap()

    /** Gets a request header by name, or null. */
    fun header(header: String): String? = req().getHeader(header)

    /** Creates a typed [Validator] for the header() value */
    fun <T> headerAsClass(header: String, clazz: Class<T>) = appData(ValidationKey).validator(header, clazz, header(header))

    /** Gets a map with all the header keys and values on the request(). */
    fun headerMap(): Map<String, String> = req().headerNames.asSequence().associateWith { header(it)!! }

    /**
     * Gets basic-auth credentials from the request, or throws.
     *
     * Returns a wrapper object [BasicAuthCredentials] which contains the
     * Base64 decoded username and password from the Authorization header,
     * or null if basic-auth is not properly configured
     */
    fun basicAuthCredentials(): BasicAuthCredentials? = getBasicAuthCredentials(header(Header.AUTHORIZATION))

    /** Returns true if request is multipart. */
    fun isMultipart(): Boolean = header(Header.CONTENT_TYPE)?.startsWith("multipart/", ignoreCase = true) == true

    /** Returns true if request is multipart/form-data. */
    fun isMultipartFormData(): Boolean = header(Header.CONTENT_TYPE)?.startsWith("multipart/form-data", ignoreCase = true) == true

    /** Returns true if request is application/x-www-form-urlencoded. */
    fun isFormUrlencoded(): Boolean = header(Header.CONTENT_TYPE)?.startsWith("application/x-www-form-urlencoded", ignoreCase = true) == true

    /** Returns true if request is application/json. */
    fun isJson(): Boolean = header(Header.CONTENT_TYPE)?.startsWith("application/json", ignoreCase = true) == true

    /** Gets first [UploadedFile] for the specified name, or null. */
    fun uploadedFile(fileName: String): UploadedFile? = uploadedFiles(fileName).firstOrNull()

    /** Gets a list of [UploadedFile]s for the specified name, or empty list. */
    fun uploadedFiles(fileName: String): List<UploadedFile> = when {
        isMultipartFormData() -> MultipartUtil.uploadedFiles(req(), fileName, multipartConfig())
        else -> listOf()
    }

    /** Gets a list of [UploadedFile]s, or empty list. */
    fun uploadedFiles(): List<UploadedFile> = when {
        isMultipartFormData() -> MultipartUtil.uploadedFiles(req(), multipartConfig())
        else -> listOf()
    }

    /**
     * Gets a map of all uploaded files as a map where the key is the name of the parameter the file was uploaded as and
     * the value is the list of files uploaded under that parameter.
     *
     * If called on a non-multipart request this returns an empty map
     */
    fun uploadedFileMap(): Map<String, List<UploadedFile>> = when {
        isMultipartFormData() -> MultipartUtil.uploadedFileMap(req(), multipartConfig())
        else -> emptyMap()
    }

    ///////////////////////////////////////////////////////////////
    // Response-ish methods
    ///////////////////////////////////////////////////////////////

    /** Gets the current response [Charset]. */
    fun responseCharset(): Charset = try { Charset.forName(res().characterEncoding) } catch (_: Exception) { Charset.defaultCharset() }

    /**
     * Gets the output stream you can write to.
     * This stream by default uses compression specified in the Javalin configuration.
     * If you're looking for the servlet's raw, uncompressed output stream, use `ctx.res().outputStream`.
     * Flushing the stream commits the response, so the status and headers can't be changed after that.
     * @see [HttpServletResponse.getOutputStream]
     */
    fun outputStream(): ServletOutputStream

    /**
     * The output stream returned by outputStream() will use compression (as specified in Javalin configuration), but
     * compression will happen only if the first write to the output stream is larger than `minSizeForCompression`.
     * Calling this function with a value of zero will cause compression to always be used.
     * The default value is set to the value of [io.javalin.compression.CompressionStrategy.defaultMinSizeForCompression].
     * This function must be called before calling [outputStream] for the first time.
     */
    fun minSizeForCompression(minSizeForCompression: Int): Context

    /**
     * Disables compression for the response output stream.
     * Equivalent to calling [minSizeForCompression] with [Integer.MAX_VALUE].
     */
    fun disableCompression(): Context = minSizeForCompression(Int.MAX_VALUE)

    /**
     * Writes the specified inputStream as a seekable stream.
     * You can change this default in [io.javalin.config.JavalinState].
     *
     * @return the [CompletableFuture] used to write the seekable stream
     */
    fun writeSeekableStream(inputStream: InputStream, contentType: String, totalBytes: Long) = SeekableWriter.write(this, inputStream, contentType, totalBytes)

    /**
     * Writes input stream to [writeSeekableStream] with currently available data ([InputStream.available])
     * @see writeSeekableStream]
     */
    fun writeSeekableStream(inputStream: InputStream, contentType: String) = writeSeekableStream(inputStream, contentType, inputStream.available().toLong())

    /**
     * Sets context result to the specified [String].
     * Will overwrite the current result if there is one.
     */
    fun result(resultString: String): Context = result(resultString.byteInputStream(responseCharset()))

    /**
     * Sets context result to the specified array of bytes.
     * Will overwrite the current result if there is one.
     */
    fun result(resultBytes: ByteArray): Context = result(resultBytes.inputStream())

    /**
     * Sets context result to the specified [InputStream].
     * Will overwrite the current result if there is one.
     */
    fun result(resultStream: InputStream): Context

    /** Gets the current [io.javalin.http.servlet.JavalinServletContext.resultInputStream] as a [String] (if set), and reset the underlying stream */
    fun result(): String? = readAndResetStreamIfPossible(resultInputStream(), responseCharset())

    /** Gets the underlying [InputStream] for the result ([io.javalin.http.servlet.JavalinServletContext.resultInputStream]) */
    fun resultInputStream(): InputStream?

    /**
     * Utility function that allows to run async task on top of the [Context.future] method.
     * It means you should treat provided task as a result of this handler, and you can't use any other result function simultaneously.
     *
     * @param config Configuration of the async task with properties like executor, timeout, etc.
     * @param task The task that will be executed asynchronously.
     *
     * @return As a result, function returns a new future that you can listen to.
     * The limitation is that you can't modify context after such event,
     * because it'll most likely be executed when the connection is already closed,
     * so it's just not thread-safe.
     */
    fun async(config: Consumer<AsyncTaskConfig>, task: ThrowingRunnable<Exception>) =
        appData(AsyncExecutorKey).submitAsyncTask(this, AsyncTaskConfig().also { config.accept(it) }, task)

    /* @see [async] */
    fun async(task: ThrowingRunnable<Exception>) = async(config = {}, task = task)

    /**
     * The main entrypoint for all async related functionalities exposed by [Context].
     *
     * @param future Future represents any delayed in time result.
     *  Upon this value Javalin will schedule further execution of this request().
     *  When servlet will detect that the given future is completed, request will be executed synchronously,
     *  otherwise request will be executed asynchronously by a thread which will complete the future.
     * @throws IllegalStateException if result was already set
     */
    fun future(future: Supplier<out CompletableFuture<*>>)

    /** Sets response content type to specified [String] value. */
    fun contentType(contentType: String): Context = also { res().contentType = contentType }

    /** Sets response content type to specified [ContentType] value. */
    fun contentType(contentType: ContentType): Context = contentType(contentType.mimeType)

    /** Sets response header by name and value. */
    fun header(name: String, value: String): Context = also { res().setHeader(name, value) }

    /** Adds a response header with the given name and value. Unlike [header] which overwrites, this adds an additional value. */
    fun addHeader(name: String, value: String): Context = also { res().addHeader(name, value) }

    /** Remove header by name. */
    fun removeHeader(name: String): Context = also { res().setHeader(name, null) }

    /** Redirects to location with given status. Skips HTTP handler if called in before/beforeMatched handler */
    fun redirect(location: String, status: HttpStatus)

    /** Redirects to location with status [HttpStatus.FOUND]. Skips HTTP handler if called in before/beforeMatched handler */
    fun redirect(location: String) = redirect(location, HttpStatus.FOUND)

    /** Sets the response status. */
    fun status(status: HttpStatus): Context = also { res().status = status.code }

    /** Sets the response status. */
    fun status(status: Int): Context = also { res().status = status }

    /** Gets the response status. For non-standard codes, [HttpStatus.UNKNOWN] is returned, the specific code can be obtained using [statusCode]  */
    fun status(): HttpStatus = HttpStatus.forStatus(res().status)

    /** Gets the response status code */
    fun statusCode(): Int = res().status

    /** Sets a cookie with name, value, and max-age = -1. */
    fun cookie(name: String, value: String): Context = cookie(name, value, -1)

    /** Sets a cookie with name, value and max-age property*/
    fun cookie(name: String, value: String, maxAge: Int): Context = cookie(Cookie(name = name, value = value, maxAge = maxAge))

    /** Sets a Cookie. */
    fun cookie(cookie: Cookie): Context = also { res().setJavalinCookie(cookie) }

    /** Removes cookie specified by name and path (optional). */
    fun removeCookie(name: String, path: String?): Context = also { res().removeCookie(name, path) }

    /** Removes cookie specified by name */
    fun removeCookie(name: String): Context = removeCookie(name, "/")

    /**
     * Serializes object to a JSON-string using the registered [io.javalin.json.JsonMapper] and sets it as the context result.
     * Also sets content type to application/json.
     */
    fun json(obj: Any, type: Type): Context = contentType(APPLICATION_JSON).result(jsonMapper().toJsonString(obj, type))

    /** @see [json] */
    fun json(obj: Any): Context = json(obj, obj::class.java)

    /**
     * Serializes a [ProblemResponse] using the configured [JsonMapper], sets the
     * `application/problem+json` content type, and applies its status when present.
     */
    fun problem(problem: ProblemResponse): Context {
        problem.status?.let { status(it) }
        return json(problem.toJsonObject()).contentType(APPLICATION_PROBLEM_JSON)
    }

    /**
     * Serializes object to a JSON-stream using the registered [io.javalin.json.JsonMapper] and sets it as the context result.
     * Also sets content type to application/json.
     */
    fun jsonStream(obj: Any, type: Type): Context = contentType(APPLICATION_JSON).result(jsonMapper().toJsonStream(obj, type))

    /** @see [jsonStream] */
    fun jsonStream(obj: Any): Context = jsonStream(obj, obj::class.java)

    /**
     * Consumes the specified stream with the configured JsonMapper, which transforms the stream's
     * content to JSON, writing the results directly to the response's `outputStream` as the stream
     * is consumed. This function call is synchronous, and may be wrapped in `ctx.async { }` if needed.
     * The response will always be compressed regardless of size, given that compression is enabled in
     * the Javalin configuration.
     */
    fun writeJsonStream(stream: Stream<*>)

    /** Sets context result to specified html string and sets content-type to text/html. */
    fun html(html: String): Context = contentType(ContentType.TEXT_HTML).result(html)

    /**
     * Renders a file with specified values and sets it as the context result.
     * Also sets content-type to text/html.
     * Determines the correct rendering-function based on the file extension.
     */
    fun render(filePath: String, model: Map<String, Any?>): Context = html(appData(FileRendererKey).render(filePath, model, this))

    /** @see render() */
    fun render(filePath: String): Context = render(filePath, mutableMapOf())

    ///////////////////////////////////////////////////////////////
    // Other methods
    ///////////////////////////////////////////////////////////////

    fun skipRemainingHandlers(): Context

    fun routeRoles(): Set<RouteRole>

}

/** Reified version of [Context.json] (Kotlin only) */
@OptIn(ExperimentalStdlibApi::class)
inline fun <reified T : Any> Context.jsonAsType(obj: T): Context = json(obj, typeOf<T>().javaType)

/** Reified version of [Context.bodyAsClass] (Kotlin only) */
@OptIn(ExperimentalStdlibApi::class)
inline fun <reified T : Any> Context.bodyAsClass(): T = bodyAsClass(typeOf<T>().javaType)

/** Reified version of [Context.bodyStreamAsClass] (Kotlin only) */
@OptIn(ExperimentalStdlibApi::class)
inline fun <reified T : Any> Context.bodyStreamAsClass(): T = bodyStreamAsClass(typeOf<T>().javaType)

/** Reified version of [Context.bodyValidator] (Kotlin only) */
inline fun <reified T : Any> Context.bodyValidator(): BodyValidator<T?> = bodyValidator(T::class.java)

/** Reified version of [Context.pathParamAsClass] (Kotlin only) */
inline fun <reified T : Any> Context.pathParamAsClass(key: String): Validator<T?> = pathParamAsClass(key, T::class.java)

/** Reified version of [Context.headerAsClass] (Kotlin only) */
inline fun <reified T : Any> Context.headerAsClass(header: String): Validator<T?> = headerAsClass(header, T::class.java)

/** Reified version of [Context.queryParamAsClass] (Kotlin only) */
inline fun <reified T : Any> Context.queryParamAsClass(key: String): Validator<T?> = queryParamAsClass(key, T::class.java)

/** Reified version of [Context.queryParamsAsClass] (Kotlin only) */
inline fun <reified T : Any> Context.queryParamsAsClass(key: String): Validator<List<T>?> = queryParamsAsClass(key, T::class.java)

/** Reified version of [Context.formParamAsClass] (Kotlin only) */
inline fun <reified T : Any> Context.formParamAsClass(key: String): Validator<T?> = formParamAsClass(key, T::class.java)

/** Reified version of [Context.formParamsAsClass] (Kotlin only) */
inline fun <reified T : Any> Context.formParamsAsClass(key: String): Validator<List<T>?> = formParamsAsClass(key, T::class.java)

package io.javalin.http.staticfiles

import io.javalin.compression.CompressionStrategy
import io.javalin.compression.Compressor
import io.javalin.http.Context
import io.javalin.http.Header
import io.javalin.http.servlet.urlDecode
import io.javalin.router.exception.isClientAbortException
import io.javalin.security.RouteRole
import io.javalin.util.JavalinLogger
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

class JavalinStaticResourceHandler : ResourceHandler {

    private val pendingConfigs = mutableListOf<StaticFileConfig>()
    private val handlers = mutableListOf<StaticFileHandler>()
    private val precompressCache = ConcurrentHashMap<String, ByteArray>()
    private var initialized = false
    private lateinit var compressionStrategy: CompressionStrategy

    /** Returns the number of cached precompressed files (for testing) */
    fun getPrecompressCacheSize(): Int = precompressCache.size

    /** Initialize handlers and log them - called during server startup */
    override fun init(compressionStrategy: CompressionStrategy) {
        this.compressionStrategy = compressionStrategy
        pendingConfigs.forEach { addHandler(it) }
        pendingConfigs.clear()
        initialized = true
    }

    override fun addStaticFileConfig(config: StaticFileConfig): Boolean {
        if (initialized) addHandler(config) else pendingConfigs.add(config)
        return true
    }

    private fun addHandler(config: StaticFileConfig) {
        val handler = StaticFileHandler(config)
        JavalinLogger.info("Static file handler added: $config. File system location: '${handler.baseResource}'")
        handlers.add(handler)
    }

    override fun canHandle(ctx: Context): Boolean = findHandler(ctx) != null

    override fun handle(ctx: Context): Boolean {
        val (handler, resourcePath) = findHandler(ctx) ?: return false
        try {
            handler.config.headers.forEach { ctx.header(it.key, it.value) }
            return if (handler.config.precompressMaxSize > 0) {
                handlePrecompressed(resourcePath, ctx, compressionStrategy, handler)
            } else {
                handler.handleResource(resourcePath, ctx)
            }
        } catch (e: Exception) {
            if (isClientAbortException(e)) return false
            throw e
        }
    }

    private fun findHandler(ctx: Context): Pair<StaticFileHandler, String>? {
        val target = ctx.req().requestURI.removePrefix(ctx.req().contextPath)
        if (isAliasedStaticPath(target)) return null
        return handlers.asSequence()
            .filterNot { it.config.skipFileFunction?.invoke(ctx.req()) == true }
            .mapNotNull { handler -> resourcePathInHostedPath(target, handler.config.hostedPath)?.let { decodeResourcePath(it) }?.let { handler to it } }
            .find { (handler, resourcePath) -> handler.getResource(resourcePath) != null }
    }

    override fun resourceRouteRoles(ctx: Context): Set<RouteRole> =
        findHandler(ctx)?.first?.config?.roles ?: emptySet()

    private fun handlePrecompressed(
        resourcePath: String,
        ctx: Context,
        compressionStrategy: CompressionStrategy,
        handler: StaticFileHandler
    ): Boolean {
        val resource = handler.getResource(resourcePath) ?: return false

        // If file is too large for precompression, fall back to regular handling
        if (resource.length() > handler.config.precompressMaxSize) {
            return handler.handleResource(resourcePath, ctx)
        }

        val contentType = handler.resolveContentType(resource, resourcePath)
        val compressor = compressionStrategy.findMatchingCompressor(ctx.header(Header.ACCEPT_ENCODING) ?: "")
            .takeIf { contentType != null && shouldCompress(contentType, compressionStrategy) }

        val cacheKey = "${handler.config.directory}:$resourcePath${compressor?.extension() ?: ""}"
        val resultBytes = precompressCache.computeIfAbsent(cacheKey) {
            ByteArrayOutputStream().also { output ->
                resource.newInputStream().use { input ->
                    (compressor?.compress(output) ?: output).use { input.copyTo(it) }
                }
            }.toByteArray()
        }

        // Disable automatic compression since we're serving cached bytes with explicit Content-Length
        ctx.disableCompression()
        ctx.header(Header.CONTENT_LENGTH, resultBytes.size.toString())
        contentType?.let { ctx.header(Header.CONTENT_TYPE, it) }
        compressor?.let { ctx.header(Header.CONTENT_ENCODING, it.encoding()) }

        if (handler.tryHandleEtag(resource, ctx)) return true
        ctx.result(resultBytes)
        return true
    }

    private fun shouldCompress(mimeType: String, strategy: CompressionStrategy) =
        mimeType in strategy.allowedMimeTypes || strategy.excludedMimeTypes.none { mimeType.contains(it, ignoreCase = true) }
}

// Encoded slashes and backslashes, encoded characters which don't need it in a path (RFC 3986 section 3.3), lower case hex digits
private val NON_CANONICAL_ENCODING = Regex("%(?:2[146-9A-CF]|3[ABD]|40|5C|.?[a-f])")

/**
 * Decodes the [resourcePath] of a request, or returns null if the path is normally encoded differently.
 * Like in [isAliasedStaticPath], such aliases are not served.
 */
private fun decodeResourcePath(resourcePath: String): String? =
    if (NON_CANONICAL_ENCODING.containsMatchIn(resourcePath)) null else runCatching { urlDecode(resourcePath) }.getOrNull()

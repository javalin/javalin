/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin.plugin.bundled

import io.javalin.config.JavalinState
import io.javalin.http.HttpStatus.MOVED_PERMANENTLY
import io.javalin.plugin.Plugin
import io.javalin.plugin.PluginPriority
import io.javalin.router.matcher.PathParser
import io.javalin.router.matcher.PathSegment
import java.util.*

/**
 * This plugin redirects requests with uppercase/mixcase paths to lowercase paths
 * Ex: `/Users/John` -> `/users/John` (if endpoint is `/users/{userId}`)
 * It does not affect the casing of path-params and query-params, only static
 * URL fragments ('Users' becomes 'users' above, but 'John' remains 'John').
 * When using this plugin, you can only add paths with lowercase URL fragments.
 */
open class RedirectToLowercasePathPlugin : Plugin<Void>() {

    override fun onInitialize(state: JavalinState) {
        if (state.router.caseInsensitiveRoutes) {
            throw IllegalStateException("RedirectToLowercasePathPlugin is not compatible with caseInsensitiveRoutes")
        }

        state.events.handlerAdded { handlerMetaInfo ->
            val parser = PathParser(handlerMetaInfo.path, state.router)

            parser.segments.asSequence()
                .filterIsInstance<PathSegment.Normal>()
                .map { it.content }
                .firstOrNull { it != it.lowercase(Locale.ROOT) }
                ?.run { throw IllegalArgumentException("Paths must be lowercase when using RedirectToLowercasePathPlugin") }

            parser.segments.asSequence()
                .filterIsInstance<PathSegment.MultipleSegments>()
                .flatMap { it.innerSegments }
                .filterIsInstance<PathSegment.Normal>()
                .map { it.content }
                .firstOrNull { it != it.lowercase(Locale.ROOT) }
                ?.run { throw IllegalArgumentException("Paths must be lowercase when using RedirectToLowercasePathPlugin") }
        }
    }

    override fun onStart(state: JavalinState) {
        state.routes.before { ctx ->
            val requestUri = ctx.path().removePrefix(ctx.contextPath())
            val router = state.internalRouter

            if (router.findFirstHttpHandlerEntry(ctx.method(), requestUri) != null) {
                return@before // we found a route for this case, no need to redirect
            }

            val lowercaseRoute = router.findFirstHttpHandlerEntry(ctx.method(), requestUri.lowercase(Locale.ROOT))
                ?: return@before // lowercase route not found

            val staticRanges = PathParser(lowercaseRoute.endpoint.path, state.router).staticRanges(requestUri)
                ?: return@before

            val lowercasePath = StringBuilder(requestUri)
            staticRanges.forEach { range ->
                lowercasePath.replace(range.first, range.last + 1, requestUri.substring(range.first, range.last + 1).lowercase())
            }

            if (lowercasePath.toString() == requestUri) {
                return@before // nothing to change, don't redirect
            }

            ctx.redirect(
                location = ctx.contextPath() + "/" + lowercasePath.trimStart('/') + (ctx.queryString()?.let { "?$it" } ?: ""),
                status = MOVED_PERMANENTLY
            )
        }
    }

    override fun priority(): PluginPriority = PluginPriority.EARLY

}

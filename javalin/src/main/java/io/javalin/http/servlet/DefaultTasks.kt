package io.javalin.http.servlet

import io.javalin.http.HandlerType
import io.javalin.http.HandlerType.GET
import io.javalin.http.HandlerType.HEAD
import io.javalin.http.MethodNotAllowedResponse
import io.javalin.http.servlet.SubmitOrder.LAST
import io.javalin.http.util.MethodNotAllowedUtil
import io.javalin.router.Endpoint
import io.javalin.router.EndpointNotFound
import io.javalin.security.Roles
import io.javalin.util.javalinLazy

object DefaultTasks {

    val BEFORE = TaskInitializer<JavalinServletContext> { submitTask, servlet, ctx, requestUri ->
        servlet.router.findHttpHandlerEntries(HandlerType.BEFORE, requestUri).forEach { entry ->
            submitTask(LAST, Task(label = labelName(entry), skipOnExceptionAndRedirect = true) { entry.handle(ctx, requestUri) })
        }
    }

    val BEFORE_MATCHED = TaskInitializer<JavalinServletContext> { submitTask, servlet, ctx, requestUri ->
        val httpHandlerOrNull by javalinLazy {
            ctx.cachedHttpHandler { servlet.router.findFirstHttpHandlerEntry(ctx.method(), requestUri) }
        }
        // HEAD is answered from the GET route, so it must be guarded by the GET route's roles
        val headViaGet by javalinLazy { if (ctx.method() == HEAD && httpHandlerOrNull == null) servlet.router.findFirstHttpHandlerEntry(GET, requestUri) else null }
        val isResourceHandler = httpHandlerOrNull == null && headViaGet == null && (ctx.method() == HEAD || ctx.method() == GET)
        val matchedRouteRoles by javalinLazy { (httpHandlerOrNull ?: headViaGet)?.endpoint?.metadata(Roles::class.java)?.roles ?: emptySet() }
        val resourceRouteRoles by javalinLazy { servlet.cfg.resourceHandler?.resourceRouteRoles(ctx) ?: emptySet() }
        val willMatch by javalinLazy {
            ctx.setRouteRoles(if (isResourceHandler) resourceRouteRoles else matchedRouteRoles)
            ctx.cachedWillMatch { servlet.willMatch(ctx, requestUri) }
        }

        servlet.router.findHttpHandlerEntries(HandlerType.BEFORE_MATCHED, requestUri).forEach { entry ->
            if (willMatch) {
                val httpHandler = httpHandlerOrNull ?: headViaGet
                httpHandler?.let { ctx.endpoints().matchedHttpEndpointInternal = it.endpoint }
                submitTask(LAST, Task(label = labelName(entry), skipOnExceptionAndRedirect = true) {
                    if (httpHandler != null && !entry.endpoint.hasPathParams() && httpHandler.endpoint.hasPathParams()) {
                        entry.handleWithPathParams(ctx, httpHandler.extractPathParams(requestUri))
                    } else {
                        entry.handle(ctx, requestUri)
                    }
                })
            }
        }
    }

    val HTTP = TaskInitializer<JavalinServletContext> { submitTask, servlet, ctx, requestUri ->
        val entry = ctx.cachedHttpHandler { servlet.router.findFirstHttpHandlerEntry(ctx.method(), requestUri) }
        if (entry != null) {
            submitTask(
                LAST,
                Task(label = labelName(entry)) {
                    val roles = entry.endpoint.metadata(Roles::class.java)?.roles ?: emptySet()
                    ctx.setRouteRoles(roles)
                    entry.handle(ctx, requestUri)
                }
            )
            return@TaskInitializer
        }
        submitTask(LAST, Task(label = NO_MATCH_LABEL) {
            if (ctx.method() == HEAD && servlet.router.hasHttpHandlerEntry(GET, requestUri)) { // return 200, there is a get handler
                return@Task
            }
            if (ctx.method() == HEAD || ctx.method() == GET) { // check for static resources (will write response if found)
                if (servlet.cfg.resourceHandler?.handle(ctx) == true) return@Task
                if (servlet.cfg.singlePageHandler.handle(ctx)) return@Task
            }
            // No match, status will be 404 or 405 after this point
            // The endpoint will still be the placeholder with path ""
            val availableHandlerTypes = MethodNotAllowedUtil.findAvailableHttpHandlerTypes(servlet.router, requestUri)
            if (servlet.cfg.http.prefer405over404 && availableHandlerTypes.isNotEmpty()) {
                throw MethodNotAllowedResponse(details = MethodNotAllowedUtil.availableHandlerTypes(ctx, availableHandlerTypes))
            }
            throw EndpointNotFound(method = ctx.method(), path = requestUri)
        })
    }

    val AFTER_MATCHED = TaskInitializer<JavalinServletContext> { submitTask, servlet, ctx, requestUri ->
        val didMatch by javalinLazy { ctx.cachedWillMatch { servlet.willMatch(ctx, requestUri) } }
        servlet.router.findHttpHandlerEntries(HandlerType.AFTER_MATCHED, requestUri).forEach { entry ->
            if (didMatch) {
                submitTask(LAST, Task(label = labelName(entry), skipOnExceptionAndRedirect = false) { entry.handle(ctx, requestUri) })
            }
        }
    }

    val ERROR = TaskInitializer<JavalinServletContext> { submitTask, servlet, ctx, _ ->
        submitTask(LAST, Task(label = ERROR_MAPPING_LABEL, skipOnExceptionAndRedirect = false) { servlet.router.handleHttpError(ctx.statusCode(), ctx) })
    }

    val AFTER = TaskInitializer<JavalinServletContext> { submitTask, servlet, ctx, requestUri ->
        servlet.router.findHttpHandlerEntries(HandlerType.AFTER, requestUri).forEach { entry ->
            submitTask(LAST, Task(label = labelName(entry), skipOnExceptionAndRedirect = false) { entry.handle(ctx, requestUri) })
        }
    }

    private fun JavalinServlet.willMatch(ctx: JavalinServletContext, requestUri: String) = when {
        ctx.method() == HEAD && this.router.hasHttpHandlerEntry(GET, requestUri) -> true
        ctx.cachedHttpHandler { this.router.findFirstHttpHandlerEntry(ctx.method(), requestUri) } != null -> true
        this.cfg.resourceHandler?.canHandle(ctx) == true -> true
        this.cfg.singlePageHandler.canHandle(ctx) -> true
        else -> false
    }

}

internal fun Endpoint.hasPathParams() = this.path.contains("{") || this.path.contains("<")

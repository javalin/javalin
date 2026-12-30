/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */

package io.javalin.jetty

import io.javalin.config.JavalinState
import io.javalin.http.Header
import io.javalin.http.HandlerType
import io.javalin.http.servlet.JavalinServlet
import io.javalin.http.servlet.JavalinServletContextConfig
import io.javalin.http.servlet.JavalinWsServletContext
import io.javalin.http.servlet.Task
import io.javalin.router.Endpoint
import io.javalin.security.Roles
import io.javalin.util.javalinLazy
import kotlin.LazyThreadSafetyMode.SYNCHRONIZED
import io.javalin.websocket.WsConnection
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.eclipse.jetty.ee10.websocket.server.JettyWebSocketCreator
import org.eclipse.jetty.ee10.websocket.server.JettyWebSocketServlet
import org.eclipse.jetty.ee10.websocket.server.JettyWebSocketServletFactory
import org.eclipse.jetty.websocket.api.util.WebSocketConstants

internal const val upgradeContextKey = "javalin-ws-upgrade-context"

/**
 * The [JavalinJettyServlet] is responsible for both WebSocket and HTTP requests.
 * It extends Jetty's [JettyWebSocketServlet], and has a [JavalinServlet] as a constructor arg.
 * It switches between WebSocket and HTTP in the [service] method.
 */
class JavalinJettyServlet(val cfg: JavalinState) : JettyWebSocketServlet() {

    private val httpServlet = JavalinServlet(cfg)
    private val servletContextConfig by javalinLazy(SYNCHRONIZED) { JavalinServletContextConfig.of(cfg) }

    override fun configure(factory: JettyWebSocketServletFactory) { // this is called once, before everything
        cfg.jettyInternal.wsFactoryConfigs.forEach{ it.accept(factory) }
        factory.setCreator(JettyWebSocketCreator { req, _ -> // this is called when a websocket is created (after [service])
            val upgradeCtx = req.httpServletRequest.getAttribute(upgradeContextKey) as JavalinWsServletContext
            return@JettyWebSocketCreator WsConnection(cfg.wsRouter.wsPathMatcher, cfg.wsRouter.wsExceptionMapper, cfg.wsRequestLogger, upgradeCtx)
        })
    }

    override fun service(req: HttpServletRequest, res: HttpServletResponse) { // this handles both http and websocket
        if (req.getHeader(Header.SEC_WEBSOCKET_VERSION) == null) { // this isn't a websocket request (works for both HTTP/1.1 and HTTP/2)
            return httpServlet.service(req, res) // treat as normal HTTP request
        }
        return serviceWebSocketRequest(req, res)
    }

    private fun serviceWebSocketRequest(req: HttpServletRequest, res: HttpServletResponse) {
        val requestStartTime = System.nanoTime()
        val requestUri = req.requestURI.removePrefix(req.contextPath)
        val wsRouterHandlerEntry = cfg.wsRouter.wsPathMatcher.findEndpointHandlerEntry(requestUri)
        if (wsRouterHandlerEntry == null) {
            res.sendError(404, "WebSocket handler not found")
            // Still need to call upgrade logger for 404 cases
            val upgradeContext = JavalinWsServletContext(servletContextConfig, req, res)
            val executionTimeMs = calculateExecutionTimeMs(requestStartTime)
            cfg.wsRequestLogger?.wsUpgradeLogger?.handle(upgradeContext, executionTimeMs)
            return
        }

        val wsPathParams = wsRouterHandlerEntry.extractPathParams(requestUri)
        val wsEndpoint = Endpoint.create(HandlerType.GET, wsRouterHandlerEntry.path)
            .addMetadata(Roles(wsRouterHandlerEntry.roles))
            .handler { }

        val upgradeContext = JavalinWsServletContext(
            cfg = servletContextConfig,
            req = req,
            res = res,
            routeRoles = wsRouterHandlerEntry.roles,
        ).apply { update(wsEndpoint, wsPathParams) }
        req.setAttribute(upgradeContextKey, upgradeContext)
        res.setWsProtocolHeader(req)
        // add before handlers
        cfg.internalRouter.findHttpHandlerEntries(HandlerType.WEBSOCKET_BEFORE_UPGRADE, requestUri)
            .forEach { handler -> upgradeContext.tasks.offer(Task { handler.handle(upgradeContext, requestUri) }) }
        // add the actual upgrade handler
        upgradeContext.tasks.offer(Task {
            upgradeContext.extractedData.snapshotAttributes() // re-snapshot after wsBeforeUpgrade handlers have run
            super.service(req, res)
        })
        // add after handlers
        cfg.internalRouter.findHttpHandlerEntries(HandlerType.WEBSOCKET_AFTER_UPGRADE, requestUri)
            .forEach { handler -> upgradeContext.tasks.offer(Task(skipOnExceptionAndRedirect = false) { handler.handle(upgradeContext, requestUri) }) }

        try {
            while (upgradeContext.tasks.isNotEmpty()) { // execute all tasks in order
                try {
                    val task = upgradeContext.tasks.poll()
                    task.handler.handle()
                } catch (e: Exception) {
                    cfg.internalRouter.handleHttpException(upgradeContext, e)
                    break
                }
            }
        } finally {
            // Call the WebSocket upgrade logger whether successful or not
            val executionTimeMs = calculateExecutionTimeMs(requestStartTime)
            cfg.wsRequestLogger?.wsUpgradeLogger?.handle(upgradeContext, executionTimeMs)
        }
    }

    private fun HttpServletResponse.setWsProtocolHeader(req: HttpServletRequest) {
        val wsProtocolHeader = req.getHeader(WebSocketConstants.SEC_WEBSOCKET_PROTOCOL) ?: return
        val firstProtocol = wsProtocolHeader.split(',').map { it.trim() }.find { it.isNotBlank() } ?: return
        this.setHeader(WebSocketConstants.SEC_WEBSOCKET_PROTOCOL, firstProtocol)
    }

    private fun calculateExecutionTimeMs(startTimeNanos: Long): Float =
        (System.nanoTime() - startTimeNanos) / 1_000_000.0f

}

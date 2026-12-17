/*
 * Javalin - https://javalin.io
 * Copyright 2017 David Åse
 * Licensed under Apache 2.0: https://github.com/tipsy/javalin/blob/master/LICENSE
 */
package io.javalin.config

import io.javalin.http.util.AsyncExecutor
import io.javalin.util.ConcurrencyUtil
import io.javalin.util.javalinLazy

class ConcurrencyConfig {
    @JvmField var useVirtualThreads = false
    @JvmField var executor = javalinLazy {
        AsyncExecutor(ConcurrencyUtil.executorService("JavalinDefaultAsyncThreadPool", useVirtualThreads)).also { defaultExecutor = it }
    }

    // tracks the pool created above, so SERVER_STOPPED disposes only what Javalin created,
    // never an executor the user supplied by replacing [executor]
    @JvmSynthetic
    internal var defaultExecutor: AsyncExecutor? = null
}

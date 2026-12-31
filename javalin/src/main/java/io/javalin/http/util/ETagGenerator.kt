package io.javalin.http.util

import io.javalin.http.Context
import io.javalin.http.HandlerType.GET
import io.javalin.http.HandlerType.HEAD
import io.javalin.http.Header
import io.javalin.http.HttpStatus.NOT_MODIFIED
import io.javalin.http.HttpStatus.OK
import io.javalin.http.staticfiles.ifNoneMatchMatches
import io.javalin.util.Util
import java.io.ByteArrayInputStream
import java.io.InputStream

object ETagGenerator {

    /** Generates & writes etag if possible, returns true if [resultStream] has been processed, otherwise false */
    fun tryWriteEtagAndClose(generatorEnabled: Boolean, ctx: Context, resultStream: InputStream): Boolean {
        val serverEtag = ctx.res().getHeader(Header.ETAG)
        val clientEtag = ctx.req().getHeader(Header.IF_NONE_MATCH)
        // RFC 9110 section 15.4.5: 304 replaces a 200 response to GET/HEAD, not errors or redirects.
        val canReturnNotModified = ctx.statusCode() == OK.code && (ctx.method() == GET || ctx.method() == HEAD)

        if (canReturnNotModified && serverEtag != null && ifNoneMatchMatches(clientEtag, serverEtag)) {
            ctx.closeWith304(resultStream) // client etag matches, nothing to write)
            return true
        }

        if (serverEtag == null && generatorEnabled && ctx.method() == GET && resultStream is ByteArrayInputStream) {
            // RFC 9110 section 8.8.3: an entity-tag must be enclosed in double quotes,
            // so the raw checksum is only ever used in its quoted form, both for the header
            // and for the comparison against If-None-Match.
            val generatedEtag = "\"${Util.checksumAndReset(resultStream)}\""
            ctx.header(Header.ETAG, generatedEtag)

            if (canReturnNotModified && ifNoneMatchMatches(clientEtag, generatedEtag)) {
                ctx.closeWith304(resultStream)
                return true
            }
        }

        return false
    }

    private fun Context.closeWith304(inputStream: InputStream) {
        inputStream.use { status(NOT_MODIFIED) }
    }

}

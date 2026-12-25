package io.javalin.http.sse

import jakarta.servlet.http.HttpServletResponse
import java.io.IOException
import java.io.InputStream

const val COMMENT_PREFIX = ":"
const val NEW_LINE = "\n"

class Emitter(private var response: HttpServletResponse) {

    @Volatile
    var closed = false
        private set

    fun emit(event: String?, data: InputStream, id: String?) = synchronized(this) {
        try {
            // Strip CR/LF from event and id so attacker-controlled values
            // can't inject extra SSE frames — see #2579.
            val sanitizedId = id?.let(::stripCrLf)
            val sanitizedEvent = event?.let(::stripCrLf)
            if (sanitizedId != null) {
                write("id: $sanitizedId$NEW_LINE")
            }
            if (sanitizedEvent != null) {
                write("event: $sanitizedEvent$NEW_LINE")
            }
            data.buffered().reader().useLines {
                // Browsers ignore events without a data field, so empty data still needs one line
                it.ifEmpty { sequenceOf("") }.forEach { line -> write("data: $line$NEW_LINE") }
            }

            write(NEW_LINE)
            response.flushBuffer()
        } catch (ignored: IOException) {
            closed = true
        }
    }

    private fun stripCrLf(value: String): String =
        value.replace("\r", "").replace("\n", "")

    fun emit(comment: String) = synchronized(this) {
        try {
            comment.split(Regex("\r\n|\r|\n")).forEach { // CR alone is also an SSE line terminator
                write("$COMMENT_PREFIX $it$NEW_LINE")
            }
            response.flushBuffer()
        } catch (ignored: IOException) {
            closed = true
        }
    }

    private fun write(value: String) =
        response.outputStream.print(value)

}

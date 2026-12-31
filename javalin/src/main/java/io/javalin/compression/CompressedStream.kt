package io.javalin.compression

import io.javalin.http.Context
import io.javalin.http.Header
import jakarta.servlet.ServletOutputStream
import jakarta.servlet.WriteListener
import java.io.OutputStream

internal class CompressedOutputStream(
    val minSizeForCompression: Int,
    val compression: CompressionStrategy,
    val ctx: Context,
) : ServletOutputStream() {

    private val originStream = ctx.res().outputStream
    private var compressedStream: OutputStream? = null
    private var isCompressionDecisionMade = false
    private var isClosed = false

    private fun maybeCreateCompressionStreamOnFirstWrite(length: Int) {
        if (!isCompressionDecisionMade) {
            val isCompressionAllowed = !ctx.res().isCommitted && // too late to send Content-Encoding
                !ctx.res().containsHeader(Header.CONTENT_ENCODING) &&
                compression.allowsForCompression(ctx.res().contentType)
            val isCompressionDesired = length >= minSizeForCompression
            if (isCompressionAllowed && isCompressionDesired) {
                compression.findMatchingCompressor(ctx.header(Header.ACCEPT_ENCODING) ?: "")?.also {
                    this.compressedStream = it.compress(originStream)
                    ctx.header(Header.CONTENT_ENCODING, it.encoding())
                    ctx.res().setHeader(Header.CONTENT_LENGTH, null) // compressed size is unknown, drop any preset length
                }
            }
            isCompressionDecisionMade = true
        }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        maybeCreateCompressionStreamOnFirstWrite(length)
        (compressedStream ?: originStream).write(bytes, offset, length)
    }

    override fun write(byte: Int) {
        maybeCreateCompressionStreamOnFirstWrite(1)
        (compressedStream ?: originStream).write(byte)
    }

    override fun setWriteListener(writeListener: WriteListener?) = originStream.setWriteListener(writeListener)
    override fun isReady(): Boolean = originStream.isReady

    override fun flush() {
        if (!isClosed) { // brotli and zstd throw if they are flushed after close
            maybeCreateCompressionStreamOnFirstWrite(0) // flushing sends the headers, so it can't be decided later
            compressedStream?.flush()
        }
        originStream.flush()
    }

    override fun close() {
        isClosed = true
        compressedStream?.close()
    }

}


private fun CompressionStrategy.allowsForCompression(contentType: String?): Boolean =
    contentType == null || allowedMimeTypes.contains(contentType) || excludedMimeTypes.none { excluded ->
        contentType.contains(excluded, ignoreCase = true)
    }

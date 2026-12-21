package io.mszymanski.orknux.server.chat

import jakarta.servlet.ServletOutputStream
import jakarta.servlet.WriteListener
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpServletResponseWrapper
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * A bounded, discard-only reader for the chat page's stream. It never owns the
 * model worker: closing this reader is the same as a browser leaving, not Stop.
 * No event payloads are accumulated in memory. The interface proxy is needed
 * only because the servlet wrapper requires a response; the stream calls just
 * getOutputStream, setHeader and flushBuffer on it.
 */
internal class McpChatResponse(
    private val ready: CompletableFuture<String?>,
    waitMillis: Long,
) : HttpServletResponseWrapper(emptyResponse()) {
    private val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis.coerceAtLeast(0))
    private val sink = object : ServletOutputStream() {
        override fun isReady(): Boolean = true
        override fun setWriteListener(listener: WriteListener?) = Unit
        override fun write(b: Int) = checkDeadline()
        override fun write(b: ByteArray, off: Int, len: Int) = checkDeadline()
        override fun flush() = checkDeadline()
    }

    override fun getOutputStream(): ServletOutputStream = sink
    /**
     * Opening the stream - `ServerSentEvents.open`, called before the first frame - flushes the
     * response, and this reader is asked for that flush before its turn has even been claimed. It
     * carries nothing to anybody, so it is not bounded by the deadline: a caller who said
     * `wait_seconds: 0` would otherwise have its send refused outright rather than left running.
     * The sink's flush is the one that means bytes, and that one does keep the deadline.
     */
    override fun flushBuffer() = Unit
    override fun setHeader(name: String?, value: String?) = Unit

    fun claimed() { ready.complete(null) }
    fun joined() { ready.complete(null) }
    fun refused(reason: String) { ready.complete(reason) }

    private fun checkDeadline() {
        if (System.nanoTime() >= deadline) throw IOException("MCP chat reader has left")
    }

    private companion object {
        fun emptyResponse(): HttpServletResponse = Proxy.newProxyInstance(
            HttpServletResponse::class.java.classLoader,
            arrayOf(HttpServletResponse::class.java),
        ) { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Double.TYPE -> 0.0
                java.lang.Float.TYPE -> 0f
                java.lang.Short.TYPE -> 0.toShort()
                java.lang.Byte.TYPE -> 0.toByte()
                java.lang.Character.TYPE -> '\u0000'
                else -> null
            }
        } as HttpServletResponse
    }
}

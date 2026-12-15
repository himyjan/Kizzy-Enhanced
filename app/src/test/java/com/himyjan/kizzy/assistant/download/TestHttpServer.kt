/*
 *
 * ******************************************************************
 * *  *  * TestHttpServer.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A minimal test HTTP server for resumable download tests.
 *
 * Supports HTTP `Range` requests, returning HTTP 206 Partial Content with the
 * requested byte range, or HTTP 200/416 based on configuration.
 *
 * This avoids MockWebServer/OkHttp version conflicts in the test classpath.
 *
 * Usage:
 * ```kotlin
 * val server = TestHttpServer()
 * server.enqueueFullPayload("hello world".toByteArray())
 * server.start()
 * try {
 *     val url = server.url("/test").toString()
 *     // make HTTP request to url
 * } finally {
 *     server.stop()
 * }
 * ```
 */
class TestHttpServer {

    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    private val running = AtomicBoolean(false)

    /** The payload to serve. */
    private var payload: ByteArray = byteArrayOf()

    /** If true, the server ignores Range headers and returns HTTP 200 with the full payload. */
    private var ignoreRange: Boolean = false

    /** If true, the server returns HTTP 416 for any Range request. */
    private var return416: Boolean = false

    /** If set, the server throttles body writes to this many bytes per delayMs. */
    private var throttleBytesPerChunk: Long = -1
    private var throttleDelayMs: Long = 0

    /** The local port the server is bound to (0 until started). */
    var localPort: Int = 0
        private set

    /** Enqueues a payload to be served on the next request. */
    fun enqueueFullPayload(data: ByteArray) {
        payload = data
        ignoreRange = false
        return416 = false
    }

    /** Enqueues an HTTP 200 response ignoring any Range header. */
    fun enqueueHttp200FullPayload(data: ByteArray) {
        payload = data
        ignoreRange = true
        return416 = false
    }

    /** Enqueues an HTTP 416 response for Range requests. */
    fun enqueueHttp416() {
        return416 = true
    }

    /** Configures response throttling: send [bytes] bytes every [delayMs] milliseconds. */
    fun throttleBody(bytes: Long, delayMs: Long) {
        throttleBytesPerChunk = bytes
        throttleDelayMs = delayMs
    }

    /** Starts the server on an ephemeral port. */
    fun start() {
        serverSocket = ServerSocket(0)
        localPort = serverSocket!!.localPort
        running.set(true)
        serverThread = Thread {
            while (running.get()) {
                try {
                    val client = serverSocket!!.accept()
                    handleClient(client)
                } catch (e: IOException) {
                    if (running.get()) {
                        e.printStackTrace()
                    }
                }
            }
        }
        serverThread!!.isDaemon = true
        serverThread!!.start()
    }

    /** Stops the server. */
    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: IOException) {
            // Ignore
        }
        serverThread?.join(2000)
    }

    /** Returns the base URL for the server (e.g. http://127.0.0.1:12345). */
    fun url(path: String): String {
        return "http://127.0.0.1:$localPort$path"
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 5000
            val input = client.inputStream
            val output = client.outputStream

            // Read the request line
            val requestLine = readLine(input)
            if (requestLine.isBlank()) return

            // Parse method and path
            val parts = requestLine.split(" ")
            val method = parts.firstOrNull() ?: return
            val path = parts.getOrNull(1) ?: "/"

            // Read headers
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input)
                if (line.isBlank()) break
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    val key = line.substring(0, colonIdx).trim()
                    val value = line.substring(colonIdx + 1).trim()
                    headers[key] = value
                }
            }

            val rangeHeader = headers["Range"]

            // Determine response
            var rangeStart: Long
            var rangeEnd: Long
            var statusCode: Int
            var contentRange: String?

            if (return416 && rangeHeader != null) {
                statusCode = 416
                contentRange = "bytes */${payload.size}"
                rangeStart = 0
                rangeEnd = 0
            } else if (ignoreRange || rangeHeader == null) {
                statusCode = 200
                rangeStart = 0L
                rangeEnd = payload.size.toLong() - 1L
                contentRange = null
            } else {
                // Parse Range: bytes=start-
                val rangeSpec = rangeHeader.removePrefix("bytes=")
                val dashIdx = rangeSpec.indexOf('-')
                if (dashIdx >= 0) {
                    val startStr = rangeSpec.substring(0, dashIdx).trim()
                    rangeStart = startStr.toLongOrNull() ?: 0L
                } else {
                    rangeStart = rangeSpec.toLongOrNull() ?: 0L
                }
                rangeEnd = payload.size.toLong() - 1L

                if (rangeStart >= payload.size) {
                    statusCode = 416
                    contentRange = "bytes */${payload.size}"
                } else {
                    statusCode = 206
                    contentRange = "bytes $rangeStart-$rangeEnd/${payload.size}"
                }
            }

            val bodyBytes = if (statusCode == 416) {
                byteArrayOf()
            } else {
                payload.copyOfRange(rangeStart.toInt(), ((rangeEnd + 1).coerceAtMost(payload.size.toLong())).toInt())
            }

            // Build response
            val headerBuilder = StringBuilder()
            headerBuilder.append("HTTP/1.1 $statusCode\r\n")
            headerBuilder.append("Content-Type: application/octet-stream\r\n")
            headerBuilder.append("Content-Length: ${bodyBytes.size}\r\n")
            if (contentRange != null) {
                headerBuilder.append("Content-Range: $contentRange\r\n")
            }
            headerBuilder.append("Connection: close\r\n")
            headerBuilder.append("\r\n")

            output.write(headerBuilder.toString().toByteArray(StandardCharsets.US_ASCII))

            if (throttleBytesPerChunk > 0 && throttleDelayMs > 0) {
                var offset = 0
                while (offset < bodyBytes.size) {
                    val chunkSize = minOf(throttleBytesPerChunk.toInt(), bodyBytes.size - offset)
                    output.write(bodyBytes, offset, chunkSize)
                    output.flush()
                    offset += chunkSize
                    Thread.sleep(throttleDelayMs)
                }
            } else {
                output.write(bodyBytes)
                output.flush()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try {
                client.close()
            } catch (_: IOException) {
                // Ignore
            }
        }
    }

    private fun readLine(input: java.io.InputStream): String {
        val sb = StringBuilder()
        var prev: Int = -1
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code.toInt()) break
            if (prev != '\r'.code.toInt()) {
                sb.append(b.toChar())
            }
            prev = b
        }
        return sb.toString()
    }
}

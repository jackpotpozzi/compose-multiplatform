/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jetbrains.compose.snapshot.cli

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.compose.snapshot.JsonParser
import org.jetbrains.compose.snapshot.JsonValue
import org.jetbrains.compose.snapshot.inspect.MAX_REQUEST_BYTES
import org.jetbrains.compose.snapshot.inspect.isWindowsPipeEndpoint
import org.jetbrains.compose.snapshot.inspect.normalizeWindowsPipeName
import org.jetbrains.compose.snapshot.inspect.parseLoopbackTcpEndpoint
import org.jetbrains.compose.snapshot.inspect.validateUnixSocketPath
import org.jetbrains.compose.snapshot.jsonObject

/** Exception raised on transport, framing, or JSON-RPC 2.0 error responses. */
class InspectClientException(
    message: String,
    val rpcCode: Int? = null,
    val rpcData: JsonValue? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Synchronous JSON-RPC 2.0 client for live Compose inspect endpoints.
 *
 * Supports:
 * - Loopback TCP (`127.0.0.1:<port>`, `[::1]:<port>`, optional `tcp://` prefix)
 * - Unix domain sockets (`/path/to/inspect.sock` via Java 16+ `StandardProtocolFamily.UNIX`)
 * - Windows Named Pipes (`\\.\pipe\<name>` via `RandomAccessFile`)
 */
class InspectClient private constructor(
    val endpoint: String,
    private val readLineFn: () -> String?,
    private val writeLineFn: (String) -> Unit,
    private val closer: Closeable,
) : Closeable {
    private val nextId = AtomicLong(1L)
    private val callLock = Any()

    /** Sends one JSON-RPC 2.0 call and returns the `result` payload. */
    fun call(method: String, params: JsonValue.JsonObject = JsonValue.JsonObject(emptyMap())): JsonValue =
        synchronized(callLock) {
            val id = nextId.getAndIncrement()
            val request = jsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                if (params.entries.isNotEmpty()) {
                    put("params", params)
                }
            }.toJsonString(pretty = false)

            val requestBytes = request.toByteArray(StandardCharsets.UTF_8)
            if (requestBytes.size > MAX_REQUEST_BYTES) {
                throw InspectClientException(
                    "Request exceeds maximum frame size of $MAX_REQUEST_BYTES bytes (${requestBytes.size} bytes)"
                )
            }

            writeLineFn(request)
            val rawReply = readLineFn()
                ?: throw InspectClientException("Connection closed before receiving response for '$method' from '$endpoint'")

            val parsed = try {
                JsonParser.parse(rawReply, maxDepth = 128, maxBytes = MAX_RESPONSE_BYTES)
            } catch (e: IllegalArgumentException) {
                throw InspectClientException("Malformed JSON-RPC response from '$endpoint': ${e.message}", cause = e)
            }

            val obj = parsed.asObjectOrNull()
                ?: throw InspectClientException("JSON-RPC response from '$endpoint' must be an object")

            if (obj["jsonrpc"]?.asStringOrNull() != "2.0") {
                throw InspectClientException("JSON-RPC response from '$endpoint' must specify \"jsonrpc\": \"2.0\"")
            }

            val hasError = obj.entries.containsKey("error") && obj.entries["error"] !is JsonValue.JsonNull
            val hasResult = obj.entries.containsKey("result")
            if (!hasError && !hasResult) {
                throw InspectClientException("JSON-RPC response from '$endpoint' must contain 'result' or 'error'")
            }

            val rawId = obj.entries["id"]
            val idMatches = rawId is JsonValue.JsonNumber && rawId.asLongOrNull() == id

            if (hasError) {
                if (!idMatches && rawId !is JsonValue.JsonNull) {
                    throw InspectClientException(
                        "JSON-RPC error response from '$endpoint' has mismatched id (expected $id, got $rawId)"
                    )
                }
                val errorObj = obj.entries["error"]?.asObjectOrNull()
                    ?: throw InspectClientException("JSON-RPC 'error' field from '$endpoint' must be an object")
                val code = errorObj["code"]?.asIntOrNull() ?: -32603
                val msg = errorObj["message"]?.asStringOrNull() ?: "unknown JSON-RPC error"
                val data = errorObj["data"]
                throw InspectClientException(
                    message = "RPC error $code: $msg",
                    rpcCode = code,
                    rpcData = data,
                )
            }

            if (!idMatches) {
                throw InspectClientException(
                    "JSON-RPC response from '$endpoint' has mismatched id (expected $id, got $rawId)"
                )
            }

            obj.entries["result"] ?: JsonValue.JsonNull
        }

    override fun close() {
        closer.close()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Int = 30_000
        const val MAX_RESPONSE_BYTES: Int = 32 * 1024 * 1024
        private const val IO_CHUNK_BYTES: Int = 16 * 1024
        private const val PIPE_BUSY_RETRY_TIMEOUT_MS: Long = 200L
        private const val PIPE_BUSY_RETRY_STEP_MS: Long = 10L

        /** Connects to a loopback TCP address, Unix domain socket, or Windows named pipe. */
        fun connect(endpoint: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): InspectClient {
            require(endpoint.isNotEmpty()) { "Inspect endpoint must not be empty" }
            require('\u0000' !in endpoint) { "Inspect endpoint must not contain NUL bytes" }
            require(endpoint.none { it.isISOControl() }) { "Inspect endpoint must not contain control characters" }
            val trimmed = endpoint.trim()
            require(trimmed.isNotEmpty()) { "Inspect endpoint must not be empty" }

            if (isWindowsPipeEndpoint(trimmed)) {
                val pipeName = normalizeWindowsPipeName(trimmed)
                val raf = openWindowsPipe(pipeName)
                val reader = BufferedLineReader(MAX_RESPONSE_BYTES) { buf -> raf.read(buf) }
                return InspectClient(
                    endpoint = pipeName,
                    readLineFn = { reader.readLine() },
                    writeLineFn = { line ->
                        raf.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                    },
                    closer = raf,
                )
            }

            val tcp = parseLoopbackTcpEndpoint(trimmed)
            if (tcp != null) {
                val inet = if (tcp.isIpv6) {
                    InetAddress.getByName("::1")
                } else {
                    InetAddress.getByName("127.0.0.1")
                }
                val socket = Socket()
                try {
                    socket.connect(InetSocketAddress(inet, tcp.port), timeoutMs)
                    socket.soTimeout = timeoutMs
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    val reader = BufferedLineReader(MAX_RESPONSE_BYTES) { buf -> input.read(buf) }
                    return InspectClient(
                        endpoint = tcp.display,
                        readLineFn = { reader.readLine() },
                        writeLineFn = { line ->
                            output.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                            output.flush()
                        },
                        closer = socket,
                    )
                } catch (t: Throwable) {
                    closeQuietly(socket)
                    throw t
                }
            }

            validateUnixSocketPath(trimmed)
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            try {
                channel.connect(UnixDomainSocketAddress.of(Path.of(trimmed)))
                val input = Channels.newInputStream(channel)
                val output = Channels.newOutputStream(channel)
                val reader = BufferedLineReader(MAX_RESPONSE_BYTES) { buf -> input.read(buf) }
                return InspectClient(
                    endpoint = trimmed,
                    readLineFn = { reader.readLine() },
                    writeLineFn = { line ->
                        output.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                        output.flush()
                    },
                    closer = channel,
                )
            } catch (t: Throwable) {
                closeQuietly(channel)
                throw t
            }
        }

        private fun openWindowsPipe(pipeName: String): RandomAccessFile {
            val deadlineMs = System.currentTimeMillis() + PIPE_BUSY_RETRY_TIMEOUT_MS
            while (true) {
                try {
                    return RandomAccessFile(pipeName, "rw")
                } catch (e: FileNotFoundException) {
                    val msg = e.message.orEmpty()
                    val isBusy = (msg.contains("pipe", ignoreCase = true) && msg.contains("busy", ignoreCase = true)) ||
                        msg.contains("error 231", ignoreCase = true) ||
                        msg.contains("(231)")
                    if (!isBusy || System.currentTimeMillis() >= deadlineMs) {
                        throw e
                    }
                    try {
                        Thread.sleep(PIPE_BUSY_RETRY_STEP_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw e
                    }
                }
            }
        }

        private fun closeQuietly(closeable: Closeable) {
            try {
                closeable.close()
            } catch (_: Throwable) {
                // Ignore close failure on rollback.
            }
        }

        private class BufferedLineReader(
            private val maxBytes: Int,
            private val readChunk: (ByteArray) -> Int,
        ) {
            private val chunk = ByteArray(IO_CHUNK_BYTES)
            private var pos = 0
            private var limit = 0

            fun readLine(): String? {
                val out = ByteArrayOutputStream(512)
                var sawAny = false
                while (true) {
                    if (pos >= limit) {
                        val n = readChunk(chunk)
                        if (n < 0) {
                            return if (sawAny) out.toString(StandardCharsets.UTF_8.name()) else null
                        }
                        if (n == 0) continue
                        pos = 0
                        limit = n
                    }
                    var segStart = pos
                    while (pos < limit) {
                        val b = chunk[pos]
                        if (b == '\n'.code.toByte()) {
                            val len = pos - segStart
                            if (len > 0) {
                                if (out.size() + len > maxBytes) {
                                    throw InspectClientException("Response line exceeded maximum size of $maxBytes bytes")
                                }
                                out.write(chunk, segStart, len)
                            }
                            pos++
                            return out.toString(StandardCharsets.UTF_8.name())
                        }
                        if (b == '\r'.code.toByte()) {
                            val len = pos - segStart
                            if (len > 0) {
                                if (out.size() + len > maxBytes) {
                                    throw InspectClientException("Response line exceeded maximum size of $maxBytes bytes")
                                }
                                out.write(chunk, segStart, len)
                            }
                            sawAny = true
                            pos++
                            segStart = pos
                            continue
                        }
                        pos++
                    }
                    val len = pos - segStart
                    if (len > 0) {
                        if (out.size() + len > maxBytes) {
                            throw InspectClientException("Response line exceeded maximum size of $maxBytes bytes")
                        }
                        out.write(chunk, segStart, len)
                        sawAny = true
                    }
                }
            }
        }
    }
}

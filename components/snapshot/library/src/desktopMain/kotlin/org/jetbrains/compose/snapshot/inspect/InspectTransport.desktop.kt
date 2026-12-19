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

package org.jetbrains.compose.snapshot.inspect

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.jetbrains.compose.snapshot.JsonValue

private const val ACCEPT_SO_TIMEOUT_MS = 250
private const val CLIENT_SO_TIMEOUT_MS = 500
private const val JOIN_TIMEOUT_MS = 1_500L
private const val IO_CHUNK_BYTES = 16 * 1024

actual object PlatformInspectTransport {
    actual val defaultTransportName: String
        get() = if (isWindowsHost()) "windows-named-pipe" else "unix"

    actual fun createServer(
        endpoint: String,
        onRequestLine: (line: String) -> String?,
    ): InspectServerHandle {
        require(endpoint.isNotEmpty()) { "inspect endpoint must not be empty" }
        require('\u0000' !in endpoint) { "inspect endpoint must not contain NUL bytes" }
        require(endpoint.none { it.isISOControl() }) { "inspect endpoint must not contain control characters" }
        val trimmed = endpoint.trim()
        require(trimmed.isNotEmpty()) { "inspect endpoint must not be empty" }

        if (trimmed == "stdin") {
            return StdinInspectServer(onRequestLine).also { it.start() }
        }

        if (isWindowsPipeEndpoint(trimmed)) {
            val normalized = normalizeWindowsPipeName(trimmed)
            throw UnsupportedOperationException(
                "Desktop JVM server transport cannot bind Win32 named pipe '$normalized' directly without native bindings; " +
                    "use loopback TCP (e.g. '127.0.0.1:0' or 'tcp://127.0.0.1:9222'), a Unix domain socket path, or 'stdin'. " +
                    "(Native mingwX64 builds bind Win32 named pipes directly.)"
            )
        }

        val tcp = parseLoopbackTcpEndpoint(trimmed)
        if (tcp != null) {
            return LoopbackTcpInspectServer(tcp, onRequestLine).also { it.start() }
        }

        validateUnixSocketPath(trimmed)
        return UnixDomainInspectServer(Path.of(trimmed), onRequestLine).also { it.start() }
    }
}

private fun isWindowsHost(): Boolean =
    System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

private class StdinInspectServer(
    private val onRequestLine: (String) -> String?,
) : InspectServerHandle {
    override val endpoint: String = "stdin"
    override val transportName: String = "stdin"
    private val running = AtomicBoolean(false)
    override val isRunning: Boolean get() = running.get()
    private var thread: Thread? = null

    fun start() {
        running.set(true)
        thread = Thread({
            val output = BufferedOutputStream(System.out)
            try {
                val reader = BufferedBoundedLineReader(System.`in`, MAX_REQUEST_BYTES)
                while (running.get()) {
                    val line = try {
                        reader.nextLine()
                    } catch (e: RequestLineTooLongException) {
                        val err = errorResponse(
                            id = JsonValue.JsonNull,
                            code = ERR_INVALID_REQUEST,
                            message = e.message ?: "request exceeds maximum size of $MAX_REQUEST_BYTES bytes",
                        )
                        output.write(err.toByteArray(StandardCharsets.UTF_8))
                        output.write('\n'.code)
                        output.flush()
                        break
                    } ?: break
                    if (!running.get()) break
                    val reply = onRequestLine(line)
                    if (reply != null) {
                        output.write(reply.toByteArray(StandardCharsets.UTF_8))
                        output.write('\n'.code)
                        output.flush()
                    }
                }
            } catch (_: Throwable) {
                // Stop cleanly on EOF or closed stdin/stdout.
            } finally {
                running.set(false)
            }
        }, "compose-inspect-stdin").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        running.set(false)
        thread?.interrupt()
    }
}

private class LoopbackTcpInspectServer(
    requested: LoopbackTcpEndpoint,
    private val onRequestLine: (String) -> String?,
) : InspectServerHandle {
    override val transportName: String = "tcp-loopback"
    private val running = AtomicBoolean(false)
    override val isRunning: Boolean get() = running.get()
    private val activeClients = AtomicInteger(0)
    private val clientSockets = Collections.newSetFromMap(ConcurrentHashMap<Closeable, Boolean>())
    private val serverSocket: ServerSocket
    override val endpoint: String
    private var acceptThread: Thread? = null

    init {
        val inet = if (requested.isIpv6) {
            InetAddress.getByName("::1")
        } else {
            InetAddress.getByName("127.0.0.1")
        }
        val socket = ServerSocket()
        try {
            socket.reuseAddress = !isWindowsHost()
            socket.soTimeout = ACCEPT_SO_TIMEOUT_MS
            socket.bind(InetSocketAddress(inet, requested.port), MAX_CLIENTS)
        } catch (t: Throwable) {
            closeQuietly(socket)
            throw t
        }
        serverSocket = socket
        endpoint = if (requested.isIpv6) {
            "[::1]:${socket.localPort}"
        } else {
            "127.0.0.1:${socket.localPort}"
        }
    }

    fun start() {
        running.set(true)
        acceptThread = Thread({
            try {
                while (running.get()) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Throwable) {
                        if (!running.get()) break
                        continue
                    }
                    dispatchClient(
                        client = client,
                        input = { client.getInputStream() },
                        output = { client.getOutputStream() },
                    )
                }
            } finally {
                running.set(false)
            }
        }, "compose-inspect-tcp-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun dispatchClient(
        client: Socket,
        input: () -> InputStream,
        output: () -> OutputStream,
    ) {
        if (activeClients.incrementAndGet() > MAX_CLIENTS) {
            activeClients.decrementAndGet()
            try {
                client.soTimeout = CLIENT_SO_TIMEOUT_MS
                val out = output()
                out.write(overloadedErrorLine().toByteArray(StandardCharsets.UTF_8))
                out.write('\n'.code)
                out.flush()
            } catch (_: Throwable) {
                // Ignore write error while shedding excess client.
            } finally {
                closeQuietly(client)
            }
            return
        }

        clientSockets.add(client)
        try {
            Thread({
                try {
                    client.soTimeout = CLIENT_SO_TIMEOUT_MS
                    serveStreamLoop(
                        input = input(),
                        output = output(),
                        running = running,
                        onRequestLine = onRequestLine,
                        ignoreTimeout = true,
                    )
                } catch (_: Throwable) {
                    // Client disconnected or server shutting down.
                } finally {
                    clientSockets.remove(client)
                    activeClients.decrementAndGet()
                    closeQuietly(client)
                }
            }, "compose-inspect-tcp-client").apply {
                isDaemon = true
                start()
            }
        } catch (_: Throwable) {
            clientSockets.remove(client)
            activeClients.decrementAndGet()
            closeQuietly(client)
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            closeQuietly(serverSocket)
            return
        }
        closeQuietly(serverSocket)
        for (client in clientSockets.toList()) {
            closeQuietly(client)
        }
        clientSockets.clear()
        acceptThread?.let { t ->
            if (t !== Thread.currentThread()) {
                try {
                    t.join(JOIN_TIMEOUT_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }
}

private class UnixDomainInspectServer(
    private val socketPath: Path,
    private val onRequestLine: (String) -> String?,
) : InspectServerHandle {
    override val transportName: String = "unix"
    override val endpoint: String = socketPath.toAbsolutePath().normalize().toString()
    private val running = AtomicBoolean(false)
    override val isRunning: Boolean get() = running.get()
    private val activeClients = AtomicInteger(0)
    private val clientChannels = Collections.newSetFromMap(ConcurrentHashMap<Closeable, Boolean>())
    private val serverChannel: ServerSocketChannel
    private var acceptThread: Thread? = null

    init {
        val normalized = socketPath.toAbsolutePath().normalize()
        normalized.parent?.let { Files.createDirectories(it) }
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(normalized)) {
                throw SecurityException("Refusing to replace symlink at Unix inspect socket path '$normalized'")
            }
            if (Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw IllegalArgumentException("Unix inspect socket path is a directory: '$normalized'")
            }
            if (Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw IllegalArgumentException("Refusing to replace regular file at Unix inspect socket path '$normalized'")
            }
            Files.delete(normalized)
        }
        val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        var bound = false
        try {
            channel.bind(UnixDomainSocketAddress.of(normalized), MAX_CLIENTS)
            bound = true
            applyOwnerOnlyPermissions(normalized)
        } catch (t: Throwable) {
            closeQuietly(channel)
            if (bound) {
                safeDeleteSocketFile(normalized)
            }
            throw t
        }
        serverChannel = channel
    }

    fun start() {
        running.set(true)
        acceptThread = Thread({
            try {
                while (running.get()) {
                    val client = try {
                        serverChannel.accept()
                    } catch (_: ClosedChannelException) {
                        break
                    } catch (_: Throwable) {
                        if (!running.get()) break
                        continue
                    }
                    dispatchClient(client)
                }
            } finally {
                running.set(false)
            }
        }, "compose-inspect-unix-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun dispatchClient(client: SocketChannel) {
        if (activeClients.incrementAndGet() > MAX_CLIENTS) {
            activeClients.decrementAndGet()
            try {
                val out = Channels.newOutputStream(client)
                out.write(overloadedErrorLine().toByteArray(StandardCharsets.UTF_8))
                out.write('\n'.code)
                out.flush()
            } catch (_: Throwable) {
                // Ignore shed failure.
            } finally {
                closeQuietly(client)
            }
            return
        }

        clientChannels.add(client)
        try {
            Thread({
                try {
                    serveStreamLoop(
                        input = Channels.newInputStream(client),
                        output = Channels.newOutputStream(client),
                        running = running,
                        onRequestLine = onRequestLine,
                        ignoreTimeout = false,
                    )
                } catch (_: Throwable) {
                    // Client closed or shutdown requested.
                } finally {
                    clientChannels.remove(client)
                    activeClients.decrementAndGet()
                    closeQuietly(client)
                }
            }, "compose-inspect-unix-client").apply {
                isDaemon = true
                start()
            }
        } catch (_: Throwable) {
            clientChannels.remove(client)
            activeClients.decrementAndGet()
            closeQuietly(client)
        }
    }

    override fun close() {
        val wasRunning = running.compareAndSet(true, false)
        closeQuietly(serverChannel)
        for (client in clientChannels.toList()) {
            closeQuietly(client)
        }
        clientChannels.clear()
        if (wasRunning) {
            acceptThread?.let { t ->
                if (t !== Thread.currentThread()) {
                    try {
                        t.join(JOIN_TIMEOUT_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
        }
        safeDeleteSocketFile(socketPath.toAbsolutePath().normalize())
    }

    private fun applyOwnerOnlyPermissions(path: Path) {
        if (!isWindowsHost()) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
        } else {
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            } catch (_: UnsupportedOperationException) {
                // Windows NTFS Unix domain sockets do not expose POSIX permissions.
            }
        }
    }

    private fun safeDeleteSocketFile(normalized: Path) {
        try {
            if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(normalized) &&
                !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)
            ) {
                Files.deleteIfExists(normalized)
            }
        } catch (_: Throwable) {
            // Ignore cleanup failure during close.
        }
    }
}

private fun closeQuietly(closeable: Closeable) {
    try {
        closeable.close()
    } catch (_: Throwable) {
        // Ignore close errors.
    }
}

private fun serveStreamLoop(
    input: InputStream,
    output: OutputStream,
    running: AtomicBoolean,
    onRequestLine: (String) -> String?,
    ignoreTimeout: Boolean,
) {
    val bufferedOut = BufferedOutputStream(output)
    val reader = BufferedBoundedLineReader(input, MAX_REQUEST_BYTES)
    while (running.get()) {
        val line = try {
            reader.nextLine()
        } catch (_: SocketTimeoutException) {
            if (ignoreTimeout) continue else break
        } catch (e: RequestLineTooLongException) {
            val err = errorResponse(
                id = JsonValue.JsonNull,
                code = ERR_INVALID_REQUEST,
                message = e.message ?: "request exceeds maximum size of $MAX_REQUEST_BYTES bytes",
            )
            bufferedOut.write(err.toByteArray(StandardCharsets.UTF_8))
            bufferedOut.write('\n'.code)
            bufferedOut.flush()
            break
        }
        if (line == null || !running.get()) break
        val reply = onRequestLine(line)
        if (reply != null) {
            bufferedOut.write(reply.toByteArray(StandardCharsets.UTF_8))
            bufferedOut.write('\n'.code)
            bufferedOut.flush()
        }
    }
}

private class RequestLineTooLongException(message: String) : RuntimeException(message)

private class BufferedBoundedLineReader(
    private val input: InputStream,
    private val maxBytes: Int,
) {
    private val chunk = ByteArray(IO_CHUNK_BYTES)
    private var pos = 0
    private var limit = 0
    private val out = ByteArrayOutputStream(256)
    private var sawAny = false

    fun nextLine(): String? {
        while (true) {
            if (pos >= limit) {
                val n = input.read(chunk)
                if (n < 0) {
                    if (!sawAny) return null
                    val line = out.toString(StandardCharsets.UTF_8.name())
                    out.reset()
                    sawAny = false
                    return line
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
                            resetOverflow()
                        }
                        out.write(chunk, segStart, len)
                    }
                    pos++
                    val line = out.toString(StandardCharsets.UTF_8.name())
                    out.reset()
                    sawAny = false
                    return line
                }
                if (b == '\r'.code.toByte()) {
                    val len = pos - segStart
                    if (len > 0) {
                        if (out.size() + len > maxBytes) {
                            resetOverflow()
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
                    resetOverflow()
                }
                out.write(chunk, segStart, len)
                sawAny = true
            }
        }
    }

    private fun resetOverflow(): Nothing {
        out.reset()
        sawAny = false
        throw RequestLineTooLongException("request exceeds maximum size of $maxBytes bytes")
    }
}

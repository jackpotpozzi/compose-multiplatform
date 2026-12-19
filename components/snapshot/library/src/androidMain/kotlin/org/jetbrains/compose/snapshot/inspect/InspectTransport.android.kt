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

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import java.io.BufferedInputStream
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
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import org.jetbrains.compose.snapshot.JsonValue

private const val MAX_ABSTRACT_SOCKET_NAME_BYTES: Int = 106
private const val CLIENT_SO_TIMEOUT_MS: Int = 500
private const val ACCEPT_JOIN_TIMEOUT_MS: Long = 1_500L
private const val CLIENT_JOIN_TIMEOUT_MS: Long = 500L
private const val ADB_SHELL_UID: Int = 2000
private const val ERR_INTERNAL: Int = -32603

private inline fun ignoreErrors(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
        // Best-effort cleanup.
    }
}

internal sealed class ParsedAndroidEndpoint {
    abstract val transportName: String

    data object Stdin : ParsedAndroidEndpoint() {
        override val transportName: String = "stdin"
    }

    data class AbstractUnix(val name: String) : ParsedAndroidEndpoint() {
        override val transportName: String = "unix-abstract"
    }

    data class LoopbackTcp(val hostLiteral: String, val isIpv6: Boolean, val port: Int) :
        ParsedAndroidEndpoint() {
        override val transportName: String = "tcp-loopback"
    }
}

internal fun parseAndroidInspectEndpoint(raw: String): ParsedAndroidEndpoint {
    require(raw.isNotEmpty()) { "inspect socket endpoint must not be empty" }
    require('\u0000' !in raw) { "inspect socket endpoint must not contain NUL bytes" }
    require(raw.none { it.isISOControl() }) {
        "inspect socket endpoint must not contain control characters"
    }
    require(raw.trim() == raw) {
        "inspect socket endpoint must not have leading or trailing whitespace"
    }

    if (raw == "stdin") {
        return ParsedAndroidEndpoint.Stdin
    }

    if (raw.startsWith("localabstract:")) {
        val name = raw.removePrefix("localabstract:")
        require(name.isNotEmpty()) { "localabstract: inspect socket name must not be empty" }
        val byteLen = name.toByteArray(StandardCharsets.UTF_8).size
        require(byteLen <= MAX_ABSTRACT_SOCKET_NAME_BYTES) {
            "localabstract: inspect socket name is $byteLen bytes, exceeding limit of $MAX_ABSTRACT_SOCKET_NAME_BYTES"
        }
        require(
            name.all { ch ->
                ch in 'a'..'z' ||
                    ch in 'A'..'Z' ||
                    ch in '0'..'9' ||
                    ch == '.' ||
                    ch == '_' ||
                    ch == ':' ||
                    ch == '-'
            }
        ) {
            "localabstract: inspect socket name '$name' may contain only ASCII letters, digits, '.', '_', ':', and '-'"
        }
        return ParsedAndroidEndpoint.AbstractUnix(name)
    }

    val tcp = parseLoopbackTcpEndpoint(raw)
        ?: throw IllegalArgumentException(
            "Android inspect socket requires a literal loopback address (127.0.0.1:<port>, [::1]:<port>, localabstract:<name>, or stdin), got '$raw'"
        )
    return ParsedAndroidEndpoint.LoopbackTcp(
        hostLiteral = tcp.host,
        isIpv6 = tcp.isIpv6,
        port = tcp.port,
    )
}

actual object PlatformInspectTransport {
    actual val defaultTransportName: String = "unix-abstract"

    actual fun createServer(
        endpoint: String,
        onRequestLine: (line: String) -> String?,
    ): InspectServerHandle {
        return when (val parsed = parseAndroidInspectEndpoint(endpoint)) {
            ParsedAndroidEndpoint.Stdin -> StdinInspectServerHandle(onRequestLine)
            is ParsedAndroidEndpoint.AbstractUnix ->
                LocalAbstractInspectServerHandle(parsed.name, onRequestLine)
            is ParsedAndroidEndpoint.LoopbackTcp ->
                LoopbackTcpInspectServerHandle(parsed, onRequestLine)
        }
    }
}

private class StdinInspectServerHandle(
    private val onRequestLine: (line: String) -> String?,
) : InspectServerHandle {
    override val endpoint: String = "stdin"
    override val transportName: String = "stdin"
    private val running = AtomicBoolean(true)
    override val isRunning: Boolean
        get() = running.get()

    private val worker =
        Thread({
            try {
                serveStream(
                    input = System.`in`,
                    output = System.out,
                    running = running,
                    onRequestLine = onRequestLine,
                    ignoreTimeouts = false,
                )
            } finally {
                running.set(false)
            }
        }, "compose-inspect-stdin").apply {
            isDaemon = true
            start()
        }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        worker.interrupt()
    }
}

private class LoopbackTcpInspectServerHandle(
    parsed: ParsedAndroidEndpoint.LoopbackTcp,
    private val onRequestLine: (line: String) -> String?,
) : InspectServerHandle {
    private val loopbackAddress: InetAddress =
        if (parsed.isIpv6) {
            InetAddress.getByAddress(
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
            )
        } else {
            InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        }

    private val serverSocket =
        ServerSocket().also { socket ->
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(loopbackAddress, parsed.port), MAX_CLIENTS)
            } catch (e: Exception) {
                ignoreErrors { socket.close() }
                throw e
            }
        }

    private val boundAddr: InetSocketAddress =
        (serverSocket.localSocketAddress as? InetSocketAddress)?.also { addr ->
            val rawIp = addr.address?.address
            val isStrictV4 =
                rawIp != null &&
                    rawIp.size == 4 &&
                    rawIp[0].toInt() == 127 &&
                    rawIp[1].toInt() == 0 &&
                    rawIp[2].toInt() == 0 &&
                    rawIp[3].toInt() == 1
            val isStrictV6 =
                rawIp != null &&
                    rawIp.size == 16 &&
                    rawIp.take(15).all { it.toInt() == 0 } &&
                    rawIp[15].toInt() == 1
            if (!isStrictV4 && !isStrictV6) {
                serverSocket.close()
                throw IllegalStateException(
                    "Bound inspect socket address $addr is not strict loopback; aborting"
                )
            }
        }
            ?: run {
                serverSocket.close()
                throw IllegalStateException("Failed to determine bound inspect socket address")
            }

    override val endpoint: String =
        if (parsed.isIpv6) "tcp://[::1]:${boundAddr.port}" else "tcp://127.0.0.1:${boundAddr.port}"
    override val transportName: String = parsed.transportName

    private val lifecycleLock = Any()
    private val running = AtomicBoolean(true)
    private val activeClients = AtomicInteger(0)
    private val clientId = AtomicInteger(0)
    private val openSockets: MutableSet<Closeable> =
        Collections.newSetFromMap(ConcurrentHashMap<Closeable, Boolean>())
    private val clientThreads: MutableSet<Thread> =
        Collections.newSetFromMap(ConcurrentHashMap<Thread, Boolean>())

    override val isRunning: Boolean
        get() = running.get() && !serverSocket.isClosed

    private val acceptThread =
        Thread({
            try {
                while (running.get()) {
                    val client: Socket =
                        try {
                            serverSocket.accept()
                        } catch (_: Exception) {
                            if (!running.get() || serverSocket.isClosed) break
                            continue
                        }
                    if (!running.get()) {
                        ignoreErrors { client.close() }
                        break
                    }
                    handleTcpClient(client)
                }
            } finally {
                running.set(false)
            }
        }, "compose-inspect-tcp-accept").apply {
            isDaemon = true
            start()
        }

    private fun handleTcpClient(client: Socket) {
        ignoreErrors { client.tcpNoDelay = true }
        ignoreErrors { client.soTimeout = CLIENT_SO_TIMEOUT_MS }

        synchronized(lifecycleLock) {
            if (!running.get()) {
                ignoreErrors { client.close() }
                return
            }
            val slot = activeClients.incrementAndGet()
            if (slot > MAX_CLIENTS) {
                activeClients.decrementAndGet()
                ignoreErrors {
                    writeJsonLine(client.getOutputStream(), overloadedErrorLine())
                }
                ignoreErrors { client.close() }
                return
            }
            openSockets.add(client)
            val id = clientId.incrementAndGet()
            val thread = Thread({
                try {
                    serveStream(
                        input = client.getInputStream(),
                        output = client.getOutputStream(),
                        running = running,
                        onRequestLine = onRequestLine,
                        ignoreTimeouts = true,
                    )
                    ignoreErrors { client.shutdownOutput() }
                } catch (_: Exception) {
                    // Client disconnected or server shutting down.
                } finally {
                    openSockets.remove(client)
                    clientThreads.remove(Thread.currentThread())
                    activeClients.decrementAndGet()
                    ignoreErrors { client.close() }
                }
            }, "compose-inspect-tcp-client-$id").apply {
                isDaemon = true
            }
            clientThreads.add(thread)
            thread.start()
        }
    }

    override fun close() {
        val socketsToClose: List<Closeable>
        val threadsToJoin: List<Thread>
        synchronized(lifecycleLock) {
            if (!running.compareAndSet(true, false)) return
            socketsToClose = openSockets.toList()
            openSockets.clear()
            threadsToJoin = clientThreads.toList()
        }
        ignoreErrors { serverSocket.close() }
        for (socket in socketsToClose) {
            ignoreErrors { socket.close() }
        }
        ignoreErrors { acceptThread.join(ACCEPT_JOIN_TIMEOUT_MS) }
        for (thread in threadsToJoin) {
            ignoreErrors { thread.join(CLIENT_JOIN_TIMEOUT_MS) }
        }
    }
}

private class LocalAbstractInspectServerHandle(
    private val socketName: String,
    private val onRequestLine: (line: String) -> String?,
) : InspectServerHandle {
    private val serverSocket = LocalServerSocket(socketName)

    override val endpoint: String = "localabstract:$socketName"
    override val transportName: String = "unix-abstract"

    private val lifecycleLock = Any()
    private val running = AtomicBoolean(true)
    private val activeClients = AtomicInteger(0)
    private val clientId = AtomicInteger(0)
    private val openSockets: MutableSet<LocalSocket> =
        Collections.newSetFromMap(ConcurrentHashMap<LocalSocket, Boolean>())
    private val clientThreads: MutableSet<Thread> =
        Collections.newSetFromMap(ConcurrentHashMap<Thread, Boolean>())

    override val isRunning: Boolean
        get() = running.get()

    private val acceptThread =
        Thread({
            try {
                while (running.get()) {
                    val client: LocalSocket =
                        try {
                            serverSocket.accept()
                        } catch (_: Exception) {
                            if (!running.get()) break
                            continue
                        }
                    if (!running.get()) {
                        ignoreErrors { client.close() }
                        break
                    }
                    handleLocalClient(client)
                }
            } finally {
                running.set(false)
            }
        }, "compose-inspect-abs-accept").apply {
            isDaemon = true
            start()
        }

    private fun handleLocalClient(client: LocalSocket) {
        val peerUid = try {
            client.peerCredentials?.uid
        } catch (_: Exception) {
            null
        }
        if (peerUid == null || (peerUid != Process.myUid() && peerUid != ADB_SHELL_UID && peerUid != 0)) {
            ignoreErrors { client.close() }
            return
        }

        ignoreErrors { client.soTimeout = CLIENT_SO_TIMEOUT_MS }

        synchronized(lifecycleLock) {
            if (!running.get()) {
                ignoreErrors { client.close() }
                return
            }
            val slot = activeClients.incrementAndGet()
            if (slot > MAX_CLIENTS) {
                activeClients.decrementAndGet()
                ignoreErrors {
                    writeJsonLine(client.outputStream, overloadedErrorLine())
                }
                ignoreErrors { client.close() }
                return
            }
            openSockets.add(client)
            val id = clientId.incrementAndGet()
            val thread = Thread({
                try {
                    serveStream(
                        input = client.inputStream,
                        output = client.outputStream,
                        running = running,
                        onRequestLine = onRequestLine,
                        ignoreTimeouts = true,
                    )
                    ignoreErrors { client.shutdownOutput() }
                } catch (_: Exception) {
                    // Client disconnected or server shutting down.
                } finally {
                    openSockets.remove(client)
                    clientThreads.remove(Thread.currentThread())
                    activeClients.decrementAndGet()
                    ignoreErrors { client.close() }
                }
            }, "compose-inspect-abs-client-$id").apply {
                isDaemon = true
            }
            clientThreads.add(thread)
            thread.start()
        }
    }

    override fun close() {
        val socketsToClose: List<LocalSocket>
        val threadsToJoin: List<Thread>
        synchronized(lifecycleLock) {
            if (!running.compareAndSet(true, false)) return
            socketsToClose = openSockets.toList()
            openSockets.clear()
            threadsToJoin = clientThreads.toList()
        }
        // Wake a potentially blocked LocalServerSocket.accept() via a dummy self-connect.
        ignoreErrors {
            LocalSocket().use { wake ->
                wake.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            }
        }
        ignoreErrors { serverSocket.close() }
        for (socket in socketsToClose) {
            ignoreErrors { socket.close() }
        }
        ignoreErrors { acceptThread.join(ACCEPT_JOIN_TIMEOUT_MS) }
        for (thread in threadsToJoin) {
            ignoreErrors { thread.join(CLIENT_JOIN_TIMEOUT_MS) }
        }
    }
}

private fun serveStream(
    input: InputStream,
    output: OutputStream,
    running: AtomicBoolean,
    onRequestLine: (line: String) -> String?,
    ignoreTimeouts: Boolean,
) {
    val bufferedIn = BufferedInputStream(input, 8192)
    val bufferedOut = BufferedOutputStream(output)
    val lineBuffer = ByteArrayOutputStream(1024)

    while (running.get()) {
        val b =
            try {
                bufferedIn.read()
            } catch (_: SocketTimeoutException) {
                if (ignoreTimeouts && running.get()) continue else break
            } catch (_: Exception) {
                break
            }

        if (b < 0) {
            if (lineBuffer.size() > 0) {
                dispatchLine(lineBuffer, bufferedOut, onRequestLine)
            }
            break
        }

        if (b == '\n'.code) {
            dispatchLine(lineBuffer, bufferedOut, onRequestLine)
        } else {
            val allowTrailingCr = b == '\r'.code && lineBuffer.size() == MAX_REQUEST_BYTES
            if (lineBuffer.size() > MAX_REQUEST_BYTES || (lineBuffer.size() == MAX_REQUEST_BYTES && !allowTrailingCr)) {
                lineBuffer.reset()
                writeJsonLine(
                    bufferedOut,
                    jsonRpcErrorLine(
                        ERR_INVALID_REQUEST,
                        "request line exceeds $MAX_REQUEST_BYTES byte limit",
                    ),
                )
                break
            }
            lineBuffer.write(b)
        }
    }
}

private fun dispatchLine(
    lineBuffer: ByteArrayOutputStream,
    output: OutputStream,
    onRequestLine: (line: String) -> String?,
) {
    val rawBytes = lineBuffer.toByteArray()
    lineBuffer.reset()
    val end = if (rawBytes.isNotEmpty() && rawBytes[rawBytes.size - 1] == '\r'.code.toByte()) {
        rawBytes.size - 1
    } else {
        rawBytes.size
    }
    if (end == 0) return

    val line = String(rawBytes, 0, end, StandardCharsets.UTF_8)
    if (line.isBlank()) return

    val reply =
        try {
            onRequestLine(line)
        } catch (_: Exception) {
            jsonRpcErrorLine(
                ERR_INTERNAL,
                "internal server error",
            )
        }
    if (reply != null) {
        writeJsonLine(output, reply)
    }
}

private fun writeJsonLine(output: OutputStream, line: String) {
    val bytes = line.toByteArray(StandardCharsets.UTF_8)
    output.write(bytes)
    if (bytes.isEmpty() || bytes[bytes.size - 1] != '\n'.code.toByte()) {
        output.write('\n'.code)
    }
    output.flush()
}

private fun jsonRpcErrorLine(code: Int, message: String): String =
    errorResponse(id = JsonValue.JsonNull, code = code, message = message)

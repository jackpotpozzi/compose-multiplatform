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

@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package org.jetbrains.compose.snapshot.inspect

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNIX
import platform.posix.EBADF
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.FD_CLOEXEC
import platform.posix.F_SETFD
import platform.posix.IPPROTO_TCP
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.POLLNVAL
import platform.posix.SOCK_STREAM
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_REUSEADDR
import platform.posix.SOL_SOCKET
import platform.posix.S_IFMT
import platform.posix.S_IFLNK
import platform.posix.S_IFSOCK
import platform.posix.accept
import platform.posix.bind
import platform.posix.chmod
import platform.posix.close as posixClose
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fflush
import platform.posix.fgetc
import platform.posix.fwrite
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.lstat
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.stat
import platform.posix.stdin
import platform.posix.stdout
import platform.posix.unlink
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker

private const val DARWIN_SUN_PATH_MAX = 103
private const val POLL_TIMEOUT_MS = 200
private const val IO_CHUNK_BYTES = 8192

private fun ignoreResult(@Suppress("UNUSED_PARAMETER") value: Any?) = Unit

@OptIn(ObsoleteWorkersApi::class)
private fun takeWorker(ref: AtomicReference<Worker?>): Worker? {
    while (true) {
        val cur = ref.load() ?: return null
        if (ref.compareAndSet(cur, null)) return cur
    }
}

private fun setCloseOnExec(fd: Int): Boolean = fcntl(fd, F_SETFD, FD_CLOEXEC) == 0

private fun setNoSigPipe(fd: Int): Boolean = memScoped {
    val one = alloc<IntVar>()
    one.value = 1
    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, sizeOf<IntVar>().convert()) == 0
}

actual object PlatformInspectTransport {
    actual val defaultTransportName: String = "unix"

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
            return AppleStdinInspectServer(onRequestLine).also { it.start() }
        }

        val tcp = parseLoopbackTcpEndpoint(trimmed)
        if (tcp != null) {
            return AppleTcpInspectServer(tcp, onRequestLine).also { it.start() }
        }

        validateUnixSocketPath(trimmed)
        return AppleUnixInspectServer(trimmed, onRequestLine).also { it.start() }
    }
}

@OptIn(ObsoleteWorkersApi::class)
private class AppleStdinInspectServer(
    private val onRequestLine: (String) -> String?,
) : InspectServerHandle {
    override val endpoint: String = "stdin"
    override val transportName: String = "stdin"
    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    override val isRunning: Boolean get() = running.load()
    private val workerRef = AtomicReference<Worker?>(null)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        running.store(true)
        val w = Worker.start(name = "compose-inspect-stdin")
        workerRef.store(w)
        val runningRef = running
        val handler = onRequestLine
        try {
            ignoreResult(
                w.execute(TransferMode.SAFE, { Pair(runningRef, handler) }) { (isActive, dispatch) ->
                    val lineBuf = AppleByteBuf(512)
                    while (isActive.load()) {
                        val ch = fgetc(stdin)
                        if (ch < 0) break
                        if (ch == '\r'.code) continue
                        if (ch == '\n'.code) {
                            val line = lineBuf.drain(MAX_REQUEST_BYTES)
                            if (!isActive.load()) break
                            val reply = dispatch(line)
                            if (reply != null) {
                                writeAppleStdoutLine(reply)
                            }
                        } else {
                            lineBuf.appendBounded(ch.toByte(), MAX_REQUEST_BYTES)
                        }
                    }
                    if (lineBuf.hasContent() && isActive.load()) {
                        val reply = dispatch(lineBuf.drain(MAX_REQUEST_BYTES))
                        if (reply != null) {
                            writeAppleStdoutLine(reply)
                        }
                    }
                    isActive.store(false)
                }
            )
        } catch (t: Throwable) {
            running.store(false)
            val old = takeWorker(workerRef)
            if (old != null) {
                ignoreResult(old.requestTermination(processScheduledJobs = false))
            }
            throw t
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.store(false)
        val w = takeWorker(workerRef)
        if (w != null) {
            ignoreResult(w.requestTermination(processScheduledJobs = false))
        }
    }
}

private fun writeAppleStdoutLine(line: String) {
    val bytes = (line + "\n").encodeToByteArray()
    bytes.usePinned { pinned ->
        fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), stdout)
    }
    fflush(stdout)
}

@OptIn(ObsoleteWorkersApi::class)
private class AppleUnixInspectServer(
    override val endpoint: String,
    private val onRequestLine: (String) -> String?,
) : InspectServerHandle {
    override val transportName: String = "unix"
    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    override val isRunning: Boolean get() = running.load()
    private val activeClients = AtomicInt(0)
    private val listenFd: Int
    private val boundDev: Long
    private val boundIno: Long
    private val acceptWorkerRef = AtomicReference<Worker?>(null)

    init {
        val pathBytes = endpoint.encodeToByteArray()
        require(pathBytes.size <= DARWIN_SUN_PATH_MAX) {
            "Unix inspect socket path exceeds Darwin SUN_PATH_MAX ($DARWIN_SUN_PATH_MAX bytes): '$endpoint'"
        }

        memScoped {
            val st = alloc<stat>()
            if (lstat(endpoint, st.ptr) == 0) {
                val fileType = st.st_mode.toInt() and S_IFMT.toInt()
                if (fileType == S_IFLNK.toInt()) {
                    throw IllegalStateException("Refusing to replace symlink at Unix inspect socket path '$endpoint'")
                }
                if (fileType != S_IFSOCK.toInt()) {
                    throw IllegalStateException("Refusing to replace non-socket file at '$endpoint'")
                }
                unlink(endpoint)
            }
        }

        val fd = socket(AF_UNIX, SOCK_STREAM, 0)
        if (fd < 0) {
            throw IllegalStateException("POSIX socket(AF_UNIX) failed (errno=$errno)")
        }
        var bound = false
        var hasIdentity = false
        var dev = 0L
        var ino = 0L
        try {
            if (!setCloseOnExec(fd)) {
                throw IllegalStateException("fcntl(FD_CLOEXEC) failed for '$endpoint' (errno=$errno)")
            }
            // Darwin sockaddr_un: sun_len (1 byte), sun_family (1 byte), sun_path[104]
            val addrLen = 2 + pathBytes.size + 1
            val addr = ByteArray(106)
            addr[0] = addrLen.toByte()
            addr[1] = AF_UNIX.toByte()
            pathBytes.copyInto(addr, destinationOffset = 2)
            val rc = addr.usePinned { pinned ->
                bind(fd, pinned.addressOf(0).reinterpret<sockaddr>(), addrLen.convert())
            }
            if (rc != 0) {
                throw IllegalStateException("POSIX bind('$endpoint') failed (errno=$errno)")
            }
            bound = true
            memScoped {
                val st = alloc<stat>()
                if (lstat(endpoint, st.ptr) != 0) {
                    throw IllegalStateException("POSIX lstat('$endpoint') after bind failed (errno=$errno)")
                }
                val fileType = st.st_mode.toInt() and S_IFMT.toInt()
                if (fileType != S_IFSOCK.toInt()) {
                    throw IllegalStateException("Bound path '$endpoint' is not a Unix domain socket")
                }
                dev = st.st_dev.toLong()
                ino = st.st_ino.toLong()
                hasIdentity = true
            }
            if (chmod(endpoint, 0x180.convert()) != 0) { // 0600 owner rw only
                throw IllegalStateException("chmod 0600 failed for '$endpoint' (errno=$errno)")
            }
            if (listen(fd, MAX_CLIENTS) != 0) {
                throw IllegalStateException("POSIX listen('$endpoint') failed (errno=$errno)")
            }
        } catch (t: Throwable) {
            posixClose(fd)
            if (bound && hasIdentity) {
                safeUnlinkBoundSocket(endpoint, dev, ino)
            }
            throw t
        }
        listenFd = fd
        boundDev = dev
        boundIno = ino
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        running.store(true)
        val worker = Worker.start(name = "compose-inspect-unix-accept")
        acceptWorkerRef.store(worker)
        val ctx = AppleAcceptCtx(listenFd, running, activeClients, onRequestLine)
        try {
            ignoreResult(worker.execute(TransferMode.SAFE, { ctx }) { runAppleAcceptLoop(it) })
        } catch (t: Throwable) {
            running.store(false)
            val old = takeWorker(acceptWorkerRef)
            if (old != null) {
                ignoreResult(old.requestTermination(processScheduledJobs = false))
            }
            if (closed.compareAndSet(false, true)) {
                posixClose(listenFd)
                safeUnlinkBoundSocket(endpoint, boundDev, boundIno)
            }
            throw t
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.store(false)
        // Stop and await acceptWorker BEFORE closing listenFd to avoid FD-reuse races.
        val w = takeWorker(acceptWorkerRef)
        if (w != null) {
            w.requestTermination(processScheduledJobs = true).result
        }
        posixClose(listenFd)
        safeUnlinkBoundSocket(endpoint, boundDev, boundIno)
    }
}

@OptIn(ObsoleteWorkersApi::class)
private class AppleTcpInspectServer(
    requested: LoopbackTcpEndpoint,
    private val onRequestLine: (String) -> String?,
) : InspectServerHandle {
    override val transportName: String = "tcp-loopback"
    override val endpoint: String
    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    override val isRunning: Boolean get() = running.load()
    private val activeClients = AtomicInt(0)
    private val listenFd: Int
    private val acceptWorkerRef = AtomicReference<Worker?>(null)

    init {
        val family = if (requested.isIpv6) AF_INET6 else AF_INET
        val fd = socket(family, SOCK_STREAM, IPPROTO_TCP)
        if (fd < 0) {
            throw IllegalStateException("POSIX socket() failed for ${requested.display} (errno=$errno)")
        }
        val actualPort = try {
            if (!setCloseOnExec(fd)) {
                throw IllegalStateException("fcntl(FD_CLOEXEC) failed for ${requested.display} (errno=$errno)")
            }
            memScoped {
                val reuse = alloc<IntVar>()
                reuse.value = 1
                setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, reuse.ptr, sizeOf<IntVar>().convert())

                val addr = if (requested.isIpv6) {
                    // Darwin sockaddr_in6: sin6_len=28, sin6_family=AF_INET6, port BE, ..., ::1
                    ByteArray(28).also { buf ->
                        buf[0] = 28
                        buf[1] = AF_INET6.toByte()
                        buf[2] = ((requested.port ushr 8) and 0xFF).toByte()
                        buf[3] = (requested.port and 0xFF).toByte()
                        buf[23] = 1
                    }
                } else {
                    // Darwin sockaddr_in: sin_len=16, sin_family=AF_INET, port BE, 127.0.0.1
                    ByteArray(16).also { buf ->
                        buf[0] = 16
                        buf[1] = AF_INET.toByte()
                        buf[2] = ((requested.port ushr 8) and 0xFF).toByte()
                        buf[3] = (requested.port and 0xFF).toByte()
                        buf[4] = 127
                        buf[5] = 0
                        buf[6] = 0
                        buf[7] = 1
                    }
                }

                val bindRc = addr.usePinned { pinned ->
                    bind(fd, pinned.addressOf(0).reinterpret<sockaddr>(), addr.size.convert())
                }
                if (bindRc != 0) {
                    throw IllegalStateException("POSIX bind(${requested.display}) failed (errno=$errno)")
                }
                if (listen(fd, MAX_CLIENTS) != 0) {
                    throw IllegalStateException("POSIX listen(${requested.display}) failed (errno=$errno)")
                }
                val outAddr = ByteArray(addr.size)
                val lenVar = alloc<socklen_tVar>()
                lenVar.value = outAddr.size.convert()
                val gnRc = outAddr.usePinned { pinned ->
                    getsockname(fd, pinned.addressOf(0).reinterpret<sockaddr>(), lenVar.ptr)
                }
                if (gnRc != 0) {
                    throw IllegalStateException("POSIX getsockname(${requested.display}) failed (errno=$errno)")
                }
                ((outAddr[2].toInt() and 0xFF) shl 8) or (outAddr[3].toInt() and 0xFF)
            }
        } catch (t: Throwable) {
            posixClose(fd)
            throw t
        }
        listenFd = fd
        endpoint = if (requested.isIpv6) "[::1]:$actualPort" else "127.0.0.1:$actualPort"
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        running.store(true)
        val worker = Worker.start(name = "compose-inspect-tcp-accept")
        acceptWorkerRef.store(worker)
        val ctx = AppleAcceptCtx(listenFd, running, activeClients, onRequestLine)
        try {
            ignoreResult(worker.execute(TransferMode.SAFE, { ctx }) { runAppleAcceptLoop(it) })
        } catch (t: Throwable) {
            running.store(false)
            val old = takeWorker(acceptWorkerRef)
            if (old != null) {
                ignoreResult(old.requestTermination(processScheduledJobs = false))
            }
            if (closed.compareAndSet(false, true)) {
                posixClose(listenFd)
            }
            throw t
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.store(false)
        // Stop and await acceptWorker BEFORE closing listenFd to avoid FD-reuse races.
        val w = takeWorker(acceptWorkerRef)
        if (w != null) {
            w.requestTermination(processScheduledJobs = true).result
        }
        posixClose(listenFd)
    }
}

private fun safeUnlinkBoundSocket(path: String, expectedDev: Long, expectedIno: Long) {
    memScoped {
        val st = alloc<stat>()
        if (lstat(path, st.ptr) == 0) {
            val fileType = st.st_mode.toInt() and S_IFMT.toInt()
            if (fileType == S_IFSOCK.toInt() &&
                st.st_dev.toLong() == expectedDev &&
                st.st_ino.toLong() == expectedIno
            ) {
                unlink(path)
            }
        }
    }
}

private class AppleAcceptCtx(
    val listenFd: Int,
    val running: AtomicBoolean,
    val activeClients: AtomicInt,
    val handler: (String) -> String?,
)

private class AppleClientCtx(
    val clientFd: Int,
    val running: AtomicBoolean,
    val activeClients: AtomicInt,
    val handler: (String) -> String?,
    @OptIn(ObsoleteWorkersApi::class)
    val selfWorker: Worker,
)

@OptIn(ObsoleteWorkersApi::class)
private fun runAppleAcceptLoop(ctx: AppleAcceptCtx) {
    try {
        memScoped {
            val pfd = alloc<pollfd>()
            pfd.fd = ctx.listenFd
            pfd.events = POLLIN.convert()
            while (ctx.running.load()) {
                pfd.revents = 0
                val ready = poll(pfd.ptr, 1u, POLL_TIMEOUT_MS)
                if (ready < 0) {
                    val err = errno
                    if (err == EINTR) continue
                    if (err == EBADF || err == EINVAL) break
                    break
                }
                if (ready == 0) continue

                val revents = pfd.revents.toInt()
                if ((revents and POLLNVAL) != 0 || (revents and POLLERR) != 0) break
                if ((revents and POLLIN) == 0) continue

                val clientFd = accept(ctx.listenFd, null, null)
                if (clientFd < 0) {
                    val err = errno
                    if (err == EINTR) continue
                    if (err == EBADF || err == EINVAL) break
                    if (!ctx.running.load()) break
                    continue
                }
                if (!setNoSigPipe(clientFd) || !setCloseOnExec(clientFd)) {
                    posixClose(clientFd)
                    continue
                }
                if (!ctx.running.load()) {
                    posixClose(clientFd)
                    break
                }

                if (ctx.activeClients.addAndFetch(1) > MAX_CLIENTS) {
                    ignoreResult(ctx.activeClients.addAndFetch(-1))
                    ignoreResult(sendAllPosixApple(clientFd, overloadedErrorLine() + "\n"))
                    posixClose(clientFd)
                    continue
                }

                var clientWorker: Worker? = null
                try {
                    val worker = Worker.start(name = "compose-inspect-client")
                    clientWorker = worker
                    val clientCtx = AppleClientCtx(clientFd, ctx.running, ctx.activeClients, ctx.handler, worker)
                    ignoreResult(
                        worker.execute(TransferMode.SAFE, { clientCtx }) { c ->
                            try {
                                serveAppleClient(c.clientFd, c.running, c.handler)
                            } finally {
                                posixClose(c.clientFd)
                                ignoreResult(c.activeClients.addAndFetch(-1))
                                ignoreResult(c.selfWorker.requestTermination(processScheduledJobs = false))
                            }
                        }
                    )
                } catch (_: Throwable) {
                    val cw = clientWorker
                    if (cw != null) {
                        ignoreResult(cw.requestTermination(processScheduledJobs = false))
                    }
                    posixClose(clientFd)
                    ignoreResult(ctx.activeClients.addAndFetch(-1))
                }
            }
        }
    } finally {
        ctx.running.store(false)
    }
}

private fun serveAppleClient(fd: Int, running: AtomicBoolean, handler: (String) -> String?) {
    val chunk = ByteArray(IO_CHUNK_BYTES)
    val lineBuf = AppleByteBuf(512)
    memScoped {
        val pfd = alloc<pollfd>()
        pfd.fd = fd
        pfd.events = POLLIN.convert()
        while (running.load()) {
            pfd.revents = 0
            val ready = poll(pfd.ptr, 1u, POLL_TIMEOUT_MS)
            if (ready < 0) {
                val err = errno
                if (err == EINTR) continue
                return
            }
            if (ready == 0) continue

            val revents = pfd.revents.toInt()
            if ((revents and POLLNVAL) != 0) return
            if ((revents and (POLLIN or POLLERR or POLLHUP)) == 0) continue

            val n = chunk.usePinned { pinned ->
                recv(fd, pinned.addressOf(0), chunk.size.convert(), 0).toInt()
            }
            if (n < 0) {
                if (errno == EINTR) continue
                return
            }
            if (n == 0) return

            for (i in 0 until n) {
                val b = chunk[i]
                if (b == '\r'.code.toByte()) continue
                if (b == '\n'.code.toByte()) {
                    val line = lineBuf.drain(MAX_REQUEST_BYTES)
                    if (!running.load()) return
                    val reply = handler(line)
                    if (reply != null) {
                        if (!sendAllPosixApple(fd, reply + "\n")) return
                    }
                } else {
                    lineBuf.appendBounded(b, MAX_REQUEST_BYTES)
                }
            }
        }
    }
}

private fun sendAllPosixApple(fd: Int, text: String): Boolean {
    val bytes = text.encodeToByteArray()
    var offset = 0
    while (offset < bytes.size) {
        val sent = bytes.usePinned { pinned ->
            send(fd, pinned.addressOf(offset), (bytes.size - offset).convert(), 0).toInt()
        }
        if (sent < 0) {
            if (errno == EINTR) continue
            return false
        }
        if (sent == 0) return false
        offset += sent
    }
    return true
}

private class AppleByteBuf(initialCapacity: Int) {
    private var buf = ByteArray(initialCapacity)
    private var size = 0
    private var overflowed = false

    fun hasContent(): Boolean = size > 0 || overflowed

    fun appendBounded(byte: Byte, maxBytes: Int) {
        if (overflowed) return
        if (size >= maxBytes) {
            overflowed = true
            return
        }
        if (size == buf.size) {
            buf = buf.copyOf(buf.size * 2)
        }
        buf[size++] = byte
    }

    fun drain(maxBytes: Int): String {
        val wasOverflowed = overflowed
        val count = size
        size = 0
        overflowed = false
        if (wasOverflowed) return "x".repeat(maxBytes + 1)
        return buf.decodeToString(0, count)
    }
}

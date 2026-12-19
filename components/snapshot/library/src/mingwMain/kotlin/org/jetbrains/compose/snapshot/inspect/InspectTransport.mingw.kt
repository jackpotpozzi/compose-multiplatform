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
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.posix.AF_INET6
import platform.posix.INVALID_SOCKET
import platform.posix.SOCKET
import platform.posix.fflush
import platform.posix.fgetc
import platform.posix.fwrite
import platform.posix.init_sockets
import platform.posix.sockaddr
import platform.posix.stdin
import platform.posix.stdout
import platform.windows.ACCESS_ALLOWED_ACE
import platform.windows.ACL
import platform.windows.ACL_REVISION
import platform.windows.AddAccessAllowedAce
import platform.windows.AF_INET
import platform.windows.CancelIoEx
import platform.windows.CloseHandle
import platform.windows.ConnectNamedPipe
import platform.windows.CreateEventW
import platform.windows.CreateNamedPipeW
import platform.windows.DisconnectNamedPipe
import platform.windows.DWORDVar
import platform.windows.ERROR_BROKEN_PIPE
import platform.windows.ERROR_INSUFFICIENT_BUFFER
import platform.windows.ERROR_IO_PENDING
import platform.windows.ERROR_NO_DATA
import platform.windows.ERROR_PIPE_CONNECTED
import platform.windows.FILE_ALL_ACCESS
import platform.windows.FILE_FLAG_FIRST_PIPE_INSTANCE
import platform.windows.FILE_FLAG_OVERLAPPED
import platform.windows.GetCurrentProcess
import platform.windows.GetLastError
import platform.windows.GetLengthSid
import platform.windows.GetOverlappedResult
import platform.windows.GetTokenInformation
import platform.windows.HANDLE
import platform.windows.HANDLEVar
import platform.windows.INFINITE
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.IPPROTO_TCP
import platform.windows.InitializeAcl
import platform.windows.InitializeSecurityDescriptor
import platform.windows.OpenProcessToken
import platform.windows.OVERLAPPED
import platform.windows.PIPE_ACCESS_DUPLEX
import platform.windows.PIPE_READMODE_BYTE
import platform.windows.PIPE_TYPE_BYTE
import platform.windows.PIPE_WAIT
import platform.windows.ReadFile
import platform.windows.ResetEvent
import platform.windows.SECURITY_ATTRIBUTES
import platform.windows.SECURITY_DESCRIPTOR
import platform.windows.SOCK_STREAM
import platform.windows.SetEvent
import platform.windows.SetSecurityDescriptorControl
import platform.windows.SetSecurityDescriptorDacl
import platform.windows.SetSecurityDescriptorOwner
import platform.windows.Sleep
import platform.windows.TOKEN_QUERY
import platform.windows.TOKEN_USER
import platform.windows.TokenUser
import platform.windows.WAIT_OBJECT_0
import platform.windows.WaitForMultipleObjects
import platform.windows.WriteFile
import platform.windows.accept
import platform.windows.bind
import platform.windows.closesocket
import platform.windows.getsockname
import platform.windows.listen
import platform.windows.recv
import platform.windows.send
import platform.windows.socket
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker

// Explicit Win32 constants matching Rune's security hardening.
private const val PIPE_REJECT_REMOTE_CLIENTS_VAL: UInt = 0x00000008u
private const val SE_DACL_PROTECTED_VAL: UShort = 0x1000u
private const val SECURITY_DESCRIPTOR_REVISION_VAL: UInt = 1u
private const val PIPE_BUF_BYTES: UInt = 64u * 1024u
private const val MAX_PIPE_INSTANCES: UInt = (MAX_CLIENTS + 4).toUInt()
private const val IO_CHUNK_BYTES: Int = 8192

private const val WSA_UNINIT = 0
private const val WSA_INIT = 1
private const val WSA_READY = 2
private val wsaState = AtomicInt(WSA_UNINIT)

private fun ignoreResult(@Suppress("UNUSED_PARAMETER") value: Any?) = Unit

@OptIn(ObsoleteWorkersApi::class)
private fun takeWorker(ref: AtomicReference<Worker?>): Worker? {
    while (true) {
        val cur = ref.load() ?: return null
        if (ref.compareAndSet(cur, null)) return cur
    }
}

actual object PlatformInspectTransport {
    actual val defaultTransportName: String = "windows-named-pipe"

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
            return MingwStdinInspectServer(onRequestLine).also { it.start() }
        }

        val tcp = parseLoopbackTcpEndpoint(trimmed)
        if (tcp != null) {
            return MingwLoopbackTcpInspectServer(tcp, onRequestLine).also { it.start() }
        }

        val canonicalPipe = normalizeWindowsPipeName(trimmed)
        return Win32NamedPipeInspectServer(canonicalPipe, onRequestLine).also { it.start() }
    }
}

private fun ensureWinsockStarted() {
    while (true) {
        when (wsaState.load()) {
            WSA_READY -> return
            WSA_UNINIT -> {
                if (wsaState.compareAndSet(WSA_UNINIT, WSA_INIT)) {
                    val rc = init_sockets()
                    if (rc != 0) {
                        wsaState.store(WSA_UNINIT)
                        throw IllegalStateException("WSAStartup failed with code $rc")
                    }
                    wsaState.store(WSA_READY)
                    return
                }
            }
            WSA_INIT -> Sleep(1u)
        }
    }
}

@OptIn(ObsoleteWorkersApi::class)
private class MingwStdinInspectServer(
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
                    val lineBuf = ByteArrayList(512)
                    while (isActive.load()) {
                        val ch = fgetc(stdin)
                        if (ch < 0) break
                        if (ch == '\r'.code) continue
                        if (ch == '\n'.code) {
                            val line = lineBuf.drainToRequestString(MAX_REQUEST_BYTES)
                            if (!isActive.load()) break
                            val reply = dispatch(line)
                            if (reply != null) {
                                writeStdoutLine(reply)
                            }
                        } else {
                            lineBuf.appendBounded(ch.toByte(), MAX_REQUEST_BYTES)
                        }
                    }
                    if (lineBuf.hasContent() && isActive.load()) {
                        val reply = dispatch(lineBuf.drainToRequestString(MAX_REQUEST_BYTES))
                        if (reply != null) {
                            writeStdoutLine(reply)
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

private fun writeStdoutLine(line: String) {
    val bytes = (line + "\n").encodeToByteArray()
    bytes.usePinned { pinned ->
        fwrite(pinned.addressOf(0), 1u, bytes.size.toULong(), stdout)
    }
    fflush(stdout)
}

/**
 * Same-user explicit-DACL Windows Named Pipe server (`\\.\pipe\<name>`).
 *
 * Mirrors Rune's Win32 hardening:
 * - Protected single-ACE DACL granting `FILE_ALL_ACCESS` solely to the current process token user SID.
 * - Explicit owner = `TokenUser` SID, non-inheritable handle (`bInheritHandle = FALSE`).
 * - `PIPE_REJECT_REMOTE_CLIENTS` on every instance to block SMB/network clients.
 * - `FILE_FLAG_FIRST_PIPE_INSTANCE` on the initial bind instance to prevent hijacking.
 * - Overlapped I/O cancelled deterministically via manual-reset `stopEvent` + `CancelIoEx`.
 */
@OptIn(ObsoleteWorkersApi::class)
private class Win32NamedPipeInspectServer(
    override val endpoint: String,
    private val onRequestLine: (String) -> String?,
) : InspectServerHandle {
    override val transportName: String = "windows-named-pipe"
    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    override val isRunning: Boolean get() = running.load()
    private val activeClients = AtomicInt(0)
    private val stopEventUsers = AtomicInt(1) // 1 for the handle itself; +1 per active worker using stopEvent.
    private val stopEvent: HANDLE
    private val acceptWorkerRef = AtomicReference<Worker?>(null)
    private val initialPipe: HANDLE

    init {
        val evt = CreateEventW(null, 1, 0, null)
            ?: throw IllegalStateException("CreateEventW failed (Win32 error ${GetLastError()})")
        stopEvent = evt
        val first = try {
            createSecuredPipeInstance(endpoint, firstInstance = true)
        } catch (t: Throwable) {
            CloseHandle(stopEvent)
            throw t
        }
        initialPipe = first
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        running.store(true)
        ignoreResult(stopEventUsers.addAndFetch(1))
        val pipeName = endpoint
        val firstPipe = initialPipe
        val stopEvt = stopEvent
        val stopUsersRef = stopEventUsers
        val runningRef = running
        val activeRef = activeClients
        val handler = onRequestLine
        val worker = Worker.start(name = "compose-inspect-pipe-accept")
        acceptWorkerRef.store(worker)

        try {
            ignoreResult(
                worker.execute(TransferMode.SAFE, {
                    PipeAcceptCtx(pipeName, firstPipe, stopEvt, stopUsersRef, runningRef, activeRef, handler)
                }) { ctx ->
                    var nextPipe: HANDLE? = ctx.initialPipe
                    try {
                        while (ctx.running.load()) {
                            val pipe: HANDLE = if (nextPipe != null) {
                                nextPipe
                            } else {
                                try {
                                    createSecuredPipeInstance(ctx.pipeName, firstInstance = false)
                                } catch (_: Throwable) {
                                    break
                                }
                            }
                            nextPipe = null

                            val connected = waitForPipeClient(pipe, ctx.stopEvent)
                            if (!connected || !ctx.running.load()) {
                                CloseHandle(pipe)
                                break
                            }

                            // Pre-create next listener immediately so clients don't hit a zero-instance gap.
                            nextPipe = try {
                                createSecuredPipeInstance(ctx.pipeName, firstInstance = false)
                            } catch (_: Throwable) {
                                null
                            }

                            if (ctx.activeClients.addAndFetch(1) > MAX_CLIENTS) {
                                ignoreResult(ctx.activeClients.addAndFetch(-1))
                                writePipeOverlappedTemp(pipe, overloadedErrorLine() + "\n", ctx.stopEvent)
                                DisconnectNamedPipe(pipe)
                                CloseHandle(pipe)
                                continue
                            }

                            ignoreResult(ctx.stopEventUsers.addAndFetch(1))
                            var clientWorker: Worker? = null
                            try {
                                val cWorker = Worker.start(name = "compose-inspect-pipe-client")
                                clientWorker = cWorker
                                val clientCtx = PipeClientCtx(
                                    pipe = pipe,
                                    stopEvent = ctx.stopEvent,
                                    stopEventUsers = ctx.stopEventUsers,
                                    running = ctx.running,
                                    activeClients = ctx.activeClients,
                                    handler = ctx.handler,
                                    selfWorker = cWorker,
                                )
                                ignoreResult(
                                    cWorker.execute(TransferMode.SAFE, { clientCtx }) { c ->
                                        try {
                                            servePipeClient(c.pipe, c.stopEvent, c.running, c.handler)
                                        } finally {
                                            DisconnectNamedPipe(c.pipe)
                                            CloseHandle(c.pipe)
                                            ignoreResult(c.activeClients.addAndFetch(-1))
                                            if (c.stopEventUsers.addAndFetch(-1) == 0) {
                                                CloseHandle(c.stopEvent)
                                            }
                                            ignoreResult(c.selfWorker.requestTermination(processScheduledJobs = false))
                                        }
                                    }
                                )
                            } catch (_: Throwable) {
                                clientWorker?.let { ignoreResult(it.requestTermination(processScheduledJobs = false)) }
                                DisconnectNamedPipe(pipe)
                                CloseHandle(pipe)
                                ignoreResult(ctx.activeClients.addAndFetch(-1))
                                if (ctx.stopEventUsers.addAndFetch(-1) == 0) {
                                    CloseHandle(ctx.stopEvent)
                                }
                            }
                        }
                    } finally {
                        nextPipe?.let { CloseHandle(it) }
                        ctx.running.store(false)
                        if (ctx.stopEventUsers.addAndFetch(-1) == 0) {
                            CloseHandle(ctx.stopEvent)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            running.store(false)
            val old = takeWorker(acceptWorkerRef)
            if (old != null) {
                ignoreResult(old.requestTermination(processScheduledJobs = false))
            }
            // Undo worker's stopEvent ref; if close() hasn't run, close initialPipe & handle's ref too.
            if (stopEventUsers.addAndFetch(-1) == 0) {
                CloseHandle(stopEvent)
            }
            if (closed.compareAndSet(false, true)) {
                CloseHandle(initialPipe)
                if (stopEventUsers.addAndFetch(-1) == 0) {
                    CloseHandle(stopEvent)
                }
            }
            throw t
        }
    }

    override fun close() {
        running.store(false)
        if (closed.compareAndSet(false, true)) {
            SetEvent(stopEvent)
            val w = takeWorker(acceptWorkerRef)
            if (w != null) {
                w.requestTermination(processScheduledJobs = true).result
            } else {
                CloseHandle(initialPipe)
            }
            if (stopEventUsers.addAndFetch(-1) == 0) {
                CloseHandle(stopEvent)
            }
        }
    }
}

private class PipeAcceptCtx(
    val pipeName: String,
    val initialPipe: HANDLE,
    val stopEvent: HANDLE,
    val stopEventUsers: AtomicInt,
    val running: AtomicBoolean,
    val activeClients: AtomicInt,
    val handler: (String) -> String?,
)

private class PipeClientCtx(
    val pipe: HANDLE,
    val stopEvent: HANDLE,
    val stopEventUsers: AtomicInt,
    val running: AtomicBoolean,
    val activeClients: AtomicInt,
    val handler: (String) -> String?,
    @OptIn(ObsoleteWorkersApi::class)
    val selfWorker: Worker,
)

private fun createSecuredPipeInstance(pipeName: String, firstInstance: Boolean): HANDLE = memScoped {
    val tokenHandleVar = alloc<HANDLEVar>()
    if (OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY.toUInt(), tokenHandleVar.ptr) == 0) {
        throw IllegalStateException("OpenProcessToken failed (Win32 error ${GetLastError()})")
    }
    val token = tokenHandleVar.value
        ?: throw IllegalStateException("OpenProcessToken returned null token")
    try {
        val neededVar = alloc<DWORDVar>()
        val probe = GetTokenInformation(token, TokenUser, null, 0u, neededVar.ptr)
        val probeErr = GetLastError()
        if (probe == 0 && (probeErr != ERROR_INSUFFICIENT_BUFFER.toUInt() || neededVar.value == 0u)) {
            throw IllegalStateException("GetTokenInformation size query failed (Win32 error $probeErr)")
        }

        val tokenBufBytes = neededVar.value.toInt().coerceAtLeast(sizeOf<TOKEN_USER>().toInt())
        val tokenWords = (tokenBufBytes + 7) / 8
        val tokenBuf = allocArray<ULongVar>(tokenWords)
        if (GetTokenInformation(token, TokenUser, tokenBuf, (tokenWords * 8).toUInt(), neededVar.ptr) == 0) {
            throw IllegalStateException("GetTokenInformation(TokenUser) failed (Win32 error ${GetLastError()})")
        }
        val userSid = tokenBuf.reinterpret<TOKEN_USER>().pointed.User.Sid
            ?: throw IllegalStateException("Process token returned null user SID")
        val sidLen = GetLengthSid(userSid)
        if (sidLen == 0u) {
            throw IllegalStateException("Process token user SID has zero length")
        }

        val aclSizeRaw = sizeOf<ACL>().toUInt() +
            (sizeOf<ACCESS_ALLOWED_ACE>().toUInt() - sizeOf<DWORDVar>().toUInt()) +
            sidLen
        val aclSize = ((aclSizeRaw + 3u) and 3u.inv())
        val aclWords = (aclSize.toInt() + 3) / 4
        val aclBuf = allocArray<UIntVar>(aclWords)
        val aclPtr = aclBuf.reinterpret<ACL>()

        if (InitializeAcl(aclPtr, aclSize, ACL_REVISION.toUInt()) == 0) {
            throw IllegalStateException("InitializeAcl failed (Win32 error ${GetLastError()})")
        }
        if (AddAccessAllowedAce(aclPtr, ACL_REVISION.toUInt(), FILE_ALL_ACCESS.toUInt(), userSid) == 0) {
            throw IllegalStateException("AddAccessAllowedAce failed (Win32 error ${GetLastError()})")
        }

        val sd = alloc<SECURITY_DESCRIPTOR>()
        if (InitializeSecurityDescriptor(sd.ptr, SECURITY_DESCRIPTOR_REVISION_VAL) == 0) {
            throw IllegalStateException("InitializeSecurityDescriptor failed (Win32 error ${GetLastError()})")
        }
        if (SetSecurityDescriptorControl(sd.ptr, SE_DACL_PROTECTED_VAL, SE_DACL_PROTECTED_VAL) == 0) {
            throw IllegalStateException("SetSecurityDescriptorControl failed (Win32 error ${GetLastError()})")
        }
        if (SetSecurityDescriptorOwner(sd.ptr, userSid, 0) == 0) {
            throw IllegalStateException("SetSecurityDescriptorOwner failed (Win32 error ${GetLastError()})")
        }
        if (SetSecurityDescriptorDacl(sd.ptr, 1, aclPtr, 0) == 0) {
            throw IllegalStateException("SetSecurityDescriptorDacl failed (Win32 error ${GetLastError()})")
        }

        val sa = alloc<SECURITY_ATTRIBUTES>()
        sa.nLength = sizeOf<SECURITY_ATTRIBUTES>().toUInt()
        sa.lpSecurityDescriptor = sd.ptr
        sa.bInheritHandle = 0

        var openMode = PIPE_ACCESS_DUPLEX.toUInt() or FILE_FLAG_OVERLAPPED.toUInt()
        if (firstInstance) {
            openMode = openMode or FILE_FLAG_FIRST_PIPE_INSTANCE.toUInt()
        }
        val pipeMode = PIPE_TYPE_BYTE.toUInt() or
            PIPE_READMODE_BYTE.toUInt() or
            PIPE_WAIT.toUInt() or
            PIPE_REJECT_REMOTE_CLIENTS_VAL

        val handle = CreateNamedPipeW(
            pipeName.wcstr.ptr,
            openMode,
            pipeMode,
            MAX_PIPE_INSTANCES,
            PIPE_BUF_BYTES,
            PIPE_BUF_BYTES,
            0u,
            sa.ptr,
        )
        if (handle == null || handle == INVALID_HANDLE_VALUE) {
            throw IllegalStateException("CreateNamedPipeW('$pipeName') failed (Win32 error ${GetLastError()})")
        }
        handle
    } finally {
        CloseHandle(token)
    }
}

private fun waitForPipeClient(pipe: HANDLE, stopEvent: HANDLE): Boolean = memScoped {
    val ioEvent = CreateEventW(null, 1, 0, null) ?: return false
    try {
        val ov = alloc<OVERLAPPED>()
        ov.hEvent = ioEvent
        val rc = ConnectNamedPipe(pipe, ov.ptr)
        if (rc != 0) return true
        val err = GetLastError()
        if (err == ERROR_PIPE_CONNECTED.toUInt()) return true
        if (err != ERROR_IO_PENDING.toUInt()) return false

        val handles = allocArray<HANDLEVar>(2)
        handles[0] = ioEvent
        handles[1] = stopEvent
        val wait = WaitForMultipleObjects(2u, handles, 0, INFINITE)
        if (wait == WAIT_OBJECT_0) {
            val transferred = alloc<DWORDVar>()
            return GetOverlappedResult(pipe, ov.ptr, transferred.ptr, 0) != 0
        }
        // Cancel pending connect and wait for kernel completion before stack frame unwinds.
        CancelIoEx(pipe, ov.ptr)
        val transferred = alloc<DWORDVar>()
        GetOverlappedResult(pipe, ov.ptr, transferred.ptr, 1)
        false
    } finally {
        CloseHandle(ioEvent)
    }
}

private fun servePipeClient(
    pipe: HANDLE,
    stopEvent: HANDLE,
    running: AtomicBoolean,
    handler: (String) -> String?,
) {
    memScoped {
        val ioEvent = CreateEventW(null, 1, 0, null) ?: return
        try {
            val chunk = ByteArray(IO_CHUNK_BYTES)
            val lineBuf = ByteArrayList(512)
            val transferred = alloc<DWORDVar>()
            val ov = alloc<OVERLAPPED>()
            val handles = allocArray<HANDLEVar>(2)
            handles[0] = ioEvent
            handles[1] = stopEvent

            while (running.load()) {
                ResetEvent(ioEvent)
                ov.Internal = 0uL
                ov.InternalHigh = 0uL
                ov.Offset = 0u
                ov.OffsetHigh = 0u
                ov.hEvent = ioEvent
                transferred.value = 0u

                val readOk = chunk.usePinned { pinned ->
                    ReadFile(pipe, pinned.addressOf(0), chunk.size.toUInt(), transferred.ptr, ov.ptr)
                }
                val bytesRead = if (readOk != 0) {
                    transferred.value.toInt()
                } else {
                    val err = GetLastError()
                    if (err == ERROR_IO_PENDING.toUInt()) {
                        val wait = WaitForMultipleObjects(2u, handles, 0, INFINITE)
                        if (wait != WAIT_OBJECT_0) {
                            CancelIoEx(pipe, ov.ptr)
                            GetOverlappedResult(pipe, ov.ptr, transferred.ptr, 1)
                            return
                        }
                        if (GetOverlappedResult(pipe, ov.ptr, transferred.ptr, 0) == 0) {
                            return
                        }
                        transferred.value.toInt()
                    } else if (err == ERROR_BROKEN_PIPE.toUInt() || err == ERROR_NO_DATA.toUInt()) {
                        return
                    } else {
                        return
                    }
                }
                if (bytesRead <= 0) return

                for (i in 0 until bytesRead) {
                    val b = chunk[i]
                    if (b == '\r'.code.toByte()) continue
                    if (b == '\n'.code.toByte()) {
                        val line = lineBuf.drainToRequestString(MAX_REQUEST_BYTES)
                        if (!running.load()) return
                        val reply = handler(line)
                        if (reply != null) {
                            if (!writePipeOverlapped(pipe, reply + "\n", stopEvent, ioEvent)) return
                        }
                    } else {
                        lineBuf.appendBounded(b, MAX_REQUEST_BYTES)
                    }
                }
            }
        } finally {
            CloseHandle(ioEvent)
        }
    }
}

private fun writePipeOverlappedTemp(pipe: HANDLE, text: String, stopEvent: HANDLE) {
    val ioEvent = CreateEventW(null, 1, 0, null) ?: return
    try {
        ignoreResult(writePipeOverlapped(pipe, text, stopEvent, ioEvent))
    } finally {
        CloseHandle(ioEvent)
    }
}

private fun writePipeOverlapped(
    pipe: HANDLE,
    text: String,
    stopEvent: HANDLE,
    ioEvent: HANDLE,
): Boolean = memScoped {
    val bytes = text.encodeToByteArray()
    val ov = alloc<OVERLAPPED>()
    val transferred = alloc<DWORDVar>()
    val handles = allocArray<HANDLEVar>(2)
    handles[0] = ioEvent
    handles[1] = stopEvent
    var offset = 0
    while (offset < bytes.size) {
        ResetEvent(ioEvent)
        ov.Internal = 0uL
        ov.InternalHigh = 0uL
        ov.Offset = 0u
        ov.OffsetHigh = 0u
        ov.hEvent = ioEvent
        transferred.value = 0u
        val remaining = bytes.size - offset
        val writeOk = bytes.usePinned { pinned ->
            WriteFile(pipe, pinned.addressOf(offset), remaining.toUInt(), transferred.ptr, ov.ptr)
        }
        val written = if (writeOk != 0) {
            transferred.value.toInt()
        } else {
            val err = GetLastError()
            if (err != ERROR_IO_PENDING.toUInt()) return false
            val wait = WaitForMultipleObjects(2u, handles, 0, INFINITE)
            if (wait != WAIT_OBJECT_0) {
                CancelIoEx(pipe, ov.ptr)
                GetOverlappedResult(pipe, ov.ptr, transferred.ptr, 1)
                return false
            }
            if (GetOverlappedResult(pipe, ov.ptr, transferred.ptr, 0) == 0) return false
            transferred.value.toInt()
        }
        if (written <= 0) return false
        offset += written
    }
    true
}

@OptIn(ObsoleteWorkersApi::class)
private class MingwLoopbackTcpInspectServer(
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
    private val activeSockets = AtomicReference<List<SOCKET>>(emptyList())
    private val listenSocket: SOCKET
    private val acceptWorkerRef = AtomicReference<Worker?>(null)

    init {
        ensureWinsockStarted()
        val family = if (requested.isIpv6) AF_INET6 else AF_INET
        val sock = socket(family, SOCK_STREAM, IPPROTO_TCP)
        if (sock == INVALID_SOCKET) {
            throw IllegalStateException("WinSock socket() failed")
        }

        val boundPort = try {
            memScoped {
                val addrBytes = if (requested.isIpv6) {
                    encodeSockAddrIn6Loopback(AF_INET6.toInt(), requested.port)
                } else {
                    encodeSockAddrInLoopback(AF_INET.toInt(), requested.port)
                }
                val bindRc = addrBytes.usePinned { pinned ->
                    bind(sock, pinned.addressOf(0).reinterpret<sockaddr>(), addrBytes.size)
                }
                if (bindRc != 0) {
                    throw IllegalStateException("WinSock bind(${requested.display}) failed with code $bindRc")
                }
                if (listen(sock, MAX_CLIENTS) != 0) {
                    throw IllegalStateException("WinSock listen() failed")
                }
                val queryAddr = ByteArray(addrBytes.size)
                val lenVar = alloc<IntVar>()
                lenVar.value = queryAddr.size
                val rc = queryAddr.usePinned { pinned ->
                    getsockname(sock, pinned.addressOf(0).reinterpret<sockaddr>(), lenVar.ptr)
                }
                if (rc != 0) {
                    throw IllegalStateException("WinSock getsockname() failed with code $rc")
                }
                decodePortBigEndian(queryAddr)
            }
        } catch (t: Throwable) {
            closesocket(sock)
            throw t
        }

        listenSocket = sock
        endpoint = if (requested.isIpv6) "[::1]:$boundPort" else "127.0.0.1:$boundPort"
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        running.store(true)
        val sock = listenSocket
        val runningRef = running
        val activeRef = activeClients
        val socketsRef = activeSockets
        val handler = onRequestLine
        val worker = Worker.start(name = "compose-inspect-tcp-accept")
        acceptWorkerRef.store(worker)
        try {
            ignoreResult(
                worker.execute(TransferMode.SAFE, {
                    TcpAcceptCtx(sock, runningRef, activeRef, socketsRef, handler)
                }) { ctx ->
                    try {
                        while (ctx.running.load()) {
                            val client = accept(ctx.listenSocket, null, null)
                            if (client == INVALID_SOCKET) {
                                if (!ctx.running.load()) break
                                continue
                            }
                            if (!ctx.running.load()) {
                                closesocket(client)
                                break
                            }
                            if (ctx.activeClients.addAndFetch(1) > MAX_CLIENTS) {
                                ignoreResult(ctx.activeClients.addAndFetch(-1))
                                ignoreResult(sendAllWinSock(client, overloadedErrorLine() + "\n"))
                                closesocket(client)
                                continue
                            }
                            addActiveSocket(ctx.activeSockets, client)
                            if (!ctx.running.load()) {
                                if (removeActiveSocket(ctx.activeSockets, client)) {
                                    closesocket(client)
                                }
                                ignoreResult(ctx.activeClients.addAndFetch(-1))
                                break
                            }
                            var clientWorker: Worker? = null
                            try {
                                val cWorker = Worker.start(name = "compose-inspect-tcp-client")
                                clientWorker = cWorker
                                val clientCtx = TcpClientCtx(
                                    socket = client,
                                    running = ctx.running,
                                    activeClients = ctx.activeClients,
                                    activeSockets = ctx.activeSockets,
                                    handler = ctx.handler,
                                    selfWorker = cWorker,
                                )
                                ignoreResult(
                                    cWorker.execute(TransferMode.SAFE, { clientCtx }) { c ->
                                        try {
                                            serveWinSockClient(c.socket, c.running, c.handler)
                                        } finally {
                                            if (removeActiveSocket(c.activeSockets, c.socket)) {
                                                closesocket(c.socket)
                                            }
                                            ignoreResult(c.activeClients.addAndFetch(-1))
                                            ignoreResult(c.selfWorker.requestTermination(processScheduledJobs = false))
                                        }
                                    }
                                )
                            } catch (_: Throwable) {
                                clientWorker?.let { ignoreResult(it.requestTermination(processScheduledJobs = false)) }
                                if (removeActiveSocket(ctx.activeSockets, client)) {
                                    closesocket(client)
                                }
                                ignoreResult(ctx.activeClients.addAndFetch(-1))
                            }
                        }
                    } finally {
                        ctx.running.store(false)
                    }
                }
            )
        } catch (t: Throwable) {
            running.store(false)
            val old = takeWorker(acceptWorkerRef)
            if (old != null) {
                ignoreResult(old.requestTermination(processScheduledJobs = false))
            }
            if (closed.compareAndSet(false, true)) {
                closesocket(listenSocket)
            }
            throw t
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.store(false)
        closesocket(listenSocket)
        for (s in drainActiveSockets(activeSockets)) {
            closesocket(s)
        }
        val w = takeWorker(acceptWorkerRef)
        if (w != null) {
            w.requestTermination(processScheduledJobs = true).result
        }
    }
}

private fun addActiveSocket(ref: AtomicReference<List<SOCKET>>, sock: SOCKET) {
    while (true) {
        val cur = ref.load()
        val next = cur + sock
        if (ref.compareAndSet(cur, next)) return
    }
}

private fun removeActiveSocket(ref: AtomicReference<List<SOCKET>>, sock: SOCKET): Boolean {
    while (true) {
        val cur = ref.load()
        val idx = cur.indexOf(sock)
        if (idx < 0) return false
        val next = ArrayList<SOCKET>(cur.size - 1)
        for (i in cur.indices) {
            if (i != idx) next.add(cur[i])
        }
        if (ref.compareAndSet(cur, next)) return true
    }
}

private fun drainActiveSockets(ref: AtomicReference<List<SOCKET>>): List<SOCKET> {
    while (true) {
        val cur = ref.load()
        if (cur.isEmpty()) return emptyList()
        if (ref.compareAndSet(cur, emptyList())) return cur
    }
}

private class TcpAcceptCtx(
    val listenSocket: SOCKET,
    val running: AtomicBoolean,
    val activeClients: AtomicInt,
    val activeSockets: AtomicReference<List<SOCKET>>,
    val handler: (String) -> String?,
)

private class TcpClientCtx(
    val socket: SOCKET,
    val running: AtomicBoolean,
    val activeClients: AtomicInt,
    val activeSockets: AtomicReference<List<SOCKET>>,
    val handler: (String) -> String?,
    @OptIn(ObsoleteWorkersApi::class)
    val selfWorker: Worker,
)

private fun serveWinSockClient(sock: SOCKET, running: AtomicBoolean, handler: (String) -> String?) {
    val chunk = ByteArray(IO_CHUNK_BYTES)
    val lineBuf = ByteArrayList(512)
    while (running.load()) {
        val n = chunk.usePinned { pinned ->
            recv(sock, pinned.addressOf(0), chunk.size, 0)
        }
        if (n <= 0) break
        for (i in 0 until n) {
            val b = chunk[i]
            if (b == '\r'.code.toByte()) continue
            if (b == '\n'.code.toByte()) {
                val line = lineBuf.drainToRequestString(MAX_REQUEST_BYTES)
                if (!running.load()) return
                val reply = handler(line)
                if (reply != null) {
                    if (!sendAllWinSock(sock, reply + "\n")) return
                }
            } else {
                lineBuf.appendBounded(b, MAX_REQUEST_BYTES)
            }
        }
    }
}

private fun sendAllWinSock(sock: SOCKET, text: String): Boolean {
    val bytes = text.encodeToByteArray()
    var offset = 0
    while (offset < bytes.size) {
        val sent = bytes.usePinned { pinned ->
            send(sock, pinned.addressOf(offset), bytes.size - offset, 0)
        }
        if (sent <= 0) return false
        offset += sent
    }
    return true
}

private fun encodeSockAddrInLoopback(family: Int, port: Int): ByteArray = ByteArray(16).also { buf ->
    buf[0] = (family and 0xFF).toByte()
    buf[1] = ((family ushr 8) and 0xFF).toByte()
    buf[2] = ((port ushr 8) and 0xFF).toByte()
    buf[3] = (port and 0xFF).toByte()
    buf[4] = 127
    buf[5] = 0
    buf[6] = 0
    buf[7] = 1
}

private fun encodeSockAddrIn6Loopback(family: Int, port: Int): ByteArray = ByteArray(28).also { buf ->
    buf[0] = (family and 0xFF).toByte()
    buf[1] = ((family ushr 8) and 0xFF).toByte()
    buf[2] = ((port ushr 8) and 0xFF).toByte()
    buf[3] = (port and 0xFF).toByte()
    buf[23] = 1 // ::1
}

private fun decodePortBigEndian(addr: ByteArray): Int =
    ((addr[2].toInt() and 0xFF) shl 8) or (addr[3].toInt() and 0xFF)

private class ByteArrayList(initialCapacity: Int) {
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

    fun drainToRequestString(maxBytes: Int): String {
        val wasOverflowed = overflowed
        val count = size
        size = 0
        overflowed = false
        if (wasOverflowed) {
            return "x".repeat(maxBytes + 1)
        }
        return buf.decodeToString(0, count)
    }
}

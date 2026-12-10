package org.jetbrains.compose.resources

import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cValue
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.windows.CloseHandle
import platform.windows.CreateFileW
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_BEGIN
import platform.windows.FILE_SHARE_DELETE
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.GENERIC_READ
import platform.windows.GetCurrentDirectoryW
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetFileAttributesW
import platform.windows.GetFileSizeEx
import platform.windows.GetFullPathNameW
import platform.windows.GetLastError
import platform.windows.GetModuleFileNameW
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.LARGE_INTEGER
import platform.windows.OPEN_EXISTING
import platform.windows.ReadFile
import platform.windows.SetFilePointerEx

@ExperimentalResourceApi
internal actual fun getPlatformResourceReader(): ResourceReader = DefaultMingwResourceReader

@ExperimentalResourceApi
internal object DefaultMingwResourceReader : ResourceReader {
    private val executableDir: String? by lazy { resolveExecutableDir() }

    override suspend fun read(path: String): ByteArray {
        val filePath = resolvePathOnDisk(path)
        return readFileWin32(filePath, path)
    }

    override suspend fun readPart(path: String, offset: Long, size: Long): ByteArray {
        require(offset >= 0L) { "Negative offset: $offset" }
        require(size >= 0L) { "Negative size: $size" }
        val filePath = resolvePathOnDisk(path)
        return readFilePartWin32(filePath, path, offset, size)
    }

    override fun getUri(path: String): String {
        val filePath = resolvePathOnDisk(path)
        val fullPath = resolveFullPathW(filePath) ?: filePath
        return windowsPathToFileUri(fullPath)
    }

    internal fun resolvePathOnDisk(path: String): String {
        val envDir = readEnvVarW(NATIVE_DESKTOP_RESOURCES_DIR_ENV)
        val cwd = readCurrentDirW()
        val candidates = buildWindowsSearchPaths(
            envDir = envDir,
            exeDir = executableDir,
            cwd = cwd,
            relativePath = path
        )
        return candidates.firstOrNull { isRegularFileW(it) }
            ?: throw MissingResourceException(path)
    }

    private fun readFileWin32(filePath: String, originalPath: String): ByteArray = memScoped {
        val winPath = toWin32OpenPath(filePath)
        val handle = CreateFileW(
            lpFileName = winPath,
            dwDesiredAccess = GENERIC_READ,
            dwShareMode = FILE_SHARE_READ.toUInt() or FILE_SHARE_WRITE.toUInt() or FILE_SHARE_DELETE.toUInt(),
            lpSecurityAttributes = null,
            dwCreationDisposition = OPEN_EXISTING.toUInt(),
            dwFlagsAndAttributes = FILE_ATTRIBUTE_NORMAL.toUInt(),
            hTemplateFile = null
        )
        if (handle == null || handle == INVALID_HANDLE_VALUE) {
            throw MissingResourceException(originalPath)
        }
        try {
            val fileSize = alloc<LARGE_INTEGER>()
            if (GetFileSizeEx(handle, fileSize.ptr) == 0) {
                throw MissingResourceException(
                    originalPath,
                    "GetFileSizeEx failed (Win32 error ${GetLastError()})"
                )
            }
            val totalSizeLong = fileSize.QuadPart
            if (totalSizeLong <= 0L) {
                return ByteArray(0)
            }
            require(totalSizeLong <= Int.MAX_VALUE.toLong()) {
                "Resource '$originalPath' is too large to read into memory ($totalSizeLong bytes)"
            }
            val totalSize = totalSizeLong.toInt()
            val buffer = ByteArray(totalSize)
            val bytesReadTotal = readIntoBuffer(handle, buffer, totalSize, originalPath)
            if (bytesReadTotal == totalSize) buffer else buffer.copyOf(bytesReadTotal)
        } finally {
            CloseHandle(handle)
        }
    }

    private fun readFilePartWin32(
        filePath: String,
        originalPath: String,
        offset: Long,
        size: Long
    ): ByteArray = memScoped {
        val winPath = toWin32OpenPath(filePath)
        val handle = CreateFileW(
            lpFileName = winPath,
            dwDesiredAccess = GENERIC_READ,
            dwShareMode = FILE_SHARE_READ.toUInt() or FILE_SHARE_WRITE.toUInt() or FILE_SHARE_DELETE.toUInt(),
            lpSecurityAttributes = null,
            dwCreationDisposition = OPEN_EXISTING.toUInt(),
            dwFlagsAndAttributes = FILE_ATTRIBUTE_NORMAL.toUInt(),
            hTemplateFile = null
        )
        if (handle == null || handle == INVALID_HANDLE_VALUE) {
            throw MissingResourceException(originalPath)
        }
        try {
            if (size == 0L) {
                return ByteArray(0)
            }
            require(size <= Int.MAX_VALUE.toLong()) {
                "Requested readPart size ($size) exceeds Int.MAX_VALUE for '$originalPath'"
            }
            val distance = cValue<LARGE_INTEGER> {
                QuadPart = offset
            }
            if (SetFilePointerEx(handle, distance, null, FILE_BEGIN.toUInt()) == 0) {
                throw MissingResourceException(
                    originalPath,
                    "SetFilePointerEx($offset) failed (Win32 error ${GetLastError()})"
                )
            }
            val requestedSize = size.toInt()
            val buffer = ByteArray(requestedSize)
            val bytesReadTotal = readIntoBuffer(handle, buffer, requestedSize, originalPath)
            if (bytesReadTotal == requestedSize) buffer else buffer.copyOf(bytesReadTotal)
        } finally {
            CloseHandle(handle)
        }
    }

    private fun readIntoBuffer(
        handle: kotlinx.cinterop.CPointer<out kotlinx.cinterop.CPointed>,
        buffer: ByteArray,
        targetCount: Int,
        originalPath: String
    ): Int = memScoped {
        var totalRead = 0
        val chunkRead = alloc<UIntVar>()
        buffer.usePinned { pinned ->
            while (totalRead < targetCount) {
                val remaining = (targetCount - totalRead).toUInt()
                chunkRead.value = 0u
                val ok = ReadFile(
                    hFile = handle,
                    lpBuffer = pinned.addressOf(totalRead),
                    nNumberOfBytesToRead = remaining,
                    lpNumberOfBytesRead = chunkRead.ptr,
                    lpOverlapped = null
                )
                if (ok == 0) {
                    throw MissingResourceException(
                        originalPath,
                        "ReadFile failed (Win32 error ${GetLastError()})"
                    )
                }
                val count = chunkRead.value.toInt()
                if (count <= 0) break // EOF
                totalRead += count
            }
        }
        totalRead
    }

    private fun resolveExecutableDir(): String? = memScoped {
        var capacity = 1024
        while (capacity <= 32768) {
            val buf = allocArray<UShortVar>(capacity)
            val copied = GetModuleFileNameW(null, buf, capacity.toUInt()).toInt()
            if (copied == 0) return null
            if (copied < capacity - 1) {
                val exePath = buf.toKString()
                val lastSep = maxOf(exePath.lastIndexOf('\\'), exePath.lastIndexOf('/'))
                return if (lastSep > 0) exePath.substring(0, lastSep) else null
            }
            capacity *= 2
        }
        null
    }

    private fun readEnvVarW(name: String): String? = memScoped {
        val needed = GetEnvironmentVariableW(name, null, 0u)
        if (needed == 0u) return null
        val buf = allocArray<UShortVar>(needed.toInt())
        val written = GetEnvironmentVariableW(name, buf, needed)
        if (written == 0u || written >= needed) return null
        buf.toKString()
    }

    private fun readCurrentDirW(): String? = memScoped {
        val needed = GetCurrentDirectoryW(0u, null)
        if (needed == 0u) return null
        val buf = allocArray<UShortVar>(needed.toInt())
        val written = GetCurrentDirectoryW(needed, buf)
        if (written == 0u || written >= needed) return null
        buf.toKString()
    }

    private fun resolveFullPathW(path: String): String? = memScoped {
        val needed = GetFullPathNameW(path, 0u, null, null)
        if (needed == 0u) return null
        val buf = allocArray<UShortVar>(needed.toInt())
        val written = GetFullPathNameW(path, needed, buf, null)
        if (written == 0u || written >= needed) return null
        buf.toKString()
    }

    private fun isRegularFileW(path: String): Boolean {
        val attrs = GetFileAttributesW(toWin32OpenPath(path))
        if (attrs == INVALID_FILE_ATTRIBUTES) return false
        return (attrs and FILE_ATTRIBUTE_DIRECTORY.toUInt()) == 0u
    }

    private fun toWin32OpenPath(path: String): String {
        if (path.length < 248 || path.startsWith("\\\\?\\")) return path
        val full = resolveFullPathW(path) ?: path
        return when {
            full.startsWith("\\\\?\\") -> full
            full.startsWith("\\\\") -> "\\\\?\\UNC\\" + full.substring(2)
            else -> "\\\\?\\$full"
        }
    }
}

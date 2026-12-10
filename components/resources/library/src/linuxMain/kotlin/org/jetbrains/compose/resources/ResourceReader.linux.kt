package org.jetbrains.compose.resources

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.fclose
import platform.posix.feof
import platform.posix.ferror
import platform.posix.fopen
import platform.posix.fread
import platform.posix.free
import platform.posix.fseeko
import platform.posix.ftello
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.readlink
import platform.posix.realpath
import platform.posix.stat

@ExperimentalResourceApi
internal actual fun getPlatformResourceReader(): ResourceReader = DefaultLinuxResourceReader

@ExperimentalResourceApi
internal object DefaultLinuxResourceReader : ResourceReader {
    private val executableInfo: Pair<String, String>? by lazy { resolveExecutableDirAndName() }

    override suspend fun read(path: String): ByteArray {
        val filePath = resolvePathOnDisk(path)
        return readFilePosix(filePath, path)
    }

    override suspend fun readPart(path: String, offset: Long, size: Long): ByteArray {
        require(offset >= 0L) { "Negative offset: $offset" }
        require(size >= 0L) { "Negative size: $size" }
        val filePath = resolvePathOnDisk(path)
        return readFilePartPosix(filePath, path, offset, size)
    }

    override fun getUri(path: String): String {
        val filePath = resolvePathOnDisk(path)
        val canonicalPath = resolveRealPath(filePath) ?: filePath
        return linuxPathToFileUri(canonicalPath)
    }

    internal fun resolvePathOnDisk(path: String): String {
        val envDir = getenv(NATIVE_DESKTOP_RESOURCES_DIR_ENV)?.toKString()
        val cwd = readCurrentDir()
        val (exeDir, appName) = executableInfo ?: (null to null)
        val candidates = buildLinuxSearchPaths(
            envDir = envDir,
            exeDir = exeDir,
            appName = appName,
            cwd = cwd,
            relativePath = path
        )
        return candidates.firstOrNull { isRegularFile(it) }
            ?: throw MissingResourceException(path)
    }

    private fun readFilePosix(filePath: String, originalPath: String): ByteArray {
        val file = fopen(filePath, "rb") ?: throw MissingResourceException(originalPath)
        try {
            if (fseeko(file, 0L, SEEK_END) != 0) {
                throw MissingResourceException(originalPath, "fseeko(SEEK_END) failed")
            }
            val fileSizeLong = ftello(file)
            if (fileSizeLong < 0L) {
                throw MissingResourceException(originalPath, "ftello() failed")
            }
            if (fileSizeLong == 0L) {
                return ByteArray(0)
            }
            if (fseeko(file, 0L, SEEK_SET) != 0) {
                throw MissingResourceException(originalPath, "fseeko(SEEK_SET) failed")
            }
            require(fileSizeLong <= Int.MAX_VALUE.toLong()) {
                "Resource '$originalPath' is too large to read into memory ($fileSizeLong bytes)"
            }
            val totalSize = fileSizeLong.toInt()
            val buffer = ByteArray(totalSize)
            val totalRead = readIntoBuffer(file, buffer, totalSize, originalPath)
            return if (totalRead == totalSize) buffer else buffer.copyOf(totalRead)
        } finally {
            fclose(file)
        }
    }

    private fun readFilePartPosix(
        filePath: String,
        originalPath: String,
        offset: Long,
        size: Long
    ): ByteArray {
        val file = fopen(filePath, "rb") ?: throw MissingResourceException(originalPath)
        try {
            if (size == 0L) {
                return ByteArray(0)
            }
            require(size <= Int.MAX_VALUE.toLong()) {
                "Requested readPart size ($size) exceeds Int.MAX_VALUE for '$originalPath'"
            }
            if (fseeko(file, offset, SEEK_SET) != 0) {
                throw MissingResourceException(originalPath, "fseeko($offset) failed")
            }
            val requestedSize = size.toInt()
            val buffer = ByteArray(requestedSize)
            val totalRead = readIntoBuffer(file, buffer, requestedSize, originalPath)
            return if (totalRead == requestedSize) buffer else buffer.copyOf(totalRead)
        } finally {
            fclose(file)
        }
    }

    private fun readIntoBuffer(
        file: kotlinx.cinterop.CPointer<platform.posix.FILE>,
        buffer: ByteArray,
        targetCount: Int,
        originalPath: String
    ): Int {
        var totalRead = 0
        buffer.usePinned { pinned ->
            while (totalRead < targetCount) {
                val remaining = (targetCount - totalRead).toULong()
                val chunk = fread(pinned.addressOf(totalRead), 1uL, remaining, file).toInt()
                if (chunk > 0) {
                    totalRead += chunk
                } else {
                    if (ferror(file) != 0) {
                        throw MissingResourceException(originalPath, "fread() failed")
                    }
                    if (feof(file) != 0) break
                    break
                }
            }
        }
        return totalRead
    }

    private fun resolveExecutableDirAndName(): Pair<String, String>? = memScoped {
        var capacity = 4096
        while (capacity <= 65536) {
            val buf = allocArray<ByteVar>(capacity)
            val len = readlink("/proc/self/exe", buf, (capacity - 1).toULong())
            if (len <= 0L) return null
            if (len < (capacity - 1).toLong()) {
                buf[len.toInt()] = 0
                val exePath = buf.toKString()
                val lastSlash = exePath.lastIndexOf('/')
                if (lastSlash < 0) return null
                val dir = if (lastSlash == 0) "/" else exePath.substring(0, lastSlash)
                val appName = exePath.substring(lastSlash + 1)
                return dir to appName
            }
            capacity *= 2
        }
        null
    }

    private fun readCurrentDir(): String? = memScoped {
        var capacity = 4096
        while (capacity <= 65536) {
            val buf = allocArray<ByteVar>(capacity)
            if (getcwd(buf, capacity.toULong()) != null) {
                return buf.toKString()
            }
            capacity *= 2
        }
        null
    }

    private fun resolveRealPath(path: String): String? {
        val resolved = realpath(path, null) ?: return null
        return try {
            resolved.toKString()
        } finally {
            free(resolved)
        }
    }

    private fun isRegularFile(path: String): Boolean = memScoped {
        val st = alloc<stat>()
        if (stat(path, st.ptr) != 0) return false
        (st.st_mode.toInt() and S_IFMT) == S_IFREG
    }
}

package org.jetbrains.compose.resources

import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.test.runTest
import platform.windows.CREATE_ALWAYS
import platform.windows.CloseHandle
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.DeleteFileW
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.GENERIC_WRITE
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetTempPathW
import platform.windows.GetTickCount64
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.RemoveDirectoryW
import platform.windows.SetEnvironmentVariableW
import platform.windows.WriteFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MingwResourceReaderTest {

    @Test
    fun testReadReadPartAndUriWithUnicodePath() = runTest {
        val tempRoot = createTempTestDir("cmp_mingw_res")
        val subDir = "$tempRoot\\папка_日本語"
        assertTrue(CreateDirectoryW(subDir, null) != 0)
        val fileName = "данные_テスト.txt"
        val fullPath = "$subDir\\$fileName"
        val payload = "Hello, Привет, こんにちは! 0123456789".encodeToByteArray()
        writeFileW(fullPath, payload)

        val previousEnv = getEnvW(NATIVE_DESKTOP_RESOURCES_DIR_ENV)
        try {
            assertTrue(SetEnvironmentVariableW(NATIVE_DESKTOP_RESOURCES_DIR_ENV, tempRoot) != 0)

            val relPath = "папка_日本語/$fileName"
            val fullBytes = DefaultMingwResourceReader.read(relPath)
            assertEquals(payload.decodeToString(), fullBytes.decodeToString())

            val partBytes = DefaultMingwResourceReader.readPart(relPath, offset = 7L, size = 12L)
            assertEquals(payload.copyOfRange(7, 19).decodeToString(), partBytes.decodeToString())

            val uri = DefaultMingwResourceReader.getUri(relPath)
            assertTrue(uri.startsWith("file:///"), "Expected file:/// URI, got: $uri")
            assertTrue(uri.endsWith(".txt"), "Expected URI ending with .txt, got: $uri")

            assertFailsWith<MissingResourceException> {
                DefaultMingwResourceReader.read("does_not_exist_12345.bin")
            }
        } finally {
            SetEnvironmentVariableW(NATIVE_DESKTOP_RESOURCES_DIR_ENV, previousEnv)
            DeleteFileW(fullPath)
            RemoveDirectoryW(subDir)
            RemoveDirectoryW(tempRoot)
        }
    }

    @Test
    fun testGetSystemEnvironmentReturnsValidValues() {
        val env = getSystemEnvironment()
        assertTrue(env.language.language.isNotEmpty(), "Expected non-empty system language")
        assertTrue(env.density.dpi >= DensityQualifier.LDPI.dpi)
    }

    private fun createTempTestDir(prefix: String): String = memScoped {
        val buf = allocArray<UShortVar>(1024)
        val len = GetTempPathW(1024u, buf)
        assertTrue(len > 0u, "GetTempPathW failed")
        val base = buf.toKString().trimEnd('\\')
        val dir = "$base\\${prefix}_${GetTickCount64()}"
        assertTrue(CreateDirectoryW(dir, null) != 0, "CreateDirectoryW failed for $dir")
        dir
    }

    private fun writeFileW(path: String, bytes: ByteArray) = memScoped {
        val handle = CreateFileW(
            lpFileName = path,
            dwDesiredAccess = GENERIC_WRITE.toUInt(),
            dwShareMode = 0u,
            lpSecurityAttributes = null,
            dwCreationDisposition = CREATE_ALWAYS.toUInt(),
            dwFlagsAndAttributes = FILE_ATTRIBUTE_NORMAL.toUInt(),
            hTemplateFile = null
        )
        assertTrue(handle != null && handle != INVALID_HANDLE_VALUE, "CreateFileW failed for $path")
        try {
            val written = alloc<UIntVar>()
            bytes.usePinned { pinned ->
                val ok = WriteFile(handle, pinned.addressOf(0), bytes.size.toUInt(), written.ptr, null)
                assertTrue(ok != 0 && written.value == bytes.size.toUInt(), "WriteFile failed for $path")
            }
        } finally {
            CloseHandle(handle)
        }
    }

    private fun getEnvW(name: String): String? = memScoped {
        val needed = GetEnvironmentVariableW(name, null, 0u)
        if (needed == 0u) return null
        val buf = allocArray<UShortVar>(needed.toInt())
        val written = GetEnvironmentVariableW(name, buf, needed)
        if (written == 0u || written >= needed) null else buf.toKString()
    }
}

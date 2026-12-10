package org.jetbrains.compose.resources

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.test.runTest
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.rmdir
import platform.posix.setenv
import platform.posix.unlink
import platform.posix.unsetenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LinuxResourceReaderTest {

    @Test
    fun testReadReadPartAndUriViaEnvDir() = runTest {
        val tempRoot = "/tmp/cmp_linux_res_${getpid()}"
        val subDir = "$tempRoot/sub"
        assertEquals(0, mkdir(tempRoot, 0x1EDu)) // 0755
        assertEquals(0, mkdir(subDir, 0x1EDu))
        val fullPath = "$subDir/sample.txt"
        val payload = "Linux Native Compose Resources 0123456789".encodeToByteArray()

        val f = fopen(fullPath, "wb") ?: error("Failed to create $fullPath")
        try {
            payload.usePinned { pinned ->
                val written = fwrite(pinned.addressOf(0), 1uL, payload.size.toULong(), f)
                assertEquals(payload.size.toULong(), written)
            }
        } finally {
            fclose(f)
        }

        val previousEnv = getenv(NATIVE_DESKTOP_RESOURCES_DIR_ENV)?.toKString()
        try {
            assertEquals(0, setenv(NATIVE_DESKTOP_RESOURCES_DIR_ENV, tempRoot, 1))

            val relPath = "sub/sample.txt"
            val fullBytes = DefaultLinuxResourceReader.read(relPath)
            assertEquals(payload.decodeToString(), fullBytes.decodeToString())

            val partBytes = DefaultLinuxResourceReader.readPart(relPath, offset = 6L, size = 6L)
            assertEquals("Native", partBytes.decodeToString())

            val uri = DefaultLinuxResourceReader.getUri(relPath)
            assertTrue(uri.startsWith("file:///"), "Expected file:/// URI, got: $uri")
            assertTrue(uri.endsWith("/sub/sample.txt"), "Expected URI ending with /sub/sample.txt, got: $uri")

            assertFailsWith<MissingResourceException> {
                DefaultLinuxResourceReader.read("missing_file_98765.bin")
            }
        } finally {
            if (previousEnv != null) {
                setenv(NATIVE_DESKTOP_RESOURCES_DIR_ENV, previousEnv, 1)
            } else {
                unsetenv(NATIVE_DESKTOP_RESOURCES_DIR_ENV)
            }
            unlink(fullPath)
            rmdir(subDir)
            rmdir(tempRoot)
        }
    }

    @Test
    fun testGetSystemEnvironmentReturnsValidValues() {
        val env = getSystemEnvironment()
        assertTrue(env.language.language.isNotEmpty(), "Expected non-empty system language")
        assertTrue(env.density.dpi >= DensityQualifier.LDPI.dpi)
    }
}

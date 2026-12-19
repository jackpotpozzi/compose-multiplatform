package org.jetbrains.compose.snapshot

/**
 * Platform-specific filesystem, environment, clock, stdio, and PNG codec hooks implemented
 * separately for Skiko/JVM, Native desktop, Apple, Web, and Android targets.
 */
expect object SnapshotIo {
    fun readTextFile(path: String): String
    fun readBytesFile(path: String): ByteArray
    fun readStdinText(): String
    fun writeTextFile(path: String, content: String)
    fun writeBytesFile(path: String, bytes: ByteArray)
    fun fileExists(path: String): Boolean
    fun ensureParentDirs(path: String)
    fun mkdirs(path: String)
    fun getEnv(name: String): String?
    fun monotonicTimeNanos(): Long
    fun printStdout(text: String)
    fun printStderr(text: String)
    fun encodePng(image: RgbaImage): ByteArray
    fun decodePng(bytes: ByteArray): RgbaImage
}

/** Creates the platform default headless [SnapshotEngine]. */
expect fun createDefaultSnapshotEngine(): SnapshotEngine

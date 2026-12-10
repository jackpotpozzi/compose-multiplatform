package org.jetbrains.compose.resources

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import kotlinx.cinterop.toKString
import platform.posix.RTLD_LAZY
import platform.posix.dlclose
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.getenv

private const val DBUS_LIB_NAME = "libdbus-1.so.3"
private const val DBUS_BUS_SESSION = 0
private const val DBUS_TYPE_STRING = 's'.code
private const val DBUS_TYPE_UINT32 = 'u'.code
private const val DBUS_TYPE_VARIANT = 'v'.code
private const val DBUS_PORTAL_TIMEOUT_MS = 250

internal actual fun getSystemEnvironment(): ResourceEnvironment {
    val rawLocale = readLinuxLocaleEnv()
    val parsedLocale = parseBcp47OrPosixLocale(rawLocale)
    val isDarkTheme = queryLinuxDarkTheme()
    val scaleFactor = resolveLinuxScaleFactor(
        gdkScale = getenv("GDK_SCALE")?.toKString(),
        qtScale = getenv("QT_SCALE_FACTOR")?.toKString()
    )

    return ResourceEnvironment(
        language = LanguageQualifier(parsedLocale.language),
        script = ScriptQualifier(parsedLocale.script),
        region = RegionQualifier(parsedLocale.region),
        theme = ThemeQualifier.selectByValue(isDarkTheme),
        density = DensityQualifier.selectByDensity(scaleFactor)
    )
}

private fun readLinuxLocaleEnv(): String? {
    val candidates = listOf("LANGUAGE", "LC_ALL", "LC_MESSAGES", "LANG")
    for (envName in candidates) {
        val value = getenv(envName)?.toKString()?.trim()
        if (!value.isNullOrEmpty()) {
            return value
        }
    }
    return null
}

private fun queryLinuxDarkTheme(): Boolean {
    val gtkTheme = getenv("GTK_THEME")?.toKString()?.trim()
    if (!gtkTheme.isNullOrEmpty()) {
        if (gtkTheme.contains(":dark", ignoreCase = true) || gtkTheme.endsWith("-dark", ignoreCase = true)) {
            return true
        }
        if (gtkTheme.contains(":light", ignoreCase = true) || gtkTheme.endsWith("-light", ignoreCase = true)) {
            return false
        }
    }

    queryXdgPortalColorScheme()?.let { colorScheme ->
        // XDG Desktop Portal org.freedesktop.appearance color-scheme:
        // 0 = No preference, 1 = Prefer dark appearance, 2 = Prefer light appearance
        if (colorScheme == 1u) return true
        if (colorScheme == 2u) return false
    }

    return false
}

/**
 * Queries XDG Desktop Portal `org.freedesktop.portal.Settings.Read("org.freedesktop.appearance", "color-scheme")`
 * dynamically via `dlopen("libdbus-1.so.3")` using non-variadic `DBusMessageIter` APIs.
 * Returns null cleanly when `libdbus-1.so.3`, a D-Bus session bus, or the portal is unavailable.
 */
private fun queryXdgPortalColorScheme(): UInt? {
    // Skip D-Bus probe cleanly if no session bus address is present in the environment
    val busAddr = getenv("DBUS_SESSION_BUS_ADDRESS")?.toKString()
    if (busAddr.isNullOrBlank()) return null

    val lib = dlopen(DBUS_LIB_NAME, RTLD_LAZY) ?: return null
    return try {
        val errorInit = dlsym(lib, "dbus_error_init")
            ?.reinterpret<CFunction<(COpaquePointer) -> Unit>>() ?: return null
        val errorFree = dlsym(lib, "dbus_error_free")
            ?.reinterpret<CFunction<(COpaquePointer) -> Unit>>() ?: return null
        val busGet = dlsym(lib, "dbus_bus_get")
            ?.reinterpret<CFunction<(Int, COpaquePointer) -> COpaquePointer?>>() ?: return null
        val connUnref = dlsym(lib, "dbus_connection_unref")
            ?.reinterpret<CFunction<(COpaquePointer) -> Unit>>() ?: return null
        val msgNewMethodCall = dlsym(lib, "dbus_message_new_method_call")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, CPointer<ByteVar>, CPointer<ByteVar>, CPointer<ByteVar>) -> COpaquePointer?>>()
            ?: return null
        val msgUnref = dlsym(lib, "dbus_message_unref")
            ?.reinterpret<CFunction<(COpaquePointer) -> Unit>>() ?: return null
        val iterInitAppend = dlsym(lib, "dbus_message_iter_init_append")
            ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>() ?: return null
        val iterAppendBasic = dlsym(lib, "dbus_message_iter_append_basic")
            ?.reinterpret<CFunction<(COpaquePointer, Int, COpaquePointer) -> UInt>>() ?: return null
        val sendWithReply = dlsym(lib, "dbus_connection_send_with_reply_and_block")
            ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer, Int, COpaquePointer) -> COpaquePointer?>>()
            ?: return null
        val iterInit = dlsym(lib, "dbus_message_iter_init")
            ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> UInt>>() ?: return null
        val iterGetArgType = dlsym(lib, "dbus_message_iter_get_arg_type")
            ?.reinterpret<CFunction<(COpaquePointer) -> Int>>() ?: return null
        val iterRecurse = dlsym(lib, "dbus_message_iter_recurse")
            ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>() ?: return null
        val iterGetBasic = dlsym(lib, "dbus_message_iter_get_basic")
            ?.reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>() ?: return null

        memScoped {
            // DBusError is 40 bytes on x86_64; allocate 64 zeroed bytes for safety.
            val dbusError = allocArray<ByteVar>(64)
            errorInit(dbusError)
            var conn: COpaquePointer? = null
            var request: COpaquePointer? = null
            var reply: COpaquePointer? = null
            try {
                conn = busGet(DBUS_BUS_SESSION, dbusError) ?: return null
                request = msgNewMethodCall(
                    "org.freedesktop.portal.Desktop".cstr.ptr,
                    "/org/freedesktop/portal/desktop".cstr.ptr,
                    "org.freedesktop.portal.Settings".cstr.ptr,
                    "Read".cstr.ptr
                ) ?: return null

                // DBusMessageIter is 112 bytes on x86_64; allocate 128 zeroed bytes.
                val appendIter = allocArray<ByteVar>(128)
                iterInitAppend(request, appendIter)

                val nsPtrVar = alloc<CPointerVar<ByteVar>>().apply {
                    value = "org.freedesktop.appearance".cstr.ptr
                }
                if (iterAppendBasic(appendIter, DBUS_TYPE_STRING, nsPtrVar.ptr) == 0u) return null

                val keyPtrVar = alloc<CPointerVar<ByteVar>>().apply {
                    value = "color-scheme".cstr.ptr
                }
                if (iterAppendBasic(appendIter, DBUS_TYPE_STRING, keyPtrVar.ptr) == 0u) return null

                reply = sendWithReply(conn, request, DBUS_PORTAL_TIMEOUT_MS, dbusError) ?: return null

                var currentIter: COpaquePointer = allocArray<ByteVar>(128)
                if (iterInit(reply, currentIter) == 0u) return null

                // Settings.Read returns variant(variant(uint32)); unwrap up to 4 nested variants safely.
                var depth = 0
                while (iterGetArgType(currentIter) == DBUS_TYPE_VARIANT && depth < 4) {
                    val subIter = allocArray<ByteVar>(128)
                    iterRecurse(currentIter, subIter)
                    currentIter = subIter
                    depth++
                }

                if (iterGetArgType(currentIter) == DBUS_TYPE_UINT32) {
                    val valueVar = alloc<UIntVar>()
                    iterGetBasic(currentIter, valueVar.ptr)
                    valueVar.value
                } else {
                    null
                }
            } finally {
                if (reply != null) msgUnref(reply)
                if (request != null) msgUnref(request)
                if (conn != null) connUnref(conn)
                errorFree(dbusError)
            }
        }
    } finally {
        dlclose(lib)
    }
}

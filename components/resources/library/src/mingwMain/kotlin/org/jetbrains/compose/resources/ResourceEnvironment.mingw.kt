package org.jetbrains.compose.resources

import kotlinx.cinterop.CFunction
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.windows.ERROR_SUCCESS
import platform.windows.FreeLibrary
import platform.windows.GetModuleHandleW
import platform.windows.GetProcAddress
import platform.windows.GetUserDefaultLocaleName
import platform.windows.GetUserPreferredUILanguages
import platform.windows.HKEYVar
import platform.windows.HKEY_CURRENT_USER
import platform.windows.KEY_READ
import platform.windows.LOCALE_NAME_MAX_LENGTH
import platform.windows.LoadLibraryW
import platform.windows.MUI_LANGUAGE_NAME
import platform.windows.REG_DWORD
import platform.windows.RegCloseKey
import platform.windows.RegOpenKeyExW
import platform.windows.RegQueryValueExW

private const val PERSONALIZE_REGISTRY_PATH =
    "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize"
private const val APPS_USE_LIGHT_THEME_VALUE = "AppsUseLightTheme"
private const val WINDOWS_DEFAULT_DPI = 96

internal actual fun getSystemEnvironment(): ResourceEnvironment {
    val localeTag = queryWindowsPreferredLocale()
    val parsedLocale = parseBcp47OrPosixLocale(localeTag)
    val isDarkTheme = queryWindowsDarkTheme()
    val systemDpi = queryWindowsSystemDpi()
    val densityScale = systemDpi.toFloat() / WINDOWS_DEFAULT_DPI.toFloat()

    return ResourceEnvironment(
        language = LanguageQualifier(parsedLocale.language),
        script = ScriptQualifier(parsedLocale.script),
        region = RegionQualifier(parsedLocale.region),
        theme = ThemeQualifier.selectByValue(isDarkTheme),
        density = DensityQualifier.selectByDensity(densityScale)
    )
}

private fun queryWindowsPreferredLocale(): String? {
    queryUserPreferredUiLanguage()?.let { return it }
    return queryUserDefaultLocaleName()
}

private fun queryUserPreferredUiLanguage(): String? = memScoped {
    val numLanguages = alloc<UIntVar>()
    val bufSize = alloc<UIntVar>()
    val flags = MUI_LANGUAGE_NAME.toUInt()
    if (GetUserPreferredUILanguages(flags, numLanguages.ptr, null, bufSize.ptr) == 0) {
        return null
    }
    val requiredChars = bufSize.value.toInt()
    if (requiredChars <= 0) return null

    val buf = allocArray<UShortVar>(requiredChars)
    if (GetUserPreferredUILanguages(flags, numLanguages.ptr, buf, bufSize.ptr) == 0) {
        return null
    }
    // Double-null-terminated multi-string; toKString() reads the first preferred language.
    buf.toKString().takeIf { it.isNotBlank() }
}

private fun queryUserDefaultLocaleName(): String? = memScoped {
    val maxLen = LOCALE_NAME_MAX_LENGTH
    val buf = allocArray<UShortVar>(maxLen)
    val written = GetUserDefaultLocaleName(buf, maxLen)
    if (written <= 0) return null
    buf.toKString().takeIf { it.isNotBlank() }
}

private fun queryWindowsDarkTheme(): Boolean = memScoped {
    val hKey = alloc<HKEYVar>()
    val openStatus = RegOpenKeyExW(
        hKey = HKEY_CURRENT_USER,
        lpSubKey = PERSONALIZE_REGISTRY_PATH,
        ulOptions = 0u,
        samDesired = KEY_READ.toUInt(),
        phkResult = hKey.ptr
    )
    if (openStatus != ERROR_SUCCESS) {
        return false
    }
    try {
        val valueType = alloc<UIntVar>()
        val data = alloc<UIntVar>()
        val dataSize = alloc<UIntVar>().apply {
            value = sizeOf<UIntVar>().toUInt()
        }
        val queryStatus = RegQueryValueExW(
            hKey = hKey.value,
            lpValueName = APPS_USE_LIGHT_THEME_VALUE,
            lpReserved = null,
            lpType = valueType.ptr,
            lpData = data.ptr.reinterpret(),
            lpcbData = dataSize.ptr
        )
        if (queryStatus == ERROR_SUCCESS && valueType.value == REG_DWORD.toUInt()) {
            data.value == 0u
        } else {
            false
        }
    } finally {
        RegCloseKey(hKey.value)
    }
}

private fun queryWindowsSystemDpi(): Int {
    val existingHandle = GetModuleHandleW("user32.dll")
    var loadedHandle = false
    val hUser32 = existingHandle ?: LoadLibraryW("user32.dll").also {
        loadedHandle = it != null
    } ?: return WINDOWS_DEFAULT_DPI

    return try {
        val proc = GetProcAddress(hUser32, "GetDpiForSystem") ?: return WINDOWS_DEFAULT_DPI
        val getDpiForSystem = proc.reinterpret<CFunction<() -> UInt>>()
        val dpi = getDpiForSystem().toInt()
        if (dpi > 0) dpi else WINDOWS_DEFAULT_DPI
    } finally {
        if (loadedHandle) {
            FreeLibrary(hUser32)
        }
    }
}

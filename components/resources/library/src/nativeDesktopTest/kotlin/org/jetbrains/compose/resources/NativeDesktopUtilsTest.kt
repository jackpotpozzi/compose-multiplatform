package org.jetbrains.compose.resources

import org.jetbrains.compose.resources.vector.xmldom.MalformedXMLException
import org.jetbrains.compose.resources.vector.xmldom.parse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NativeDesktopUtilsTest {

    @Test
    fun testParseBcp47AndPosixLocales() {
        assertEquals(ParsedLocale("en", "", "US"), parseBcp47OrPosixLocale("en-US"))
        assertEquals(ParsedLocale("zh", "Hans", "CN"), parseBcp47OrPosixLocale("zh-Hans-CN"))
        assertEquals(ParsedLocale("sr", "Cyrl", "RS"), parseBcp47OrPosixLocale("sr-Cyrl-RS"))
        assertEquals(ParsedLocale("es", "", "419"), parseBcp47OrPosixLocale("es-419"))
        assertEquals(ParsedLocale("en", "", "GB"), parseBcp47OrPosixLocale("en_GB.UTF-8"))
        assertEquals(ParsedLocale("fr", "", "FR"), parseBcp47OrPosixLocale("fr_FR:en_US:en"))
        assertEquals(ParsedLocale("de", "", "DE"), parseBcp47OrPosixLocale("C:de_DE.UTF-8"))
        assertEquals(ParsedLocale("sr", "Latn", "RS"), parseBcp47OrPosixLocale("sr_RS@latin"))
        assertEquals(ParsedLocale("en", "", ""), parseBcp47OrPosixLocale("C"))
        assertEquals(ParsedLocale("en", "", ""), parseBcp47OrPosixLocale("POSIX"))
        assertEquals(ParsedLocale("en", "", ""), parseBcp47OrPosixLocale(null))
        assertEquals(ParsedLocale("en", "", ""), parseBcp47OrPosixLocale("   "))
    }

    @Test
    fun testWindowsSearchPathsOrder() {
        val paths = buildWindowsSearchPaths(
            envDir = "D:\\override\\res",
            exeDir = "C:\\Program Files\\MyApp",
            cwd = "C:\\work",
            relativePath = "drawable/icon.png"
        )
        assertEquals(
            listOf(
                "D:\\override\\res\\drawable\\icon.png",
                "C:\\Program Files\\MyApp\\compose-resources\\drawable\\icon.png",
                "C:\\work\\compose-resources\\drawable\\icon.png"
            ),
            paths
        )
    }

    @Test
    fun testLinuxSearchPathsOrder() {
        val paths = buildLinuxSearchPaths(
            envDir = "/opt/override",
            exeDir = "/usr/bin",
            appName = "demoapp",
            cwd = "/home/user",
            relativePath = "values/strings.cvr"
        )
        assertEquals(
            listOf(
                "/opt/override/values/strings.cvr",
                "/usr/bin/compose-resources/values/strings.cvr",
                "/usr/bin/../share/demoapp/compose-resources/values/strings.cvr",
                "/home/user/compose-resources/values/strings.cvr"
            ),
            paths
        )
    }

    @Test
    fun testFileUris() {
        assertEquals(
            "file:///C:/Users/Test%20User/compose-resources/1.png",
            windowsPathToFileUri("C:\\Users\\Test User\\compose-resources\\1.png")
        )
        assertEquals(
            "file:///C:/dir/file%231.txt",
            windowsPathToFileUri("\\\\?\\C:\\dir\\file#1.txt")
        )
        assertEquals(
            "file://server/share/res/icon.png",
            windowsPathToFileUri("\\\\server\\share\\res\\icon.png")
        )
        assertEquals(
            "file:///opt/my%20app/compose-resources/1.png",
            linuxPathToFileUri("/opt/my app/compose-resources/1.png")
        )
    }

    @Test
    fun testResolveLinuxScaleFactor() {
        assertEquals(2.0f, resolveLinuxScaleFactor("2", "1.5"))
        assertEquals(1.5f, resolveLinuxScaleFactor(null, "1.5"))
        assertEquals(1.0f, resolveLinuxScaleFactor(null, null))
        assertEquals(1.0f, resolveLinuxScaleFactor("0", "-1"))
        assertEquals(1.0f, resolveLinuxScaleFactor("invalid", ""))
    }

    @Test
    fun testNativeDesktopXmlDomParser() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!-- sample vector -->
            <vector xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:aapt="http://schemas.android.com/aapt"
                    android:width="24dp"
                    android:height="24dp">
                <path android:name="p1 &amp; p2" android:pathData="M0,0 L10,10">
                    <aapt:attr name="android:fillColor">
                        <gradient android:type="linear" />
                    </aapt:attr>
                </path>
            </vector>
        """.trimIndent()

        val root = parse(xml)
        assertEquals("vector", root.nodeName)
        assertEquals("24dp", root.getAttributeNS("http://schemas.android.com/apk/res/android", "width"))
        assertEquals("android", root.lookupPrefix("http://schemas.android.com/apk/res/android"))
        assertEquals(1, root.childNodes.length)

        val path = root.childNodes.item(0) as org.jetbrains.compose.resources.vector.xmldom.Element
        assertEquals("path", path.nodeName)
        assertEquals("p1 & p2", path.getAttributeNS("http://schemas.android.com/apk/res/android", "name"))
        assertEquals(1, path.childNodes.length)

        val aaptAttr = path.childNodes.item(0) as org.jetbrains.compose.resources.vector.xmldom.Element
        assertEquals("http://schemas.android.com/aapt", aaptAttr.namespaceURI)
        assertEquals("attr", aaptAttr.localName)
        assertEquals("android:fillColor", aaptAttr.getAttribute("name"))
        assertTrue(aaptAttr.childNodes.length == 1)

        assertFailsWith<MalformedXMLException> {
            parse("<vector><unclosed></vector>")
        }
        assertFailsWith<MalformedXMLException> {
            parse("")
        }
    }
}

package org.jetbrains.compose.snapshot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnapshotJsonTest {
    @Test
    fun roundTripsNestedStructuresPreservingOrder() {
        val obj = jsonObject {
            put("name", "BeatON")
            put("count", 42)
            put("big", 9_007_199_254_740_993L)
            put("ratio", 2.625)
            put("enabled", true)
            putNull("empty")
            putArray("tags") {
                add("desktop")
                add("android")
                addObject { put("nested", "line1\nline2\t\"quoted\"\\") }
            }
        }
        val compact = obj.toJsonString(pretty = false)
        val parsed = JsonParser.parse(compact)
        assertEquals(obj.entries.keys.toList(), parsed.asObjectOrNull()!!.entries.keys.toList())
        assertEquals("BeatON", parsed["name"]?.asStringOrNull())
        assertEquals(42, parsed["count"]?.asIntOrNull())
        assertEquals(9_007_199_254_740_993L, parsed["big"]?.asLongOrNull())
        assertEquals(2.625, parsed["ratio"]?.asDoubleOrNull())
        assertEquals(true, parsed["enabled"]?.asBoolOrNull())
        assertEquals(JsonValue.JsonNull, parsed["empty"])
        assertEquals("line1\nline2\t\"quoted\"\\", parsed["tags"]?.asArrayOrNull()?.items?.get(2)?.get("nested")?.asStringOrNull())

        val pretty = obj.toJsonString(pretty = true)
        assertTrue(pretty.contains("\n  \"name\": \"BeatON\""))
        assertEquals(parsed, JsonParser.parse(pretty))
    }

    @Test
    fun parsesUnicodeAndSurrogatePairs() {
        val parsed = JsonParser.parse("{\"sym\":\"\\u0041\\u266A\",\"emoji\":\"\\uD83D\\uDE00\"}")
        assertEquals("A♪", parsed["sym"]?.asStringOrNull())
        assertEquals("\uD83D\uDE00", parsed["emoji"]?.asStringOrNull())
    }

    @Test
    fun sanitizesNonFiniteDoublesToNull() {
        val obj = jsonObject {
            put("nan", Double.NaN)
            put("posInf", Double.POSITIVE_INFINITY)
            put("negInf", Double.NEGATIVE_INFINITY)
            put("zero", -0.0)
        }
        assertEquals("""{"nan":null,"posInf":null,"negInf":null,"zero":0}""", obj.toJsonString(pretty = false))
        assertNull(JsonValue.JsonNumber(Double.NaN).asDoubleOrNull())
    }

    @Test
    fun escapesControlCharacters() {
        val s = JsonValue.JsonString("\u0000\u0007\b\u000C\n\r\t\"\\")
        val json = s.toJsonString(pretty = false)
        assertEquals("\"\\u0000\\u0007\\b\\f\\n\\r\\t\\\"\\\\\"", json)
        assertEquals(s, JsonParser.parse(json))
    }

    @Test
    fun rejectsMalformedJsonAndEnforcesLimits() {
        val errTrailing = assertFailsWith<IllegalArgumentException> { JsonParser.parse("[1, 2,]") }
        assertTrue(errTrailing.message!!.contains("line 1"))

        assertFailsWith<IllegalArgumentException> { JsonParser.parse("01") }
        assertFailsWith<IllegalArgumentException> { JsonParser.parse("{\"a\": \"bad\nline\"}") }
        assertFailsWith<IllegalArgumentException> { JsonParser.parse("{\"a\": 1} extra") }
        assertFailsWith<IllegalArgumentException> { JsonParser.parse("[[[]]]", maxDepth = 2) }
        assertFailsWith<IllegalArgumentException> { JsonParser.parse("{\"abc\":\"def\"}", maxBytes = 5) }
        assertFailsWith<IllegalArgumentException> { JsonParser.parse("\"\\uD83D\\u0041\"") }
        assertFailsWith<IllegalArgumentException> { JsonParser.parse("1e999") }
    }

    @Test
    fun escapesUnpairedSurrogatesDefaultsLongValueAndGuardsSerializeDepth() {
        val loneHigh = JsonValue.JsonString("\uD83DA")
        assertEquals("\"\\ud83dA\"", loneHigh.toJsonString(pretty = false))
        assertEquals(loneHigh, JsonParser.parse(loneHigh.toJsonString(pretty = false)))

        val loneLow = JsonValue.JsonString("\uDE00")
        assertEquals("\"\\ude00\"", loneLow.toJsonString(pretty = false))
        assertEquals(loneLow, JsonParser.parse(loneLow.toJsonString(pretty = false)))

        assertEquals(0L, JsonValue.JsonNumber(42.7, isInt = false).longValue)
        assertEquals(42L, JsonValue.JsonNumber(42.0, isInt = true).longValue)

        var nested: JsonValue = JsonValue.JsonNull
        repeat(260) { nested = JsonValue.JsonArray(listOf(nested)) }
        assertFailsWith<IllegalArgumentException> { nested.toJsonString(pretty = false) }

        // Optional leading UTF-8 BOM (common in Windows PowerShell files) is tolerated.
        val bomParsed = JsonParser.parse("\uFEFF{\"ok\":true}")
        assertEquals(true, bomParsed["ok"]?.asBoolOrNull())
    }
}

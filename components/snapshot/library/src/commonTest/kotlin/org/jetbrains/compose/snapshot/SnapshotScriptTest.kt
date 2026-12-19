package org.jetbrains.compose.snapshot

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SnapshotScriptTest {
    @Test
    fun expandsHighLevelGesturesAndSortsStably() {
        val json = """
            {
              "events": [
                { "t": 0.5, "type": "type", "text": "hi", "every": 0.1 },
                { "t": 0.0, "type": "tap", "key": "search", "wait_s": 1.0 },
                { "t": 0.2, "type": "double-click", "x": 40, "y": 80 },
                { "t": 0.4, "type": "drag", "key": "knob", "to": "end_slot", "dur": 0.1, "steps": 4 },
                { "t": 0.8, "type": "scroll", "key": "list", "dy": 200, "dur": 0.1, "steps": 2 },
                { "t": 0.9, "type": "key", "name": "Enter", "cmd": true },
                { "t": 0.95, "focus_key": "email", "wait_s": 0.5 },
                { "t": 1.0, "device": "iphone-16" },
                { "t": 1.0, "theme": "light" },
                { "t": 1.0, "prefer": { "reduce_motion": true } },
                { "t": 1.0, "text_scale": 1.4 },
                { "t": 1.0, "safe_area": "48,0,34,0" },
                { "t": 1.0, "keyboard_inset": 260 },
                { "t": 1.1, "type": "snap", "out": "mid.png", "crop": "list" },
                { "t": 1.1, "type": "tree", "out": "mid.json" },
                { "t": 1.2, "type": "action", "key": "submit", "action": "onClick" },
                { "t": 1.3, "type": "resize", "width": 800, "height": 600 }
              ]
            }
        """.trimIndent()
        val events = SnapshotScriptParser.parse(json)
        assertTrue(events.zipWithNext().all { (a, b) -> a.timeSeconds <= b.timeSeconds })
        assertTrue(events[0] is ScriptEvent.AwaitKey)
        assertTrue(events.any { it is ScriptEvent.TextInput && it.text == "h" })
        assertTrue(events.any { it is ScriptEvent.TextInput && it.text == "i" })
        assertTrue(events.any { it is ScriptEvent.KeyDown && it.keyName == "Enter" && it.modifiers.cmd })
        assertTrue(events.any { it is ScriptEvent.FocusKey && it.key == "email" })
        assertTrue(events.any { it is ScriptEvent.SetDevice && it.deviceSpec == "iphone-16" })
        assertTrue(events.any { it is ScriptEvent.SetTheme && it.themeName == "light" })
        assertTrue(events.any { it is ScriptEvent.SetPreferences && it.preferences.reduceMotion })
        assertTrue(events.any { it is ScriptEvent.SetTextScale && it.fontScale == 1.4f })
        assertTrue(events.any { it is ScriptEvent.SetSafeArea && it.safeArea.top == 48f })
        assertTrue(events.any { it is ScriptEvent.SetKeyboardInset && it.insetDp == 260f })
        assertTrue(events.any { it is ScriptEvent.SnapNow && it.outPath == "mid.png" && it.crop == CropSpec.ByKey("list") })
        assertTrue(events.any { it is ScriptEvent.TreeNow && it.outPath == "mid.json" })
        assertTrue(events.any { it is ScriptEvent.SemanticActionEvent && it.key == "submit" && it.action == "onClick" })
        assertTrue(events.any { it is ScriptEvent.Resize && it.widthDp == 800f && it.heightDp == 600f })

        val dragMoves = events.filterIsInstance<ScriptEvent.Move>().filter { it.target == ScriptTarget.ByKey("end_slot") }
        assertEquals(4, dragMoves.size)
        assertEquals(1f, dragMoves.last().towardFraction)
        // Smoothstep easing at t=0.5 is 0.5, at t=0.25 is 0.15625.
        assertEquals(0.15625f, dragMoves[0].towardFraction)
        assertEquals(0.5f, dragMoves[1].towardFraction)
    }

    @Test
    fun enforcesEventBudgetBeforeAllocating() {
        val longType = """[{"t":0,"type":"type","text":"0123456789abcdef"}]"""
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse(longType, maxEvents = 5)
        }
        val bigDrag = """[{"t":0,"type":"drag","x":0,"y":0,"dx":100,"dur":10.0}]"""
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse(bigDrag, maxEvents = 100)
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0,"type":"drag","x":0,"y":0,"to":"a","dx":10}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":999999,"type":"tap","x":0,"y":0}]""")
        }
    }

    @Test
    fun countsUnicodeScalarsValidatesShorthandAliasesAndTimestamps() {
        // Surrogate pair counts as 1 Unicode scalar, not 2 UTF-16 code units.
        val twoEmojis = """[{"t":0,"type":"type","text":"\uD83D\uDE00\uD83D\uDE01","every":0.1}]"""
        val parsed = SnapshotScriptParser.parse(twoEmojis, maxEvents = 2)
        assertEquals(2, parsed.size)
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse(twoEmojis, maxEvents = 1)
        }

        // Shorthand events reject unknown/conflicting sibling keys.
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0,"device":"pixel-9","theme":"light"}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0,"theme":"light","bogus":true}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0,"text_scale":1.2,"textScale":1.4}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0,"foo":"bar"}]""")
        }

        // Expanded timestamps exceeding MAX_SCRIPT_SECONDS rejected.
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":86400,"type":"tap","x":0,"y":0,"hold":0.1}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":86399.9,"type":"type","text":"abcdef","every":0.05}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":86399.9,"type":"drag","x":0,"y":0,"dx":10,"dur":0.5,"steps":2}]""")
        }

        // keyboardInsetDp alias and 1- / 2-item safe_area arrays accepted.
        val extra = SnapshotScriptParser.parse(
            """[
                {"t":0,"keyboardInsetDp":300},
                {"t":0,"safe_area":[16]},
                {"t":0,"safe_area":[24,12]}
            ]"""
        )
        assertEquals(3, extra.size)
        assertEquals(300f, (extra[0] as ScriptEvent.SetKeyboardInset).insetDp)
        assertEquals(SnapshotInsetsDp(16f, 16f, 16f, 16f), (extra[1] as ScriptEvent.SetSafeArea).safeArea)
        assertEquals(SnapshotInsetsDp(24f, 12f, 24f, 12f), (extra[2] as ScriptEvent.SetSafeArea).safeArea)
    }

    @Test
    fun parsesAndValidatesSymbolicScriptMarks() {
        val events = SnapshotScriptParser.parse(
            """[
                {"t": 0.1, "mark": "opened"},
                {"t": 0.35, "type": "mark", "name": "nav.settled"}
            ]"""
        )
        assertEquals(2, events.size)
        val m1 = events[0] as ScriptEvent.Mark
        val m2 = events[1] as ScriptEvent.Mark
        assertEquals(0.1, m1.timeSeconds)
        assertEquals("opened", m1.name)
        assertEquals(0.35, m2.timeSeconds)
        assertEquals("nav.settled", m2.name)

        // Duplicate mark rejected.
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0.1,"mark":"dup"},{"t":0.2,"type":"mark","name":"dup"}]""")
        }
        // Invalid mark names rejected.
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0.1,"mark":"1bad"}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0.1,"mark":"a+b"}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0.1,"mark":"has space"}]""")
        }
        // Shorthand mark cannot mix with extra fields.
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0.1,"mark":"opened","theme":"dark"}]""")
        }
        // Conflicting alias fields rejected on mark and await_key.
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0.1,"type":"mark","mark":"a","name":"b"}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0.1,"await_key":"ready","wait":1.0,"wait_s":2.0}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            SnapshotScriptParser.parse("""[{"t":0.1,"type":"await_key","await_key":"a","key":"b"}]""")
        }
    }
}

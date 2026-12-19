package org.jetbrains.compose.snapshot

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SemanticsAndRunnerTest {
    private fun node(
        id: Int,
        path: String,
        testTag: String? = null,
        boundsDp: List<Double> = listOf(0.0, 0.0, 48.0, 48.0),
        text: String? = null,
        editableText: String? = null,
        contentDescription: String? = null,
        stateDescription: String? = null,
        clickable: Boolean = false,
        toggleableState: String? = null,
        isPassword: Boolean = false,
        isHidden: Boolean = false,
        actions: List<String> = emptyList(),
        clipped: Boolean = false,
        outOfBounds: Boolean = false,
        childrenIds: List<Int> = emptyList(),
    ) = SemanticsNodeSnapshot(
        id = id,
        path = path,
        testTag = testTag,
        role = null,
        boundsDp = boundsDp,
        boundsPx = boundsDp.map { it.toInt() },
        text = text,
        editableText = editableText,
        contentDescription = contentDescription,
        stateDescription = stateDescription,
        focused = false,
        enabled = true,
        selected = null,
        toggleableState = toggleableState,
        clickable = clickable,
        scrollable = false,
        isPassword = isPassword,
        isHidden = isHidden,
        actions = actions,
        clipped = clipped,
        outOfBounds = outOfBounds,
        childrenIds = childrenIds,
    )

    private fun tree(
        nodes: List<SemanticsNodeSnapshot>,
        formFactor: FormFactor = FormFactor.AndroidPhone,
    ) = SemanticsTreeSnapshot(
        virtualTimeSeconds = 0.0,
        viewportDp = listOf(400.0, 800.0),
        viewportPx = listOf(400, 800),
        scale = 1f,
        fontScale = 1f,
        deviceId = "test",
        formFactor = formFactor.name,
        theme = "dark",
        isDark = true,
        layoutDirection = "Ltr",
        safeAreaDp = SnapshotInsetsDp.Zero,
        keyboardInsetDp = 0f,
        prefer = AccessibilityPreferences(),
        nodes = nodes,
        warnings = emptyList(),
    )

    @Test
    fun resolveNodeByKeyPrefersVisiblePathsAndFallsBackToNumericId() {
        val hiddenPath = node(id = 1, path = "root/item", isHidden = true)
        val visiblePath = node(id = 2, path = "root/item", isHidden = false)
        val hiddenSuffix = node(id = 3, path = "root/a/leaf", isHidden = true)
        val visibleSuffix = node(id = 4, path = "root/b/leaf", isHidden = false)
        val numericTarget = node(id = 42, path = "root/custom", isHidden = false)

        val t = tree(listOf(hiddenPath, visiblePath, hiddenSuffix, visibleSuffix, numericTarget))
        assertEquals(2, resolveNodeByKey(t, "root/item")?.id)
        assertEquals(4, resolveNodeByKey(t, "leaf")?.id)
        assertEquals(42, resolveNodeByKey(t, "42")?.id)
        assertNull(resolveNodeByKey(t, "-1"))
        assertNull(resolveNodeByKey(t, "0"))
    }

    @Test
    fun auditAccessibilityUsesIos44dpValidatesTargetAndChecksToggleableAndEditableDescendant() {
        val iosBtn44 = node(id = 1, path = "root/b44", text = "OK", clickable = true, boundsDp = listOf(0.0, 0.0, 44.0, 44.0))
        val iosBtn42 = node(id = 2, path = "root/b42", text = "Small", clickable = true, boundsDp = listOf(0.0, 0.0, 42.0, 44.0))
        val iosTree = tree(listOf(iosBtn44, iosBtn42), formFactor = FormFactor.IosPhone)
        val iosAudit = auditAccessibility(iosTree)
        assertTrue(iosAudit.issues.none { it.nodeId == 1 && it.rule == "touch-target-size" })
        assertTrue(iosAudit.issues.any { it.nodeId == 2 && it.rule == "touch-target-size" })

        // Negative or NaN minTouchTargetDp rejected.
        assertFailsWith<IllegalArgumentException> { auditAccessibility(iosTree, minTouchTargetDp = -1f) }
        assertFailsWith<IllegalArgumentException> { auditAccessibility(iosTree, minTouchTargetDp = Float.NaN) }

        // Toggleable-only interactive node checked for touch-target-size and out-of-bounds-interactive.
        val toggle = node(
            id = 3,
            path = "root/toggle",
            text = "Flag",
            clickable = false,
            toggleableState = "On",
            boundsDp = listOf(500.0, 0.0, 20.0, 20.0),
            outOfBounds = true,
        )
        val container = node(id = 4, path = "root/container", clickable = true, childrenIds = listOf(5))
        val editableChild = node(id = 5, path = "root/container/input", editableText = "Alice")
        val androidAudit = auditAccessibility(tree(listOf(toggle, container, editableChild)))
        assertTrue(androidAudit.issues.any { it.nodeId == 3 && it.rule == "touch-target-size" })
        assertTrue(androidAudit.issues.any { it.nodeId == 3 && it.rule == "out-of-bounds-interactive" })
        assertTrue(androidAudit.issues.none { it.nodeId == 4 && it.rule == "missing-label" })
    }

    @Test
    fun computeTreeDiffRedactsPasswordMetadataAndDiffsNewFields() {
        val pw1 = node(id = 1, path = "root/pw", isPassword = true, text = "secret1", editableText = "pw1")
        val pw2 = node(id = 1, path = "root/pw", isPassword = true, text = "secret2", editableText = "pw2")
        val pwDiff = computeTreeDiff(tree(listOf(pw1)), tree(listOf(pw2)), revision = 2)
        assertEquals(0, pwDiff["counts"]?.get("changed")?.asIntOrNull())

        val oldItem = node(
            id = 2,
            path = "root/item",
            isPassword = false,
            text = "plain",
            actions = listOf("onClick"),
            clipped = false,
            outOfBounds = false,
            childrenIds = listOf(10),
        )
        val newItem = node(
            id = 2,
            path = "root/item",
            isPassword = true,
            text = "plain",
            actions = listOf("onClick", "onLongClick"),
            clipped = true,
            outOfBounds = true,
            childrenIds = listOf(10, 11),
        )
        val itemDiff = computeTreeDiff(tree(listOf(oldItem)), tree(listOf(newItem)), revision = 3)
        val changes = itemDiff["changed"]?.asArrayOrNull()?.items?.firstOrNull()?.get("changes")
        assertNotNull(changes)
        assertEquals(true, changes["isPassword"]?.get("to")?.asBoolOrNull())
        assertEquals(JsonValue.JsonNull, changes["text"]?.get("to"))
        assertEquals(2, changes["actions"]?.get("to")?.asArrayOrNull()?.items?.size)
        assertEquals(true, changes["clipped"]?.get("to")?.asBoolOrNull())
        assertEquals(true, changes["outOfBounds"]?.get("to")?.asBoolOrNull())
        assertEquals(2, changes["childrenIds"]?.get("to")?.asArrayOrNull()?.items?.size)
    }

    @Test
    fun cliFormatsOutDirNarrowsExceptionCatchAndRejectsMutualExclusion() {
        val catalog = snapshotCatalog("CliDemo") {
            screen("Home") { content { } }
        }
        val outDirEngine = object : SnapshotEngine {
            override fun renderShot(catalog: SnapshotCatalog, shot: ResolvedShot): ShotCaptureOutput {
                error("unused")
            }

            override fun runPlan(
                catalog: SnapshotCatalog,
                shots: List<ResolvedShot>,
                onProgress: ((ShotResult) -> Unit)?,
            ): List<ShotResult> = listOf(
                ShotResult(
                    index = 0,
                    screenId = "Home",
                    variant = null,
                    deviceId = "desktop",
                    widthPx = 1280,
                    heightPx = 840,
                    scale = 1f,
                    outPath = null,
                    treePath = null,
                    auditPath = null,
                    stripPath = null,
                    virtualTimeSeconds = 0.0,
                    wallMs = 12.5,
                    outDir = "frames_out",
                )
            )

            override fun runScript(catalog: SnapshotCatalog, args: SnapshotArgs): List<ShotResult> = emptyList()
        }

        val outcome = SnapshotCli.execute(SnapshotArgs(outDir = "frames_out"), catalog, outDirEngine)
        assertEquals(0, outcome.exitCode)
        assertTrue(outcome.stdout.contains("frames_out"))
        assertFalse(outcome.stdout.contains("(memory)"))

        val jsonOutcome = SnapshotCli.execute(SnapshotArgs(outDir = "frames_out", json = true), catalog, outDirEngine)
        val parsed = JsonParser.parse(jsonOutcome.stdout)
        assertEquals("frames_out", parsed["shots"]?.asArrayOrNull()?.items?.firstOrNull()?.get("outDir")?.asStringOrNull())

        val mutuallyExclusive = SnapshotCli.execute(SnapshotArgs(plan = "p.json", scriptPath = "s.json"), catalog, outDirEngine)
        assertEquals(1, mutuallyExclusive.exitCode)
        assertTrue(mutuallyExclusive.stderr.startsWith("snapshot error:"))

        val boomEngine = object : SnapshotEngine {
            override fun renderShot(catalog: SnapshotCatalog, shot: ResolvedShot): ShotCaptureOutput = error("unused")
            override fun runPlan(catalog: SnapshotCatalog, shots: List<ResolvedShot>, onProgress: ((ShotResult) -> Unit)?): List<ShotResult> {
                throw IllegalStateException("boom")
            }
            override fun runScript(catalog: SnapshotCatalog, args: SnapshotArgs): List<ShotResult> = emptyList()
        }
        val boom = SnapshotCli.execute(SnapshotArgs(snap = "a.png"), catalog, boomEngine)
        assertEquals(1, boom.exitCode)
        assertTrue(boom.stderr.contains("IllegalStateException"))
        assertTrue(boom.stderr.contains("boom"))

        val cancelEngine = object : SnapshotEngine {
            override fun renderShot(catalog: SnapshotCatalog, shot: ResolvedShot): ShotCaptureOutput = error("unused")
            override fun runPlan(catalog: SnapshotCatalog, shots: List<ResolvedShot>, onProgress: ((ShotResult) -> Unit)?): List<ShotResult> {
                throw CancellationException("cancelled")
            }
            override fun runScript(catalog: SnapshotCatalog, args: SnapshotArgs): List<ShotResult> = emptyList()
        }
        assertFailsWith<CancellationException> {
            SnapshotCli.execute(SnapshotArgs(snap = "a.png"), catalog, cancelEngine)
        }
    }

    @Test
    fun resolveNodeByKeyMatchesMergedTextLinesAndContentDescriptionSegments() {
        val labelOnly = node(id = 1, path = "root/header", text = "Daylight\nPreview", clickable = false)
        val toggleRow = node(id = 2, path = "root/row", text = "Daylight\nOff", clickable = true)
        val descRow = node(id = 3, path = "root/desc", contentDescription = "Close, Dismiss", clickable = true)
        val secretRow = node(id = 4, path = "root/pw", text = "Secret\nValue", isPassword = true, clickable = true)
        val t = tree(listOf(labelOnly, toggleRow, descRow, secretRow))

        // Prefers interactive merged-text row over non-interactive match; never partial-matches substring.
        assertEquals(2, resolveNodeByKey(t, "Daylight")?.id)
        assertEquals(2, resolveNodeByKey(t, "Off")?.id)
        assertEquals(3, resolveNodeByKey(t, "Dismiss")?.id)
        assertEquals(null, resolveNodeByKey(t, "Light"))
        assertEquals(null, resolveNodeByKey(t, "Secret"))
    }
}

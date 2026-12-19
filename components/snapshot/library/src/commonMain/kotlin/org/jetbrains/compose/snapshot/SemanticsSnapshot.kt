package org.jetbrains.compose.snapshot

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** Snapshot representation of a single Compose [SemanticsNode]. */
data class SemanticsNodeSnapshot(
    val id: Int,
    val path: String,
    val testTag: String?,
    val role: String?,
    val boundsDp: List<Double>,
    val boundsPx: List<Int>,
    val text: String?,
    val editableText: String?,
    val contentDescription: String?,
    val stateDescription: String?,
    val focused: Boolean,
    val enabled: Boolean,
    val selected: Boolean?,
    val toggleableState: String?,
    val clickable: Boolean,
    val scrollable: Boolean,
    val isPassword: Boolean,
    val isHidden: Boolean,
    val actions: List<String>,
    val clipped: Boolean,
    val outOfBounds: Boolean,
    val childrenIds: List<Int>,
) {
    fun toJson(): JsonValue = jsonObject {
        put("id", id)
        put("path", path)
        if (testTag != null) put("testTag", testTag)
        if (role != null) put("role", role)
        putArray("boundsDp") { boundsDp.forEach { add(it) } }
        putArray("boundsPx") { boundsPx.forEach { add(it) } }
        if (!isPassword && text != null) put("text", text)
        if (!isPassword && editableText != null) put("editableText", editableText)
        if (contentDescription != null) put("contentDescription", contentDescription)
        if (stateDescription != null) put("stateDescription", stateDescription)
        put("focused", focused)
        put("enabled", enabled)
        if (selected != null) put("selected", selected)
        if (toggleableState != null) put("toggleableState", toggleableState)
        put("clickable", clickable)
        put("scrollable", scrollable)
        if (isPassword) put("isPassword", true)
        if (isHidden) put("isHidden", true)
        putArray("actions") { actions.forEach { add(it) } }
        if (clipped) put("clipped", true)
        if (outOfBounds) put("outOfBounds", true)
        putArray("childrenIds") { childrenIds.forEach { add(it) } }
    }
}

/** Complete semantics tree dump paired with active [SnapshotEnv] metadata and warnings. */
data class SemanticsTreeSnapshot(
    val virtualTimeSeconds: Double,
    val viewportDp: List<Double>,
    val viewportPx: List<Int>,
    val scale: Float,
    val fontScale: Float,
    val deviceId: String,
    val formFactor: String,
    val theme: String,
    val isDark: Boolean,
    val layoutDirection: String,
    val safeAreaDp: SnapshotInsetsDp,
    val keyboardInsetDp: Float,
    val prefer: AccessibilityPreferences,
    val nodes: List<SemanticsNodeSnapshot>,
    val warnings: List<String>,
) {
    fun toJson(): JsonValue = jsonObject {
        put("virtualTimeSeconds", round3(virtualTimeSeconds))
        putArray("viewportDp") { viewportDp.forEach { add(it) } }
        putArray("viewportPx") { viewportPx.forEach { add(it) } }
        put("scale", scale.toDouble())
        put("fontScale", fontScale.toDouble())
        put("deviceId", deviceId)
        put("formFactor", formFactor)
        put("theme", theme)
        put("isDark", isDark)
        put("layoutDirection", layoutDirection)
        put("safeAreaDp", safeAreaDp.toJson())
        put("keyboardInsetDp", round2(keyboardInsetDp))
        put("prefer", prefer.toJson())
        putArray("nodes") { nodes.forEach { add(it.toJson()) } }
        putArray("warnings") { warnings.forEach { add(it) } }
    }
}

/** Single finding emitted by [auditAccessibility]. */
data class A11yIssue(
    val rule: String,
    val severity: String,
    val nodeId: Int,
    val path: String,
    val testTag: String?,
    val message: String,
    val boundsDp: List<Double>,
) {
    fun toJson(): JsonValue = jsonObject {
        put("rule", rule)
        put("severity", severity)
        put("nodeId", nodeId)
        put("path", path)
        if (testTag != null) put("testTag", testTag)
        put("message", message)
        putArray("boundsDp") { boundsDp.forEach { add(it) } }
    }
}

/** Summary report produced by [auditAccessibility]. */
data class A11yAuditReport(
    val passed: Boolean,
    val errorCount: Int,
    val warningCount: Int,
    val issues: List<A11yIssue>,
) {
    fun toJson(): JsonValue = jsonObject {
        put("passed", passed)
        put("errorCount", errorCount)
        put("warningCount", warningCount)
        putArray("issues") { issues.forEach { add(it.toJson()) } }
    }
}

/** Incremental semantics tree diff snapshot for live `tree.diff` RPC responses. */
data class TreeDiffSnapshot(
    val revision: Long,
    val hasPrevious: Boolean,
    val added: List<SemanticsNodeSnapshot>,
    val removedIds: List<Int>,
    val changed: List<JsonValue>,
) {
    fun toJson(): JsonValue = jsonObject {
        put("revision", revision)
        put("hasPrevious", hasPrevious)
        putObject("counts") {
            put("added", added.size)
            put("removed", removedIds.size)
            put("changed", changed.size)
        }
        putArray("added") { added.forEach { add(it.toJson()) } }
        putArray("removedIds") { removedIds.forEach { add(it) } }
        putArray("changed") { changed.forEach { add(it) } }
    }
}

/**
 * Walks all merged and unmerged semantics trees owned by [owners], redacting password text,
 * building stable slash-separated paths, and collecting duplicate-tag / out-of-bounds warnings.
 */
fun captureSemanticsTree(
    owners: Collection<SemanticsOwner>,
    env: SnapshotEnv,
    viewportPx: IntSize,
): SemanticsTreeSnapshot {
    val scale = env.device.scale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val vpW = viewportPx.width.coerceAtLeast(0)
    val vpH = viewportPx.height.coerceAtLeast(0)
    val nodes = ArrayList<SemanticsNodeSnapshot>()
    val seenIds = HashSet<Int>()
    val visitedMerged = HashSet<Int>()
    val visitedUnmerged = HashSet<Int>()
    val warnings = ArrayList<String>()

    fun walkMerged(
        node: SemanticsNode,
        parentPath: String,
        childIndex: Int,
        ancestorPassword: Boolean,
        ancestorHidden: Boolean,
        ownerTag: String,
    ) {
        if (!visitedMerged.add(node.id)) return
        val config = node.config
        val testTag = config.opt(SemanticsProperties.TestTag)
        val segment = when {
            parentPath.isEmpty() -> ownerTag
            !testTag.isNullOrBlank() -> sanitizePathSegment(testTag)
            else -> childIndex.toString()
        }
        val path = if (parentPath.isEmpty()) segment else "$parentPath/$segment"
        val isPassword = ancestorPassword || SemanticsProperties.Password in config
        @Suppress("DEPRECATION")
        val isHidden = ancestorHidden ||
            SemanticsProperties.HideFromAccessibility in config ||
            SemanticsProperties.InvisibleToUser in config
        val children = safeChildren(node)
        val childIds = children.map { it.id }

        if (seenIds.add(node.id)) {
            nodes.add(
                snapshotSingleNode(
                    node = node,
                    config = config,
                    path = path,
                    isPassword = isPassword,
                    isHidden = isHidden,
                    scale = scale,
                    vpW = vpW,
                    vpH = vpH,
                    childrenIds = childIds,
                )
            )
        }
        children.forEachIndexed { idx, child ->
            walkMerged(child, path, idx, isPassword, isHidden, ownerTag)
        }
    }

    // Supplement any unmerged descendants that carry a testTag absent from the merged tree.
    fun walkUnmerged(
        node: SemanticsNode,
        parentPath: String,
        childIndex: Int,
        ancestorPassword: Boolean,
        ancestorHidden: Boolean,
        ownerTag: String,
    ) {
        if (!visitedUnmerged.add(node.id)) return
        val config = node.config
        val testTag = config.opt(SemanticsProperties.TestTag)
        val segment = when {
            parentPath.isEmpty() -> "$ownerTag-unmerged"
            !testTag.isNullOrBlank() -> sanitizePathSegment(testTag)
            else -> childIndex.toString()
        }
        val path = if (parentPath.isEmpty()) segment else "$parentPath/$segment"
        val isPassword = ancestorPassword || SemanticsProperties.Password in config
        @Suppress("DEPRECATION")
        val isHidden = ancestorHidden ||
            SemanticsProperties.HideFromAccessibility in config ||
            SemanticsProperties.InvisibleToUser in config
        val children = safeChildren(node)

        if (node.id !in seenIds && !testTag.isNullOrBlank()) {
            seenIds.add(node.id)
            nodes.add(
                snapshotSingleNode(
                    node = node,
                    config = config,
                    path = path,
                    isPassword = isPassword,
                    isHidden = isHidden,
                    scale = scale,
                    vpW = vpW,
                    vpH = vpH,
                    childrenIds = children.map { it.id },
                )
            )
        }
        children.forEachIndexed { idx, child ->
            walkUnmerged(child, path, idx, isPassword, isHidden, ownerTag)
        }
    }

    owners.forEachIndexed { ownerIdx, owner ->
        val ownerTag = if (owners.size == 1) "root" else "root$ownerIdx"
        val mergedRoot = runCatching { owner.rootSemanticsNode }.getOrNull()
        if (mergedRoot != null) {
            walkMerged(mergedRoot, "", 0, ancestorPassword = false, ancestorHidden = false, ownerTag = ownerTag)
        } else {
            warnings.add("semantics: failed to read rootSemanticsNode for owner #$ownerIdx")
        }
        val unmergedRoot = runCatching { owner.unmergedRootSemanticsNode }.getOrNull()
        if (unmergedRoot != null) {
            walkUnmerged(unmergedRoot, "", 0, ancestorPassword = false, ancestorHidden = false, ownerTag = ownerTag)
        }
    }

    // Collect duplicate testTag and out-of-bounds interactive warnings.
    val tagCounts = LinkedHashMap<String, Int>()
    for (n in nodes) {
        if (!n.isHidden && !n.testTag.isNullOrBlank()) {
            tagCounts[n.testTag] = (tagCounts[n.testTag] ?: 0) + 1
        }
        if (!n.isHidden && n.clickable && n.outOfBounds) {
            warnings.add("out-of-bounds interactive node '${n.testTag ?: n.path}' at boundsDp=${n.boundsDp}")
        }
    }
    for ((tag, count) in tagCounts) {
        if (count > 1) {
            warnings.add("duplicate testTag '$tag' appears $count times")
        }
    }

    return SemanticsTreeSnapshot(
        virtualTimeSeconds = env.virtualTimeSeconds,
        viewportDp = listOf(round2(vpW / scale), round2(vpH / scale)),
        viewportPx = listOf(vpW, vpH),
        scale = scale,
        fontScale = env.fontScale,
        deviceId = env.device.id,
        formFactor = env.device.formFactor.name,
        theme = env.theme.name,
        isDark = env.isDark,
        layoutDirection = env.layoutDirection.name,
        safeAreaDp = env.safeArea,
        keyboardInsetDp = env.keyboardInsetDp,
        prefer = env.preferences,
        nodes = nodes,
        warnings = warnings,
    )
}

/**
 * Resolves a node by [key]: exact `testTag`, then exact `path`, then slash-boundary `path` suffix
 * (preferring visible nodes before hidden fallbacks), then exact `contentDescription`, then exact
 * non-password `text`, then exact line/segment within merged multi-child `text` or
 * `contentDescription` (preferring interactive nodes), then positive numeric `node.id` fallback.
 */
fun resolveNodeByKey(tree: SemanticsTreeSnapshot, key: String): SemanticsNodeSnapshot? {
    val trimmed = key.trim()
    if (trimmed.isEmpty()) return null
    val nodes = tree.nodes
    nodes.firstOrNull { !it.isHidden && it.testTag == trimmed }?.let { return it }
    nodes.firstOrNull { it.testTag == trimmed }?.let { return it }
    nodes.firstOrNull { !it.isHidden && it.path == trimmed }?.let { return it }
    nodes.firstOrNull { it.path == trimmed }?.let { return it }
    val suffix = "/$trimmed"
    nodes.firstOrNull { !it.isHidden && it.path.endsWith(suffix) }?.let { return it }
    nodes.firstOrNull { it.path.endsWith(suffix) }?.let { return it }
    nodes.firstOrNull { !it.isHidden && it.contentDescription == trimmed }?.let { return it }
    nodes.firstOrNull { !it.isHidden && !it.isPassword && it.text == trimmed }?.let { return it }

    fun hasTextLine(node: SemanticsNodeSnapshot): Boolean {
        val t = node.text ?: return false
        return t.indexOf('\n') >= 0 && t.split('\n').any { it.trim() == trimmed }
    }
    fun hasContentDescSegment(node: SemanticsNodeSnapshot): Boolean {
        val cd = node.contentDescription ?: return false
        return cd.indexOf(',') >= 0 && cd.split(',').any { it.trim() == trimmed }
    }
    fun isInteractive(node: SemanticsNodeSnapshot): Boolean =
        node.clickable || node.toggleableState != null

    nodes.firstOrNull { !it.isHidden && !it.isPassword && isInteractive(it) && hasTextLine(it) }?.let { return it }
    nodes.firstOrNull { !it.isHidden && isInteractive(it) && hasContentDescSegment(it) }?.let { return it }
    nodes.firstOrNull { !it.isHidden && !it.isPassword && hasTextLine(it) }?.let { return it }
    nodes.firstOrNull { !it.isHidden && hasContentDescSegment(it) }?.let { return it }

    val asId = trimmed.toIntOrNull()
    if (asId != null && asId > 0) {
        nodes.firstOrNull { !it.isHidden && it.id == asId }?.let { return it }
        nodes.firstOrNull { it.id == asId }?.let { return it }
    }
    return null
}

/** Filters semantics nodes matching all supplied optional predicates. */
fun findNodes(
    tree: SemanticsTreeSnapshot,
    role: String? = null,
    testTag: String? = null,
    textContains: String? = null,
    clickableOnly: Boolean = false,
): List<SemanticsNodeSnapshot> {
    return tree.nodes.filter { node ->
        if (clickableOnly && !node.clickable) return@filter false
        if (role != null && !node.role.equals(role, ignoreCase = true)) return@filter false
        if (testTag != null && node.testTag != testTag) return@filter false
        if (textContains != null) {
            val haystack = buildString {
                if (!node.isPassword) {
                    node.text?.let { append(it).append(' ') }
                    node.editableText?.let { append(it).append(' ') }
                }
                node.contentDescription?.let { append(it).append(' ') }
                node.stateDescription?.let { append(it) }
            }
            if (!haystack.contains(textContains, ignoreCase = true)) return@filter false
        }
        true
    }
}

/**
 * Runs deterministic accessibility checks against [tree]:
 * - `missing-label`
 * - `touch-target-size` (default `44dp` for iOS, `48dp` for Android/mobile/tablet/foldable, `24dp` for desktop)
 * - `duplicate-test-tag`
 * - `out-of-bounds-interactive`
 * - `zero-size-interactive`
 */
fun auditAccessibility(
    tree: SemanticsTreeSnapshot,
    minTouchTargetDp: Float? = null,
    disabledRules: Set<String> = emptySet(),
): A11yAuditReport {
    if (minTouchTargetDp != null) {
        require(minTouchTargetDp.isFinite() && minTouchTargetDp >= 0f) {
            "minTouchTargetDp must be a finite number >= 0, got $minTouchTargetDp"
        }
    }
    val defaultTouchTarget = when (tree.formFactor) {
        FormFactor.Desktop.name, FormFactor.WebDesktop.name -> 24f
        FormFactor.IosPhone.name, FormFactor.IosTablet.name -> 44f
        else -> 48f
    }
    val minTarget = minTouchTargetDp ?: defaultTouchTarget
    val issues = ArrayList<A11yIssue>()
    val byId = tree.nodes.associateBy { it.id }

    fun hasDescendantLabel(root: SemanticsNodeSnapshot): Boolean {
        val visited = HashSet<Int>()
        val queue = ArrayDeque<Int>()
        queue.addAll(root.childrenIds)
        while (queue.isNotEmpty()) {
            val cid = queue.removeFirst()
            if (!visited.add(cid)) continue
            val child = byId[cid] ?: continue
            if (child.isHidden) continue
            if (!child.text.isNullOrBlank() ||
                !child.editableText.isNullOrBlank() ||
                !child.contentDescription.isNullOrBlank() ||
                !child.stateDescription.isNullOrBlank() ||
                child.isPassword
            ) {
                return true
            }
            queue.addAll(child.childrenIds)
        }
        return false
    }

    val seenTags = LinkedHashMap<String, MutableList<SemanticsNodeSnapshot>>()

    for (node in tree.nodes) {
        if (node.isHidden) continue
        if (!node.testTag.isNullOrBlank()) {
            seenTags.getOrPut(node.testTag) { ArrayList() }.add(node)
        }

        val isInteractive = node.clickable || node.toggleableState != null
        if (!isInteractive) continue

        val wDp = node.boundsDp.getOrNull(2) ?: 0.0
        val hDp = node.boundsDp.getOrNull(3) ?: 0.0

        // 1. missing-label
        if ("missing-label" !in disabledRules) {
            val hasOwnLabel = !node.text.isNullOrBlank() ||
                !node.editableText.isNullOrBlank() ||
                !node.contentDescription.isNullOrBlank() ||
                !node.stateDescription.isNullOrBlank() ||
                node.isPassword
            if (!hasOwnLabel && !hasDescendantLabel(node)) {
                issues.add(
                    A11yIssue(
                        rule = "missing-label",
                        severity = "error",
                        nodeId = node.id,
                        path = node.path,
                        testTag = node.testTag,
                        message = "Interactive node has no text, contentDescription, stateDescription, or labeled descendant",
                        boundsDp = node.boundsDp,
                    )
                )
            }
        }

        // 5. zero-size-interactive
        if ("zero-size-interactive" !in disabledRules && (wDp <= 0.0 || hDp <= 0.0)) {
            issues.add(
                A11yIssue(
                    rule = "zero-size-interactive",
                    severity = "error",
                    nodeId = node.id,
                    path = node.path,
                    testTag = node.testTag,
                    message = "Interactive node has zero or empty bounds (${wDp}x${hDp} dp)",
                    boundsDp = node.boundsDp,
                )
            )
        } else if ("touch-target-size" !in disabledRules && (wDp < minTarget || hDp < minTarget)) {
            // 2. touch-target-size (skip if already flagged zero-size)
            issues.add(
                A11yIssue(
                    rule = "touch-target-size",
                    severity = "warning",
                    nodeId = node.id,
                    path = node.path,
                    testTag = node.testTag,
                    message = "Interactive target (${wDp}x${hDp} dp) is smaller than minimum ${minTarget}x${minTarget} dp",
                    boundsDp = node.boundsDp,
                )
            )
        }

        // 4. out-of-bounds-interactive
        if ("out-of-bounds-interactive" !in disabledRules && node.outOfBounds) {
            issues.add(
                A11yIssue(
                    rule = "out-of-bounds-interactive",
                    severity = "warning",
                    nodeId = node.id,
                    path = node.path,
                    testTag = node.testTag,
                    message = "Interactive node lies completely outside viewport bounds ${tree.viewportDp}",
                    boundsDp = node.boundsDp,
                )
            )
        }
    }

    // 3. duplicate-test-tag
    if ("duplicate-test-tag" !in disabledRules) {
        for ((tag, duplicates) in seenTags) {
            if (duplicates.size > 1) {
                for (node in duplicates) {
                    issues.add(
                        A11yIssue(
                            rule = "duplicate-test-tag",
                            severity = "warning",
                            nodeId = node.id,
                            path = node.path,
                            testTag = tag,
                            message = "testTag '$tag' is shared by ${duplicates.size} live nodes",
                            boundsDp = node.boundsDp,
                        )
                    )
                }
            }
        }
    }

    val errorCount = issues.count { it.severity == "error" }
    val warningCount = issues.count { it.severity == "warning" }
    return A11yAuditReport(
        passed = errorCount == 0,
        errorCount = errorCount,
        warningCount = warningCount,
        issues = issues,
    )
}

/** Computes an incremental JSON diff between [previous] and [current] for live `tree.diff`. */
fun computeTreeDiff(
    previous: SemanticsTreeSnapshot?,
    current: SemanticsTreeSnapshot,
    revision: Long,
): JsonValue {
    if (previous == null) {
        return TreeDiffSnapshot(
            revision = revision,
            hasPrevious = false,
            added = current.nodes,
            removedIds = emptyList(),
            changed = emptyList(),
        ).toJson()
    }

    val prevById = previous.nodes.associateBy { it.id }
    val curById = current.nodes.associateBy { it.id }

    val added = ArrayList<SemanticsNodeSnapshot>()
    val changed = ArrayList<JsonValue>()
    val removedIds = ArrayList<Int>()

    for (node in current.nodes) {
        val old = prevById[node.id]
        if (old == null) {
            added.add(node)
        } else {
            val delta = diffSingleNode(old, node)
            if (delta != null) changed.add(delta)
        }
    }
    for (oldNode in previous.nodes) {
        if (oldNode.id !in curById) {
            removedIds.add(oldNode.id)
        }
    }

    return TreeDiffSnapshot(
        revision = revision,
        hasPrevious = true,
        added = added,
        removedIds = removedIds,
        changed = changed,
    ).toJson()
}

private fun diffSingleNode(old: SemanticsNodeSnapshot, cur: SemanticsNodeSnapshot): JsonValue? {
    val changes = LinkedHashMap<String, JsonValue>()
    fun record(field: String, before: JsonValue, after: JsonValue) {
        changes[field] = jsonObject {
            put("from", before)
            put("to", after)
        }
    }
    if (old.path != cur.path) record("path", JsonValue.JsonString(old.path), JsonValue.JsonString(cur.path))
    if (old.testTag != cur.testTag) record("testTag", strOrNull(old.testTag), strOrNull(cur.testTag))
    if (old.role != cur.role) record("role", strOrNull(old.role), strOrNull(cur.role))
    if (old.boundsDp != cur.boundsDp) {
        record(
            "boundsDp",
            jsonArray { old.boundsDp.forEach { add(it) } },
            jsonArray { cur.boundsDp.forEach { add(it) } },
        )
    }
    val oldText = if (old.isPassword) null else old.text
    val curText = if (cur.isPassword) null else cur.text
    if (oldText != curText) {
        record("text", strOrNull(oldText), strOrNull(curText))
    }
    val oldEditable = if (old.isPassword) null else old.editableText
    val curEditable = if (cur.isPassword) null else cur.editableText
    if (oldEditable != curEditable) {
        record("editableText", strOrNull(oldEditable), strOrNull(curEditable))
    }
    if (old.contentDescription != cur.contentDescription) {
        record("contentDescription", strOrNull(old.contentDescription), strOrNull(cur.contentDescription))
    }
    if (old.stateDescription != cur.stateDescription) {
        record("stateDescription", strOrNull(old.stateDescription), strOrNull(cur.stateDescription))
    }
    if (old.focused != cur.focused) record("focused", JsonValue.JsonBool(old.focused), JsonValue.JsonBool(cur.focused))
    if (old.enabled != cur.enabled) record("enabled", JsonValue.JsonBool(old.enabled), JsonValue.JsonBool(cur.enabled))
    if (old.selected != cur.selected) record("selected", boolOrNull(old.selected), boolOrNull(cur.selected))
    if (old.toggleableState != cur.toggleableState) {
        record("toggleableState", strOrNull(old.toggleableState), strOrNull(cur.toggleableState))
    }
    if (old.isPassword != cur.isPassword) {
        record("isPassword", JsonValue.JsonBool(old.isPassword), JsonValue.JsonBool(cur.isPassword))
    }
    if (old.isHidden != cur.isHidden) record("isHidden", JsonValue.JsonBool(old.isHidden), JsonValue.JsonBool(cur.isHidden))
    if (old.clickable != cur.clickable) record("clickable", JsonValue.JsonBool(old.clickable), JsonValue.JsonBool(cur.clickable))
    if (old.scrollable != cur.scrollable) record("scrollable", JsonValue.JsonBool(old.scrollable), JsonValue.JsonBool(cur.scrollable))
    if (old.actions != cur.actions) {
        record(
            "actions",
            jsonArray { old.actions.forEach { add(it) } },
            jsonArray { cur.actions.forEach { add(it) } },
        )
    }
    if (old.clipped != cur.clipped) record("clipped", JsonValue.JsonBool(old.clipped), JsonValue.JsonBool(cur.clipped))
    if (old.outOfBounds != cur.outOfBounds) {
        record("outOfBounds", JsonValue.JsonBool(old.outOfBounds), JsonValue.JsonBool(cur.outOfBounds))
    }
    if (old.childrenIds != cur.childrenIds) {
        record(
            "childrenIds",
            jsonArray { old.childrenIds.forEach { add(it) } },
            jsonArray { cur.childrenIds.forEach { add(it) } },
        )
    }

    if (changes.isEmpty()) return null
    return jsonObject {
        put("id", cur.id)
        put("path", cur.path)
        if (cur.testTag != null) put("testTag", cur.testTag)
        put("changes", JsonValue.JsonObject(changes))
    }
}

private fun snapshotSingleNode(
    node: SemanticsNode,
    config: SemanticsConfiguration,
    path: String,
    isPassword: Boolean,
    isHidden: Boolean,
    scale: Float,
    vpW: Int,
    vpH: Int,
    childrenIds: List<Int>,
): SemanticsNodeSnapshot {
    val rect = runCatching { node.boundsInRoot }.getOrNull()
    val size = runCatching { node.size }.getOrNull() ?: IntSize.Zero
    val left = rect?.left?.takeIf { it.isFinite() } ?: 0f
    val top = rect?.top?.takeIf { it.isFinite() } ?: 0f
    val width = rect?.width?.takeIf { it.isFinite() && it >= 0f } ?: 0f
    val height = rect?.height?.takeIf { it.isFinite() && it >= 0f } ?: 0f

    val boundsDp = listOf(round2(left / scale), round2(top / scale), round2(width / scale), round2(height / scale))
    val boundsPx = listOf(left.roundToInt(), top.roundToInt(), width.roundToInt(), height.roundToInt())

    val right = left + width
    val bottom = top + height
    val outOfBounds = vpW > 0 && vpH > 0 && (right <= 0f || bottom <= 0f || left >= vpW.toFloat() || top >= vpH.toFloat())
    val clipped = size.width > 0 && size.height > 0 &&
        (width + 0.5f < size.width.toFloat() || height + 0.5f < size.height.toFloat())

    val testTag = config.opt(SemanticsProperties.TestTag)
    val role = config.opt(SemanticsProperties.Role)?.toString()
    val text = if (isPassword) {
        null
    } else {
        config.opt(SemanticsProperties.Text)?.joinToString("\n") { it.text }?.takeIf { it.isNotEmpty() }
    }
    val editableText = if (isPassword) {
        null
    } else {
        (config.opt(SemanticsProperties.EditableText) ?: config.opt(SemanticsProperties.InputText))?.text
    }
    val contentDescription = config.opt(SemanticsProperties.ContentDescription)
        ?.joinToString(", ")
        ?.takeIf { it.isNotEmpty() }
    val stateDescription = config.opt(SemanticsProperties.StateDescription)
    val focused = config.opt(SemanticsProperties.Focused) ?: false
    val enabled = SemanticsProperties.Disabled !in config
    val selected = config.opt(SemanticsProperties.Selected)
    val toggleableState = config.opt(SemanticsProperties.ToggleableState)?.name

    val actions = collectActions(config)
    val clickable = SemanticsActions.OnClick in config || SemanticsActions.OnLongClick in config
    val scrollable = SemanticsActions.ScrollBy in config ||
        SemanticsActions.ScrollByOffset in config ||
        SemanticsActions.ScrollToIndex in config ||
        SemanticsProperties.VerticalScrollAxisRange in config ||
        SemanticsProperties.HorizontalScrollAxisRange in config

    return SemanticsNodeSnapshot(
        id = node.id,
        path = path,
        testTag = testTag,
        role = role,
        boundsDp = boundsDp,
        boundsPx = boundsPx,
        text = text,
        editableText = editableText,
        contentDescription = contentDescription,
        stateDescription = stateDescription,
        focused = focused,
        enabled = enabled,
        selected = selected,
        toggleableState = toggleableState,
        clickable = clickable,
        scrollable = scrollable,
        isPassword = isPassword,
        isHidden = isHidden,
        actions = actions,
        clipped = clipped,
        outOfBounds = outOfBounds,
        childrenIds = childrenIds,
    )
}

private fun collectActions(config: SemanticsConfiguration): List<String> {
    val actions = ArrayList<String>()
    if (SemanticsActions.OnClick in config) actions.add("onClick")
    if (SemanticsActions.OnLongClick in config) actions.add("onLongClick")
    if (SemanticsActions.ScrollBy in config) actions.add("scrollBy")
    if (SemanticsActions.ScrollByOffset in config) actions.add("scrollByOffset")
    if (SemanticsActions.ScrollToIndex in config) actions.add("scrollToIndex")
    if (SemanticsActions.SetProgress in config) actions.add("setProgress")
    if (SemanticsActions.SetSelection in config) actions.add("setSelection")
    if (SemanticsActions.SetText in config) actions.add("setText")
    if (SemanticsActions.InsertTextAtCursor in config) actions.add("insertTextAtCursor")
    if (SemanticsActions.OnImeAction in config) actions.add("onImeAction")
    if (SemanticsActions.CopyText in config) actions.add("copyText")
    if (SemanticsActions.CutText in config) actions.add("cutText")
    if (SemanticsActions.PasteText in config) actions.add("pasteText")
    if (SemanticsActions.Expand in config) actions.add("expand")
    if (SemanticsActions.Collapse in config) actions.add("collapse")
    if (SemanticsActions.Dismiss in config) actions.add("dismiss")
    if (SemanticsActions.RequestFocus in config) actions.add("requestFocus")
    if (SemanticsActions.PageUp in config) actions.add("pageUp")
    if (SemanticsActions.PageLeft in config) actions.add("pageLeft")
    if (SemanticsActions.PageDown in config) actions.add("pageDown")
    if (SemanticsActions.PageRight in config) actions.add("pageRight")
    config.opt(SemanticsActions.CustomActions)?.forEach { ca ->
        actions.add("custom:${ca.label}")
    }
    return actions
}

private fun safeChildren(node: SemanticsNode): List<SemanticsNode> =
    runCatching { node.children }.getOrDefault(emptyList())

private fun sanitizePathSegment(raw: String): String =
    raw.trim().replace('/', '_')

private fun <T> SemanticsConfiguration.opt(key: SemanticsPropertyKey<T>): T? =
    getOrElseNullable(key) { null }

private fun strOrNull(v: String?): JsonValue =
    if (v == null) JsonValue.JsonNull else JsonValue.JsonString(v)

private fun boolOrNull(v: Boolean?): JsonValue =
    if (v == null) JsonValue.JsonNull else JsonValue.JsonBool(v)

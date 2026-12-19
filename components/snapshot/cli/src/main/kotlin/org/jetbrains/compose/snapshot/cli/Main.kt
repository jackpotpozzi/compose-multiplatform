/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jetbrains.compose.snapshot.cli

import java.io.PrintStream
import java.util.Locale
import kotlin.system.exitProcess
import org.jetbrains.compose.snapshot.DevicePresets
import org.jetbrains.compose.snapshot.JsonParser
import org.jetbrains.compose.snapshot.JsonValue
import org.jetbrains.compose.snapshot.SnapshotIo
import org.jetbrains.compose.snapshot.composeStrip
import org.jetbrains.compose.snapshot.diffImages
import org.jetbrains.compose.snapshot.inspect.DEFAULT_WAIT_TIMEOUT_S
import org.jetbrains.compose.snapshot.inspect.MAX_RESIZE_DIMENSION
import org.jetbrains.compose.snapshot.jsonObject

private const val TOP_LEVEL_HELP = """Compose Snapshot & Live Inspect CLI.

Usage:
  compose-snapshot inspect [--socket <path>] [--compact] <subcommand> [options]
  compose-snapshot diff <baseline.png> <actual.png> [--out <diff.png>] [--threshold <pct>] [--tolerance <0-255>] [--json]
  compose-snapshot strip <img1.png> <img2.png> ... --out <strip.png> [--cols <N>] [--gap <px>]
  compose-snapshot devices [--json]
  compose-snapshot --help

Inspect subcommands:
  hello              Query protocol version, transport, supported methods, and open windows
  windows            List open windows with dimensions, frame counts, revisions, and clock mode
  screens            List registered snapshot catalog screens
  tree               Dump a window's semantics tree and record its revision
  tree-diff          Return an incremental semantics tree delta
  a11y-audit         Audit a window's accessibility tree
  find               Query live semantics nodes by role, testTag/key, text, or clickability
  snap               Capture a window screenshot PNG (file path or --inline base64)
  input              Inject synthetic script events JSON
  action             Dispatch a revision-fenced semantic action
  wait               Wait for a key, text, idle, or frame condition
  clock              Switch clock mode or advance the virtual frame clock
  window.resize      Resize a live window in dp
  window.appearance  Update a live window's theme, font scale, or reduce-motion preference
  quit               Request graceful application shutdown
  call               Send a raw JSON-RPC 2.0 method and JSON object params

Notes:
  Default --socket can also be supplied via COMPOSE_INSPECT_SOCKET.
  Exits non-zero on argument, transport, JSON-RPC, or diff-threshold errors.
"""

private val INSPECT_SUBCOMMAND_HELP: Map<String, String> = mapOf(
    "hello" to "Usage: compose-snapshot inspect [--socket <path>] hello",
    "windows" to "Usage: compose-snapshot inspect [--socket <path>] windows",
    "screens" to "Usage: compose-snapshot inspect [--socket <path>] screens",
    "tree" to "Usage: compose-snapshot inspect [--socket <path>] tree [--window <key>]",
    "tree-diff" to "Usage: compose-snapshot inspect [--socket <path>] tree-diff [--window <key>]",
    "a11y-audit" to "Usage: compose-snapshot inspect [--socket <path>] a11y-audit [--window <key>] [--min-target <dp>] [--disable <rule>]",
    "find" to "Usage: compose-snapshot inspect [--socket <path>] find [--window <key>] [--role <role>] [--test-tag <tag>] [--key <key>] [--text <text>] [--clickable]",
    "snap" to "Usage: compose-snapshot inspect [--socket <path>] snap [--window <key>] [--key <key> | --rect X,Y,W,H] [--inline] [--out <out.png> | <out.png>]",
    "input" to "Usage: compose-snapshot inspect [--socket <path>] input [--window <key>] (<events-json> | --file <path> | --stdin)",
    "action" to "Usage: compose-snapshot inspect [--socket <path>] action [--window <key>] [--revision <N>] (--node-id <id> | --key <key>) [--text <text>] <action>",
    "wait" to "Usage: compose-snapshot inspect [--socket <path>] wait [--window <key>] [--key <key>] [--text <text>] [--idle] [--frame <N>] [--timeout <sec>]",
    "clock" to "Usage: compose-snapshot inspect [--socket <path>] clock [--window <key>] [--mode <wall|virtual>] [--advance <sec>]",
    "window.resize" to "Usage: compose-snapshot inspect [--socket <path>] window.resize [--window <key>] (--width <dp> --height <dp> | <width> <height>)",
    "window.appearance" to "Usage: compose-snapshot inspect [--socket <path>] window.appearance [--window <key>] [--dark | --light | --scheme <dark|light>] [--font-scale <factor>] [--reduce-motion | --no-reduce-motion]",
    "quit" to "Usage: compose-snapshot inspect [--socket <path>] quit [--confirm | --no-confirm]",
    "call" to "Usage: compose-snapshot inspect [--socket <path>] call <method> [--params <json> | --file <path> | --stdin | <json>]",
)

fun main(args: Array<String>) {
    exitProcess(runCli(args, System.out, System.err))
}

/** Testable CLI entry point returning a POSIX-style exit code. */
fun runCli(
    args: Array<String>,
    stdout: PrintStream = System.out,
    stderr: PrintStream = System.err,
): Int {
    if (args.isEmpty() || args[0] == "-h" || args[0] == "--help" || args[0] == "help") {
        stdout.print(TOP_LEVEL_HELP)
        return 0
    }
    return try {
        when (val cmd = args[0]) {
            "inspect" -> runInspectCommand(args.copyOfRange(1, args.size), stdout)
            "diff" -> runDiffCommand(args.copyOfRange(1, args.size), stdout)
            "strip" -> runStripCommand(args.copyOfRange(1, args.size), stdout)
            "devices" -> runDevicesCommand(args.copyOfRange(1, args.size), stdout)
            else -> throw CliUsageException("Unknown command '$cmd'. Run 'compose-snapshot --help' for usage.")
        }
    } catch (e: CliUsageException) {
        stderr.println("error: ${e.message}")
        2
    } catch (e: InspectClientException) {
        stderr.println("error: ${e.message}")
        1
    } catch (t: Throwable) {
        stderr.println("error: ${t.message ?: t::class.simpleName}")
        1
    }
}

private class CliUsageException(message: String) : IllegalArgumentException(message)
private class HelpRequestedException(val text: String) : RuntimeException()

private class ArgCursor(private val args: List<String>) {
    var index: Int = 0
    var endOfOptions: Boolean = false

    fun hasNext(): Boolean = index < args.size
    fun next(): String = args[index++]

    fun nextValue(flag: String, inlineValue: String?): String {
        if (inlineValue != null) return inlineValue
        if (index >= args.size) throw CliUsageException("Option '$flag' requires a value")
        return args[index++]
    }

    fun rejectInlineValue(flag: String, inlineValue: String?) {
        if (inlineValue != null) throw CliUsageException("Option '$flag' does not accept a value")
    }
}

private fun splitFlag(arg: String): Pair<String, String?> {
    val eq = arg.indexOf('=')
    return if (arg.startsWith("--") && eq > 2) {
        arg.substring(0, eq) to arg.substring(eq + 1)
    } else {
        arg to null
    }
}

private fun runDevicesCommand(args: Array<String>, stdout: PrintStream): Int {
    val cursor = ArgCursor(args.toList())
    var asJson = false
    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (cursor.endOfOptions) {
            throw CliUsageException("Unexpected argument '$arg' for 'devices'")
        }
        val (flag, inlineVal) = splitFlag(arg)
        when (flag) {
            "--json" -> {
                cursor.rejectInlineValue(flag, inlineVal)
                asJson = true
            }
            "-h", "--help" -> {
                cursor.rejectInlineValue(flag, inlineVal)
                stdout.println("Usage: compose-snapshot devices [--json]")
                return 0
            }
            else -> throw CliUsageException("Unknown option '$arg' for 'devices'")
        }
    }
    if (asJson) {
        stdout.println(DevicePresets.toJson().toJsonString(pretty = true))
    } else {
        for (profile in DevicePresets.all) {
            val aliasNote = if (profile.aliases.isNotEmpty()) " (aliases: ${profile.aliases.joinToString(", ")})" else ""
            stdout.println(
                "${profile.id.padEnd(20)} ${profile.widthPx}x${profile.heightPx} px " +
                    "(${profile.widthDp.toInt()}x${profile.heightDp.toInt()} dp @ ${profile.scale}x) " +
                    "[${profile.formFactor.name}]$aliasNote"
            )
        }
    }
    return 0
}

private fun runDiffCommand(args: Array<String>, stdout: PrintStream): Int {
    val cursor = ArgCursor(args.toList())
    val positional = ArrayList<String>()
    var outPath: String? = null
    var threshold = 0.0
    var tolerance = 2
    var asJson = false

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    stdout.println(
                        "Usage: compose-snapshot diff <baseline.png> <actual.png> [--out <diff.png>] [--threshold <pct>] [--tolerance <0-255>] [--json]"
                    )
                    return 0
                }
                "--out" -> {
                    outPath = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--threshold" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    threshold = raw.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..100.0 }
                        ?: throw CliUsageException("--threshold must be a finite number in [0, 100], got '$raw'")
                    continue
                }
                "--tolerance" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    tolerance = raw.toIntOrNull()?.takeIf { it in 0..255 }
                        ?: throw CliUsageException("--tolerance must be an integer in [0, 255], got '$raw'")
                    continue
                }
                "--json" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    asJson = true
                    continue
                }
                else -> {
                    if (arg.startsWith("-")) throw CliUsageException("Unknown option '$arg' for 'diff'")
                }
            }
        }
        positional.add(arg)
    }

    if (positional.size != 2) {
        throw CliUsageException("'diff' requires exactly <baseline.png> and <actual.png>")
    }
    val baseline = SnapshotIo.decodePng(SnapshotIo.readBytesFile(positional[0]))
    val actual = SnapshotIo.decodePng(SnapshotIo.readBytesFile(positional[1]))
    val result = diffImages(
        baseline = baseline,
        actual = actual,
        thresholdPercent = threshold,
        channelTolerance = tolerance,
        generateDiffImage = outPath != null,
    )
    val diffImg = result.diffImage
    if (outPath != null && diffImg != null) {
        SnapshotIo.writeBytesFile(outPath, SnapshotIo.encodePng(diffImg))
    }

    if (asJson) {
        val payload = jsonObject {
            put("baseline", positional[0])
            put("actual", positional[1])
            if (outPath != null) put("out", outPath)
            put("threshold", threshold)
            put("tolerance", tolerance)
            result.toJson().asObjectOrNull()?.entries?.forEach { (k, v) -> put(k, v) }
        }
        stdout.println(payload.toJsonString(pretty = true))
    } else {
        val status = if (result.passed) "PASS" else "FAIL"
        val pct = String.format(Locale.US, "%.3f", result.diffPercent)
        stdout.println(
            "$status: ${result.diffPixels}/${result.totalPixels} pixels differ " +
                "(${pct}%, maxDelta=${result.maxChannelDelta}, threshold=${threshold}%)" +
                if (outPath != null) " -> $outPath" else ""
        )
    }
    return if (result.passed) 0 else 1
}

private fun runStripCommand(args: Array<String>, stdout: PrintStream): Int {
    val cursor = ArgCursor(args.toList())
    val inputs = ArrayList<String>()
    var outPath: String? = null
    var cols = 6
    var gap = 4

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    stdout.println("Usage: compose-snapshot strip <img1.png> <img2.png> ... --out <strip.png> [--cols <N>] [--gap <px>]")
                    return 0
                }
                "--out" -> {
                    outPath = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--cols" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    cols = raw.toIntOrNull()?.takeIf { it >= 1 }
                        ?: throw CliUsageException("--cols must be a positive integer, got '$raw'")
                    continue
                }
                "--gap" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    gap = raw.toIntOrNull()?.takeIf { it >= 0 }
                        ?: throw CliUsageException("--gap must be a non-negative integer, got '$raw'")
                    continue
                }
                else -> {
                    if (arg.startsWith("-")) throw CliUsageException("Unknown option '$arg' for 'strip'")
                }
            }
        }
        inputs.add(arg)
    }

    if (inputs.isEmpty()) throw CliUsageException("'strip' requires at least one input PNG path")
    val targetOut = outPath ?: throw CliUsageException("'strip' requires --out <strip.png>")

    val tiles = inputs.map { SnapshotIo.decodePng(SnapshotIo.readBytesFile(it)) }
    val strip = composeStrip(tiles, cols = cols, gapPx = gap)
    SnapshotIo.writeBytesFile(targetOut, SnapshotIo.encodePng(strip))
    stdout.println("Wrote strip (${strip.width}x${strip.height}, ${tiles.size} tiles) -> $targetOut")
    return 0
}

private fun runInspectCommand(args: Array<String>, stdout: PrintStream): Int {
    val cursor = ArgCursor(args.toList())
    var socketPath: String? = SnapshotIo.getEnv("COMPOSE_INSPECT_SOCKET")?.takeIf { it.isNotBlank() }
    var compact = false
    var sub: String? = null

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (arg == "--") {
            if (cursor.hasNext()) {
                sub = cursor.next()
            }
            break
        }
        val (flag, inlineVal) = splitFlag(arg)
        when (flag) {
            "--socket" -> socketPath = cursor.nextValue(flag, inlineVal)
            "--compact" -> {
                cursor.rejectInlineValue(flag, inlineVal)
                compact = true
            }
            "-h", "--help" -> {
                cursor.rejectInlineValue(flag, inlineVal)
                stdout.print(TOP_LEVEL_HELP)
                return 0
            }
            else -> {
                if (arg.startsWith("-")) throw CliUsageException("Unknown option '$arg' for 'inspect'")
                sub = arg
                break
            }
        }
    }

    val subcommand = sub
        ?: throw CliUsageException(
            "'inspect' requires a subcommand (hello, windows, screens, tree, tree-diff, a11y-audit, find, snap, input, action, wait, clock, window.resize, window.appearance, quit, call)"
        )
    val subArgs = args.slice(cursor.index until args.size)

    val (method, params) = try {
        buildInspectRequest(subcommand, subArgs)
    } catch (e: HelpRequestedException) {
        stdout.println(e.text)
        return 0
    }

    val endpoint = socketPath
        ?: throw CliUsageException("'inspect' requires --socket <path> or COMPOSE_INSPECT_SOCKET")

    val timeoutMs = if (method == "wait") {
        val waitTimeoutSec = params["timeout"]?.asDoubleOrNull() ?: DEFAULT_WAIT_TIMEOUT_S
        maxOf(
            InspectClient.DEFAULT_TIMEOUT_MS,
            ((waitTimeoutSec + 5.0) * 1000.0).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt(),
        )
    } else {
        InspectClient.DEFAULT_TIMEOUT_MS
    }

    val result = connectValidated(endpoint, timeoutMs).use { client ->
        client.call(method, params)
    }
    stdout.println(result.toJsonString(pretty = !compact))
    return 0
}

private fun connectValidated(endpoint: String, timeoutMs: Int): InspectClient = try {
    InspectClient.connect(endpoint, timeoutMs)
} catch (e: IllegalArgumentException) {
    throw CliUsageException(e.message ?: "Invalid inspect socket endpoint '$endpoint'")
}

private fun buildInspectRequest(sub: String, args: List<String>): Pair<String, JsonValue.JsonObject> {
    return when (sub) {
        "hello" -> "hello" to parseNoArgs(args, "hello")
        "windows" -> "windows" to parseNoArgs(args, "windows")
        "screens" -> "screens" to parseNoArgs(args, "screens")
        "tree" -> "tree" to parseWindowOnly(args, "tree")
        "tree-diff" -> "tree.diff" to parseWindowOnly(args, "tree-diff")
        "a11y-audit" -> "a11y.audit" to parseA11yAuditArgs(args)
        "find" -> "find" to parseFindArgs(args)
        "snap" -> "snap" to parseSnapArgs(args)
        "input" -> "input" to parseInputArgs(args)
        "action" -> "action" to parseActionArgs(args)
        "wait" -> "wait" to parseWaitArgs(args)
        "clock" -> "clock" to parseClockArgs(args)
        "window.resize" -> "window.resize" to parseWindowResizeArgs(args)
        "window.appearance" -> "window.appearance" to parseWindowAppearanceArgs(args)
        "quit" -> "quit" to parseQuitArgs(args)
        "call" -> parseRawCallArgs(args)
        else -> throw CliUsageException("Unknown inspect subcommand '$sub'")
    }
}

private fun throwSubcommandHelp(sub: String): Nothing {
    throw HelpRequestedException(
        INSPECT_SUBCOMMAND_HELP[sub] ?: "Usage: compose-snapshot inspect [--socket <path>] $sub"
    )
}

private fun parseNoArgs(args: List<String>, sub: String): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            if (flag == "-h" || flag == "--help") {
                cursor.rejectInlineValue(flag, inlineVal)
                throwSubcommandHelp(sub)
            }
        }
        throw CliUsageException("Unknown option '$arg' for 'inspect $sub'")
    }
    return JsonValue.JsonObject(emptyMap())
}

private fun parseWindowOnly(args: List<String>, sub: String): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp(sub)
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
            }
        }
        throw CliUsageException("Unknown option '$arg' for 'inspect $sub'")
    }
    return jsonObject { if (window != null) put("window", window) }
}

private fun parseA11yAuditArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var minTargetDp: Double? = null
    val disabled = ArrayList<String>()
    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("a11y-audit")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--min-target" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    minTargetDp = raw.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                        ?: throw CliUsageException("--min-target must be a non-negative finite number, got '$raw'")
                    continue
                }
                "--disable" -> {
                    disabled.add(cursor.nextValue(flag, inlineVal))
                    continue
                }
            }
        }
        throw CliUsageException("Unknown option '$arg' for 'inspect a11y-audit'")
    }
    return jsonObject {
        if (window != null) put("window", window)
        if (minTargetDp != null) put("minTargetDp", minTargetDp)
        if (disabled.isNotEmpty()) putArray("disabledRules") { disabled.forEach { add(it) } }
    }
}

private fun parseFindArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var role: String? = null
    var testTag: String? = null
    var key: String? = null
    var text: String? = null
    var clickableOnly = false
    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("find")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--role" -> {
                    role = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--test-tag" -> {
                    testTag = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--key" -> {
                    key = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--text" -> {
                    text = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--clickable" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    clickableOnly = true
                    continue
                }
            }
        }
        throw CliUsageException("Unknown option '$arg' for 'inspect find'")
    }
    return jsonObject {
        if (window != null) put("window", window)
        if (role != null) put("role", role)
        if (testTag != null) put("testTag", testTag)
        if (key != null) put("key", key)
        if (text != null) put("text", text)
        if (clickableOnly) put("clickableOnly", true)
    }
}

private fun parseSnapArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var path: String? = null
    var inline = false
    var key: String? = null
    var rect: DoubleArray? = null

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("snap")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--inline" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    inline = true
                    continue
                }
                "--key" -> {
                    key = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--rect" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    val parts = raw.split(',').map { it.trim() }
                    if (parts.size != 4) throw CliUsageException("--rect must be X,Y,W,H in dp, got '$raw'")
                    rect = DoubleArray(4) { idx ->
                        parts[idx].toDoubleOrNull()?.takeIf { it.isFinite() && it.toFloat().isFinite() }
                            ?: throw CliUsageException("Invalid number '${parts[idx]}' in --rect '$raw'")
                    }
                    continue
                }
                "--out" -> {
                    path = cursor.nextValue(flag, inlineVal)
                    continue
                }
                else -> {
                    if (arg.startsWith("-")) throw CliUsageException("Unknown option '$arg' for 'inspect snap'")
                }
            }
        }
        if (path != null) throw CliUsageException("Unexpected extra positional argument '$arg' for 'inspect snap'")
        path = arg
    }
    if (key != null && rect != null) {
        throw CliUsageException("'inspect snap' accepts either --key or --rect, not both")
    }
    if (path == null && !inline) {
        throw CliUsageException("'inspect snap' requires <out.png> or --inline")
    }
    return jsonObject {
        if (window != null) put("window", window)
        if (path != null) put("path", path)
        if (inline) put("inline", true)
        if (key != null) put("key", key)
        if (rect != null) putArray("rect") { rect.forEach { add(it) } }
    }
}

private fun parseInputArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var jsonText: String? = null
    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("input")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--file" -> {
                    if (jsonText != null) throw CliUsageException("Multiple input payloads supplied")
                    jsonText = SnapshotIo.readTextFile(cursor.nextValue(flag, inlineVal))
                    continue
                }
                "--stdin" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    if (jsonText != null) throw CliUsageException("Multiple input payloads supplied")
                    jsonText = SnapshotIo.readStdinText()
                    continue
                }
                else -> {
                    if (arg.startsWith("-")) throw CliUsageException("Unknown option '$arg' for 'inspect input'")
                }
            }
        }
        if (jsonText != null) throw CliUsageException("Multiple input payloads supplied")
        jsonText = arg
    }
    val raw = jsonText ?: throw CliUsageException("'inspect input' requires <events-json>, --file <path>, or --stdin")
    val parsed = try {
        JsonParser.parse(raw)
    } catch (e: IllegalArgumentException) {
        throw CliUsageException("Invalid JSON for 'inspect input': ${e.message}")
    }
    return jsonObject {
        if (window != null) put("window", window)
        when (parsed) {
            is JsonValue.JsonArray -> put("events", parsed)
            is JsonValue.JsonObject -> {
                val innerEvents = parsed["events"]
                if (innerEvents is JsonValue.JsonArray) {
                    put("events", innerEvents)
                } else {
                    put("event", parsed)
                }
            }
            else -> throw CliUsageException("'inspect input' JSON must be an object or array")
        }
    }
}

private fun parseActionArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var revision = 0L
    var nodeId: Int? = null
    var key: String? = null
    var text: String? = null
    var action: String? = null

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("action")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--revision" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    revision = raw.toLongOrNull()?.takeIf { it >= 0L }
                        ?: throw CliUsageException("--revision must be a non-negative integer, got '$raw'")
                    continue
                }
                "--node-id" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    nodeId = raw.toIntOrNull()?.takeIf { it >= 0 }
                        ?: throw CliUsageException("--node-id must be a non-negative integer, got '$raw'")
                    continue
                }
                "--key" -> {
                    key = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--text" -> {
                    text = cursor.nextValue(flag, inlineVal)
                    continue
                }
                else -> {
                    if (arg.startsWith("-")) throw CliUsageException("Unknown option '$arg' for 'inspect action'")
                }
            }
        }
        if (action != null) throw CliUsageException("Unexpected extra positional argument '$arg' for 'inspect action'")
        action = arg
    }
    if (nodeId != null && key != null) {
        throw CliUsageException("'inspect action' accepts either --node-id or --key, not both")
    }
    val actionName = action ?: throw CliUsageException("'inspect action' requires an <action> name")
    if (nodeId == null && key == null) {
        throw CliUsageException("'inspect action' requires --node-id <id> or --key <key>")
    }
    return jsonObject {
        if (window != null) put("window", window)
        put("revision", revision)
        if (nodeId != null) put("nodeId", nodeId)
        if (key != null) put("key", key)
        put("action", actionName)
        if (text != null) put("text", text)
    }
}

private fun parseWaitArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var key: String? = null
    var text: String? = null
    var idle = false
    var frame: Long? = null
    var timeout: Double? = null

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("wait")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--key" -> {
                    key = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--text" -> {
                    text = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--idle" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    idle = true
                    continue
                }
                "--frame" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    frame = raw.toLongOrNull()?.takeIf { it >= 0L }
                        ?: throw CliUsageException("--frame must be a non-negative integer, got '$raw'")
                    continue
                }
                "--timeout" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    timeout = raw.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                        ?: throw CliUsageException("--timeout must be a non-negative finite number, got '$raw'")
                    continue
                }
            }
        }
        throw CliUsageException("Unknown option '$arg' for 'inspect wait'")
    }
    return jsonObject {
        if (window != null) put("window", window)
        if (key != null) put("key", key)
        if (text != null) put("text", text)
        if (idle) put("idle", true)
        if (frame != null) put("frame", frame)
        if (timeout != null) put("timeout", timeout)
    }
}

private fun parseClockArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var mode: String? = null
    var advance: Double? = null

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("clock")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--mode" -> {
                    mode = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--advance" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    advance = raw.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                        ?: throw CliUsageException("--advance must be a non-negative finite number, got '$raw'")
                    continue
                }
            }
        }
        throw CliUsageException("Unknown option '$arg' for 'inspect clock'")
    }
    return jsonObject {
        if (window != null) put("window", window)
        if (mode != null) put("mode", mode)
        if (advance != null) put("advance", advance)
    }
}

private fun parseWindowResizeArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var widthFlag: Double? = null
    var heightFlag: Double? = null
    val positional = ArrayList<Double>()

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("window.resize")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--width" -> {
                    widthFlag = parseResizeDimension(cursor.nextValue(flag, inlineVal), "--width")
                    continue
                }
                "--height" -> {
                    heightFlag = parseResizeDimension(cursor.nextValue(flag, inlineVal), "--height")
                    continue
                }
                else -> {
                    if (arg.startsWith("-")) throw CliUsageException("Unknown option '$arg' for 'inspect window.resize'")
                }
            }
        }
        if (positional.size >= 2) {
            throw CliUsageException("Unexpected extra positional argument '$arg' for 'inspect window.resize'")
        }
        val label = if (positional.isEmpty()) "width" else "height"
        positional.add(parseResizeDimension(arg, label))
    }

    if (positional.isNotEmpty() && (widthFlag != null || heightFlag != null)) {
        throw CliUsageException("'inspect window.resize' accepts either --width/--height or positional <width> <height>, not both")
    }
    val width = widthFlag ?: positional.getOrNull(0)
        ?: throw CliUsageException("'inspect window.resize' requires --width <dp> (or positional <width> <height>)")
    val height = heightFlag ?: positional.getOrNull(1)
        ?: throw CliUsageException("'inspect window.resize' requires --height <dp> (or positional <width> <height>)")

    return jsonObject {
        if (window != null) put("window", window)
        put("width", width)
        put("height", height)
    }
}

private fun parseResizeDimension(raw: String, label: String): Double {
    val max = MAX_RESIZE_DIMENSION.toDouble()
    return raw.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 1.0 && it <= max }
        ?: throw CliUsageException("$label must be a finite number in [1, $MAX_RESIZE_DIMENSION], got '$raw'")
}

private fun parseWindowAppearanceArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var window: String? = null
    var dark: Boolean? = null
    var scheme: String? = null
    var fontScale: Double? = null
    var reduceMotion: Boolean? = null

    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("window.appearance")
                }
                "--window" -> {
                    window = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--dark" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    if (dark == false) throw CliUsageException("Cannot combine --dark and --light")
                    dark = true
                    continue
                }
                "--light" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    if (dark == true) throw CliUsageException("Cannot combine --dark and --light")
                    dark = false
                    continue
                }
                "--scheme" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    if (raw != "dark" && raw != "light") {
                        throw CliUsageException("--scheme must be 'dark' or 'light', got '$raw'")
                    }
                    scheme = raw
                    continue
                }
                "--font-scale" -> {
                    val raw = cursor.nextValue(flag, inlineVal)
                    fontScale = raw.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.25..5.0 }
                        ?: throw CliUsageException("--font-scale must be a finite number in [0.25, 5.0], got '$raw'")
                    continue
                }
                "--reduce-motion" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    if (reduceMotion == false) throw CliUsageException("Cannot combine --reduce-motion and --no-reduce-motion")
                    reduceMotion = true
                    continue
                }
                "--no-reduce-motion" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    if (reduceMotion == true) throw CliUsageException("Cannot combine --reduce-motion and --no-reduce-motion")
                    reduceMotion = false
                    continue
                }
            }
        }
        throw CliUsageException("Unknown option '$arg' for 'inspect window.appearance'")
    }

    if (dark != null && scheme != null) {
        throw CliUsageException("Cannot combine --dark/--light with --scheme")
    }
    if (dark == null && scheme == null && fontScale == null && reduceMotion == null) {
        throw CliUsageException(
            "'inspect window.appearance' requires at least one of --dark, --light, --scheme, --font-scale, --reduce-motion, or --no-reduce-motion"
        )
    }

    return jsonObject {
        if (window != null) put("window", window)
        if (dark != null) put("dark", dark)
        if (scheme != null) put("scheme", scheme)
        if (fontScale != null) put("fontScale", fontScale)
        if (reduceMotion != null) put("reduceMotion", reduceMotion)
    }
}

private fun parseQuitArgs(args: List<String>): JsonValue.JsonObject {
    val cursor = ArgCursor(args)
    var confirm = true
    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("quit")
                }
                "--confirm" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    confirm = true
                    continue
                }
                "--no-confirm" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    confirm = false
                    continue
                }
            }
        }
        throw CliUsageException("Unknown option '$arg' for 'inspect quit'")
    }
    return jsonObject { put("confirm", confirm) }
}

private fun parseRawCallArgs(args: List<String>): Pair<String, JsonValue.JsonObject> {
    val cursor = ArgCursor(args)
    var method: String? = null
    var paramsRaw: String? = null
    while (cursor.hasNext()) {
        val arg = cursor.next()
        if (!cursor.endOfOptions && arg == "--") {
            cursor.endOfOptions = true
            continue
        }
        if (!cursor.endOfOptions) {
            val (flag, inlineVal) = splitFlag(arg)
            when (flag) {
                "-h", "--help" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    throwSubcommandHelp("call")
                }
                "--params" -> {
                    if (method == null) throw CliUsageException("'inspect call' requires a <method> name before --params")
                    if (paramsRaw != null) throw CliUsageException("Multiple params payloads supplied to 'inspect call'")
                    paramsRaw = cursor.nextValue(flag, inlineVal)
                    continue
                }
                "--file" -> {
                    if (method == null) throw CliUsageException("'inspect call' requires a <method> name before --file")
                    if (paramsRaw != null) throw CliUsageException("Multiple params payloads supplied to 'inspect call'")
                    paramsRaw = SnapshotIo.readTextFile(cursor.nextValue(flag, inlineVal))
                    continue
                }
                "--stdin" -> {
                    cursor.rejectInlineValue(flag, inlineVal)
                    if (method == null) throw CliUsageException("'inspect call' requires a <method> name before --stdin")
                    if (paramsRaw != null) throw CliUsageException("Multiple params payloads supplied to 'inspect call'")
                    paramsRaw = SnapshotIo.readStdinText()
                    continue
                }
                else -> {
                    if (arg.startsWith("-")) throw CliUsageException("Unknown option '$arg' for 'inspect call'")
                }
            }
        }
        if (method == null) {
            method = arg
        } else {
            if (paramsRaw != null) throw CliUsageException("Multiple params payloads supplied to 'inspect call'")
            paramsRaw = arg
        }
    }
    val methodName = method ?: throw CliUsageException("'inspect call' requires a <method> name")
    val paramsObj = if (paramsRaw == null) {
        JsonValue.JsonObject(emptyMap())
    } else {
        val parsed = try {
            JsonParser.parse(paramsRaw)
        } catch (e: IllegalArgumentException) {
            throw CliUsageException("Invalid JSON params for 'inspect call': ${e.message}")
        }
        parsed.asObjectOrNull()
            ?: throw CliUsageException("'inspect call' params must be a JSON object")
    }
    return methodName to paramsObj
}

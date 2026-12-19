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

package org.jetbrains.compose.snapshot.inspect

import org.jetbrains.compose.snapshot.JsonParser
import org.jetbrains.compose.snapshot.JsonValue
import org.jetbrains.compose.snapshot.jsonObject

/** Wire protocol identifier advertised by `hello`. */
const val PROTOCOL_NAME: String = "compose-inspect"

/** Current live inspect wire protocol version. */
const val PROTOCOL_VERSION: Int = 2

/** Minimum backwards-compatible wire protocol version supported by this server. */
const val PROTOCOL_MIN_VERSION: Int = 1

/** Maximum byte length of a single newline-delimited JSON-RPC request line (1 MiB). */
const val MAX_REQUEST_BYTES: Int = 1024 * 1024

/** Maximum concurrent client connections accepted by the inspect server. */
const val MAX_CLIENTS: Int = 8

/** Maximum expanded script events accepted in a single `input` request. */
const val MAX_INPUT_EVENTS: Int = 4096

/** Maximum UTF-16 code units allowed in a Win32 local named pipe path (`\\.\pipe\<name>`). */
const val MAX_WINDOWS_PIPE_UNITS: Int = 256

/** Default timeout (seconds) for blocking `wait` calls. */
const val DEFAULT_WAIT_TIMEOUT_S: Double = 10.0

/** Maximum timeout (seconds) accepted by `wait`. */
const val MAX_WAIT_TIMEOUT_S: Double = 300.0

/** Maximum single virtual clock advance step (seconds). */
const val MAX_CLOCK_ADVANCE_S: Double = 60.0

/** Maximum logical dimension accepted by `window.resize`. */
const val MAX_RESIZE_DIMENSION: Float = 16_384f

// Standard JSON-RPC 2.0 error codes.
const val ERR_PARSE: Int = -32700
const val ERR_INVALID_REQUEST: Int = -32600
const val ERR_METHOD_NOT_FOUND: Int = -32601
const val ERR_INVALID_PARAMS: Int = -32602

// Rune-matching application server error codes (-32000..-32099).
const val ERR_OVERLOADED: Int = -32000
const val ERR_WINDOW: Int = -32001
const val ERR_INPUT: Int = -32002
const val ERR_CAPTURE: Int = -32003
const val ERR_TIMEOUT: Int = -32004
const val ERR_SHUTDOWN: Int = -32005
const val ERR_CLOCK: Int = -32006
const val ERR_STALE_REVISION: Int = -32007
const val ERR_ACTION_REJECTED: Int = -32008

/** Supported v2 JSON-RPC method names, advertised by `hello`. */
val SUPPORTED_METHODS: List<String> = listOf(
    "hello",
    "windows",
    "screens",
    "tree",
    "tree.diff",
    "a11y.audit",
    "find",
    "snap",
    "input",
    "action",
    "wait",
    "clock",
    "window.resize",
    "window.appearance",
    "quit",
)

/** Parsed loopback TCP endpoint (`127.0.0.1:<port>` or `[::1]:<port>`). */
data class LoopbackTcpEndpoint(
    val host: String,
    val port: Int,
    val isIpv6: Boolean,
) {
    val display: String get() = if (isIpv6) "[$host]:$port" else "$host:$port"
}

/** Outcome of parsing one newline-delimited JSON-RPC 2.0 request line. */
sealed class InspectParseOutcome {
    /** Blank or whitespace-only line; ignore without sending a reply. */
    data object Empty : InspectParseOutcome()

    /**
     * Validated JSON-RPC request frame.
     * [id] is `null` for notifications (no `"id"` member present), or a `JsonString`, `JsonNumber`,
     * or `JsonNull` for calls expecting a response.
     */
    data class Request(
        val id: JsonValue?,
        val method: String,
        val params: JsonValue.JsonObject = JsonValue.JsonObject(emptyMap()),
    ) : InspectParseOutcome()

    /**
     * Protocol or parameter validation failure.
     * [responseJson] is the serialized JSON-RPC 2.0 error response line, or `null` when the
     * malformed frame was a notification with no `"id"`.
     */
    data class Error(
        val responseJson: String?,
        val code: Int,
        val message: String,
    ) : InspectParseOutcome()
}

/** Parses one UTF-8 JSON-RPC 2.0 request line without throwing on malformed input. */
fun parseRequestLine(line: String): InspectParseOutcome {
    if (utf8ByteLengthBounded(line, MAX_REQUEST_BYTES) > MAX_REQUEST_BYTES) {
        val msg = "request exceeds maximum size of $MAX_REQUEST_BYTES bytes"
        return InspectParseOutcome.Error(
            responseJson = errorResponse(
                id = JsonValue.JsonNull,
                code = ERR_INVALID_REQUEST,
                message = msg,
            ),
            code = ERR_INVALID_REQUEST,
            message = msg,
        )
    }
    val trimmed = line.trim()
    if (trimmed.isEmpty()) {
        return InspectParseOutcome.Empty
    }

    val raw = try {
        JsonParser.parse(trimmed, maxDepth = 64, maxBytes = MAX_REQUEST_BYTES)
    } catch (e: IllegalArgumentException) {
        val msg = "parse error: ${e.message ?: "invalid JSON"}"
        return InspectParseOutcome.Error(
            responseJson = errorResponse(JsonValue.JsonNull, ERR_PARSE, msg),
            code = ERR_PARSE,
            message = msg,
        )
    }

    val obj = raw.asObjectOrNull() ?: run {
        val msg = if (raw is JsonValue.JsonArray) {
            "batch requests are not supported"
        } else {
            "request must be a JSON object"
        }
        return InspectParseOutcome.Error(
            responseJson = errorResponse(JsonValue.JsonNull, ERR_INVALID_REQUEST, msg),
            code = ERR_INVALID_REQUEST,
            message = msg,
        )
    }

    val hasId = obj.entries.containsKey("id")
    val id: JsonValue? = if (!hasId) {
        null
    } else {
        when (val rawId = obj.entries["id"]) {
            is JsonValue.JsonString, is JsonValue.JsonNumber, JsonValue.JsonNull -> rawId
            else -> {
                val msg = "request \"id\" must be a string, number, or null"
                return InspectParseOutcome.Error(
                    responseJson = errorResponse(JsonValue.JsonNull, ERR_INVALID_REQUEST, msg),
                    code = ERR_INVALID_REQUEST,
                    message = msg,
                )
            }
        }
    }

    if (obj["jsonrpc"]?.asStringOrNull() != "2.0") {
        val msg = "request \"jsonrpc\" must be \"2.0\""
        return InspectParseOutcome.Error(
            responseJson = errorResponse(id ?: JsonValue.JsonNull, ERR_INVALID_REQUEST, msg),
            code = ERR_INVALID_REQUEST,
            message = msg,
        )
    }

    val method = obj["method"]?.asStringOrNull()
    if (method.isNullOrEmpty()) {
        val msg = "request \"method\" must be a non-empty string"
        return InspectParseOutcome.Error(
            responseJson = errorResponse(id ?: JsonValue.JsonNull, ERR_INVALID_REQUEST, msg),
            code = ERR_INVALID_REQUEST,
            message = msg,
        )
    }

    if (method !in SUPPORTED_METHODS) {
        val msg = "unknown method '$method'; supported: ${SUPPORTED_METHODS.joinToString(", ")}"
        return InspectParseOutcome.Error(
            responseJson = id?.let { errorResponse(it, ERR_METHOD_NOT_FOUND, msg) },
            code = ERR_METHOD_NOT_FOUND,
            message = msg,
        )
    }

    val params: JsonValue.JsonObject = when (val rawParams = obj.entries["params"]) {
        null, JsonValue.JsonNull -> JsonValue.JsonObject(emptyMap())
        is JsonValue.JsonObject -> rawParams
        else -> {
            val msg = "request \"params\" must be a JSON object"
            return InspectParseOutcome.Error(
                responseJson = id?.let { errorResponse(it, ERR_INVALID_PARAMS, msg) },
                code = ERR_INVALID_PARAMS,
                message = msg,
            )
        }
    }

    return InspectParseOutcome.Request(id = id, method = method, params = params)
}

/** Builds a compact single-line JSON-RPC 2.0 success response. */
fun successResponse(id: JsonValue, result: JsonValue): String = jsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    put("result", result)
}.toJsonString(pretty = false)

/** Builds a compact single-line JSON-RPC 2.0 error response. */
fun errorResponse(
    id: JsonValue,
    code: Int,
    message: String,
    data: JsonValue? = null,
): String = jsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    putObject("error") {
        put("code", code)
        put("message", message)
        if (data != null) {
            put("data", data)
        }
    }
}.toJsonString(pretty = false)

/** Pre-formatted overloaded reply sent by transports when [MAX_CLIENTS] is saturated. */
internal fun overloadedErrorLine(): String = errorResponse(
    id = JsonValue.JsonNull,
    code = ERR_OVERLOADED,
    message = "too many concurrent inspect clients (limit: $MAX_CLIENTS)",
)

/** Builds the `hello` payload JSON object. */
internal fun buildHelloResult(
    transport: String,
    appName: String,
    windowKeys: List<String>,
    defaultWindow: String?,
    screenCount: Int,
    frame: Long,
): JsonValue = jsonObject {
    put("protocol", PROTOCOL_NAME)
    put("version", PROTOCOL_VERSION)
    put("minVersion", PROTOCOL_MIN_VERSION)
    put("transport", transport)
    put("appName", appName)
    put("screenCount", screenCount)
    put("defaultWindow", defaultWindow)
    put("frame", frame)
    putArray("methods") {
        SUPPORTED_METHODS.forEach { add(it) }
    }
    putArray("windows") {
        windowKeys.forEach { add(it) }
    }
}

/**
 * Validates and normalizes a Windows local named-pipe path (`\\.\pipe\<name>`).
 *
 * Enforces parity with Rune's `normalize_windows_pipe_name`:
 * - Rejects empty paths, NUL bytes, and ISO control characters.
 * - Normalizes `/` to `\` and requires an ASCII case-insensitive `\\.\pipe\` prefix
 *   (refusing remote UNC hosts like `\\server\pipe\...` and filesystem paths).
 * - Rejects empty names, leading/trailing backslashes, and empty / `.` / `..` segments.
 * - Enforces a maximum length of [MAX_WINDOWS_PIPE_UNITS] (256) UTF-16 code units.
 */
fun normalizeWindowsPipeName(raw: String): String {
    require(raw.isNotEmpty()) { "named pipe path must not be empty" }
    require('\u0000' !in raw) { "named pipe path must not contain NUL bytes" }
    require(raw.none { it.isISOControl() }) { "named pipe path must not contain control characters" }

    val normalized = raw.replace('/', '\\')
    val dotPrefix = "\\\\.\\pipe\\"
    val extendedPrefix = "\\\\?\\pipe\\"
    val matchedPrefix = when {
        normalized.length >= dotPrefix.length &&
            normalized.regionMatches(0, dotPrefix, 0, dotPrefix.length, ignoreCase = true) -> dotPrefix
        normalized.length >= extendedPrefix.length &&
            normalized.regionMatches(0, extendedPrefix, 0, extendedPrefix.length, ignoreCase = true) -> extendedPrefix
        else -> throw IllegalArgumentException(
            "Windows inspect endpoint must be a local named pipe starting with \\\\.\\pipe\\ (got '$raw')"
        )
    }

    val rest = normalized.substring(matchedPrefix.length)
    if (rest.isEmpty() || rest.startsWith('\\') || rest.endsWith('\\')) {
        throw IllegalArgumentException(
            "Windows pipe name after \\\\.\\pipe\\ must be non-empty without leading or trailing backslashes (got '$raw')"
        )
    }
    val segments = rest.split('\\')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
        throw IllegalArgumentException(
            "Windows pipe path contains invalid empty or relative segment (got '$raw')"
        )
    }

    val canonical = dotPrefix + rest
    if (canonical.length > MAX_WINDOWS_PIPE_UNITS) {
        throw IllegalArgumentException(
            "Windows pipe path length (${canonical.length} UTF-16 units) exceeds limit of $MAX_WINDOWS_PIPE_UNITS"
        )
    }
    return canonical
}

/**
 * Returns `true` if [raw] looks like a Windows named pipe path (`\\.\pipe\...`, `\\?\pipe\...`,
 * or slash-normalized equivalents `//./pipe/...`, `//?/pipe/...`).
 */
fun isWindowsPipeEndpoint(raw: String): Boolean {
    if (raw.length < 9) return false
    val normalizedPrefix = raw.substring(0, 9).replace('/', '\\')
    return normalizedPrefix.equals("\\\\.\\pipe\\", ignoreCase = true) ||
        normalizedPrefix.equals("\\\\?\\pipe\\", ignoreCase = true)
}

/**
 * Parses a strict loopback TCP endpoint (`127.0.0.1:<port>`, `[::1]:<port>`, with optional `tcp://`
 * scheme). Returns `null` if [raw] is not a TCP-style endpoint; throws [IllegalArgumentException] if
 * it uses `tcp:` (with or without `//`), a non-loopback host, or an invalid port.
 */
fun parseLoopbackTcpEndpoint(raw: String): LoopbackTcpEndpoint? {
    require(raw.isNotEmpty()) { "inspect endpoint must not be empty" }
    require('\u0000' !in raw) { "inspect endpoint must not contain NUL bytes" }
    require(raw.none { it.isISOControl() }) { "inspect endpoint must not contain control characters" }

    val hasTcpScheme = raw.startsWith("tcp://", ignoreCase = true)
    if (raw.startsWith("tcp:", ignoreCase = true) && !hasTcpScheme) {
        throw IllegalArgumentException("Invalid TCP loopback endpoint '$raw': expected 'tcp://<host>:<port>'")
    }
    val body = if (hasTcpScheme) raw.substring(6) else raw

    if (!hasTcpScheme) {
        val looksLikeHostPort = body.startsWith("[") ||
            ('/' !in body && '\\' !in body && ':' in body)
        if (!looksLikeHostPort) {
            return null
        }
    }

    val (host, portStr, isIpv6) = if (body.startsWith("[")) {
        val close = body.indexOf(']')
        require(close > 1) { "Invalid IPv6 loopback endpoint '$raw': missing ']'" }
        val h = body.substring(1, close)
        require(close + 1 < body.length && body[close + 1] == ':') {
            "Invalid IPv6 loopback endpoint '$raw': expected ':<port>'"
        }
        Triple(h, body.substring(close + 2), true)
    } else {
        val colon = body.lastIndexOf(':')
        require(colon > 0 && colon < body.length - 1) {
            "Invalid TCP loopback endpoint '$raw': expected '<host>:<port>'"
        }
        Triple(body.substring(0, colon), body.substring(colon + 1), false)
    }

    val isLoopback = if (isIpv6) {
        host == "::1"
    } else {
        host == "127.0.0.1"
    }
    require(isLoopback) {
        "Inspect TCP endpoint must bind strictly to loopback ('127.0.0.1' or '[::1]'), got '$host' in '$raw'"
    }

    require(
        portStr.isNotEmpty() &&
            portStr.all { it in '0'..'9' } &&
            (portStr == "0" || !portStr.startsWith('0'))
    ) {
        "Inspect TCP port must be a canonical decimal integer in 0..65535, got '$portStr' in '$raw'"
    }
    val port = portStr.toIntOrNull()
    require(port != null && port in 0..65535) {
        "Inspect TCP port must be an integer in 0..65535, got '$portStr' in '$raw'"
    }
    return LoopbackTcpEndpoint(host = host, port = port, isIpv6 = isIpv6)
}

/** Validates a Unix domain socket filesystem path. */
fun validateUnixSocketPath(raw: String) {
    require(raw.isNotEmpty()) { "Unix inspect socket path must not be empty" }
    require('\u0000' !in raw) { "Unix inspect socket path must not contain NUL bytes" }
    require(raw.none { it.isISOControl() }) { "Unix inspect socket path must not contain control characters" }
    require(!raw.endsWith('/')) { "Unix inspect socket path must end with a socket filename (got '$raw')" }
}

private fun utf8ByteLengthBounded(text: String, maxBytes: Int): Int {
    var bytes = 0
    var i = 0
    val len = text.length
    while (i < len) {
        val c = text[i]
        val add = when {
            c.code <= 0x7F -> 1
            c.code <= 0x7FF -> 2
            c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate() -> {
                i++
                4
            }
            else -> 3
        }
        bytes += add
        if (bytes > maxBytes) return bytes
        i++
    }
    return bytes
}

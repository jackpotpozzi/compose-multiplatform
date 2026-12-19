package org.jetbrains.compose.snapshot

import kotlin.coroutines.cancellation.CancellationException

/** Raw output produced by rendering one snapshot shot in memory. */
data class ShotCaptureOutput(
    val image: RgbaImage,
    val tree: SemanticsTreeSnapshot,
    val audit: A11yAuditReport?,
    val stripFrames: List<RgbaImage> = emptyList(),
    val treeSnapshots: List<Pair<Double, SemanticsTreeSnapshot>> = emptyList(),
    val warnings: List<String> = emptyList(),
)

/** Summary metadata for one completed snapshot shot written by a [SnapshotEngine]. */
data class ShotResult(
    val index: Int,
    val screenId: String,
    val variant: String?,
    val deviceId: String,
    val widthPx: Int,
    val heightPx: Int,
    val scale: Float,
    val outPath: String?,
    val treePath: String?,
    val auditPath: String?,
    val stripPath: String?,
    val virtualTimeSeconds: Double,
    val wallMs: Double,
    val warnings: List<String> = emptyList(),
    val diffResult: DiffResult? = null,
    val outDir: String? = null,
) {
    fun toJson(): JsonValue = jsonObject {
        put("index", index)
        put("screenId", screenId)
        if (variant != null) put("variant", variant)
        put("deviceId", deviceId)
        put("widthPx", widthPx)
        put("heightPx", heightPx)
        put("scale", scale.toDouble())
        if (outPath != null) put("outPath", outPath)
        if (outDir != null) put("outDir", outDir)
        if (treePath != null) put("treePath", treePath)
        if (auditPath != null) put("auditPath", auditPath)
        if (stripPath != null) put("stripPath", stripPath)
        put("virtualTimeSeconds", round3(virtualTimeSeconds))
        put("wallMs", round2(wallMs))
        putArray("warnings") { warnings.forEach { add(it) } }
        if (diffResult != null) put("diff", diffResult.toJson())
    }
}

/** Platform rendering backend capable of executing single shots, plans, and scripted runs. */
interface SnapshotEngine {
    fun renderShot(catalog: SnapshotCatalog, shot: ResolvedShot): ShotCaptureOutput
    fun runPlan(
        catalog: SnapshotCatalog,
        shots: List<ResolvedShot>,
        onProgress: ((ShotResult) -> Unit)? = null,
    ): List<ShotResult>
    fun runScript(catalog: SnapshotCatalog, args: SnapshotArgs): List<ShotResult>
}

/** Structured result returned by [SnapshotCli.execute]. */
data class CliOutcome(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val results: List<ShotResult> = emptyList(),
)

/**
 * Shared command-line dispatcher for headless snapshots, plan execution, scripted replay,
 * catalog manifests, and device preset listings.
 */
object SnapshotCli {
    /**
     * Checks [args] for headless snapshot/listing/help flags.
     *
     * Returns `null` when no headless snapshot flag is present so normal interactive apps start
     * untouched. Otherwise runs the requested command, writes output to stdout/stderr, and returns
     * the process exit code (`0` on success, `1` on error or visual diff failure).
     */
    fun tryHandle(
        args: Array<String>,
        catalog: SnapshotCatalog,
        engine: SnapshotEngine = createDefaultSnapshotEngine(),
    ): Int? {
        val parsed = try {
            SnapshotArgs.parse(args)
        } catch (e: IllegalArgumentException) {
            SnapshotIo.printStderr("snapshot error: ${e.message ?: "invalid arguments"}\n")
            return 1
        }
        if (!parsed.isHeadlessCommand) return null
        val outcome = execute(parsed, catalog, engine)
        if (outcome.stdout.isNotEmpty()) SnapshotIo.printStdout(outcome.stdout)
        if (outcome.stderr.isNotEmpty()) SnapshotIo.printStderr(outcome.stderr)
        return outcome.exitCode
    }

    /** Executes an already-parsed [SnapshotArgs] request without terminating the process. */
    fun execute(
        args: SnapshotArgs,
        catalog: SnapshotCatalog,
        engine: SnapshotEngine = createDefaultSnapshotEngine(),
    ): CliOutcome {
        return try {
            if (args.plan != null && args.scriptPath != null) {
                throw IllegalArgumentException("--plan and --script are mutually exclusive")
            }
            val isManifestOnly = args.manifestPath != null &&
                args.plan == null &&
                args.scriptPath == null &&
                args.scene == null &&
                args.snap == null &&
                args.treePath == null &&
                args.a11yAuditPath == null &&
                args.stripPath == null &&
                args.outDir == null &&
                args.frames == null
            when {
                args.help -> CliOutcome(exitCode = 0, stdout = SnapshotArgs.helpText())
                args.listDevices -> handleListDevices(args)
                args.listScenes -> handleListScenes(args, catalog)
                isManifestOnly -> handleManifestOnly(args, catalog)
                args.plan != null -> handlePlan(args, catalog, engine)
                args.scriptPath != null -> handleScript(args, catalog, engine)
                else -> handleSingleShot(args, catalog, engine)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            val msg = e.message ?: "invalid arguments"
            CliOutcome(exitCode = 1, stderr = "snapshot error: $msg\n")
        } catch (e: Exception) {
            val typeName = e::class.simpleName ?: "Exception"
            val msg = e.message ?: "unknown error"
            CliOutcome(exitCode = 1, stderr = "snapshot error ($typeName): $msg\n${e.stackTraceToString()}\n")
        }
    }

    private fun handleManifestOnly(args: SnapshotArgs, catalog: SnapshotCatalog): CliOutcome {
        val manifestPath = args.manifestPath!!
        val manifest = catalog.toManifestJson()
        SnapshotIo.ensureParentDirs(manifestPath)
        SnapshotIo.writeTextFile(manifestPath, manifest.toJsonString(pretty = true))
        val stdout = if (args.json) {
            manifest.toJsonString(pretty = true) + "\n"
        } else {
            "Wrote catalog manifest for ${catalog.appName} (${catalog.screens.size} screens) to $manifestPath\n"
        }
        return CliOutcome(exitCode = 0, stdout = stdout)
    }

    private fun handleListDevices(args: SnapshotArgs): CliOutcome {
        val out = if (args.json) {
            DevicePresets.toJson().toJsonString(pretty = true) + "\n"
        } else {
            buildString {
                appendLine("Built-in device presets:")
                for (d in DevicePresets.all) {
                    val aliases = if (d.aliases.isEmpty()) "" else " (aliases: ${d.aliases.joinToString()})"
                    appendLine(
                        "  ${d.id.padEnd(22)} ${d.widthDp.toInt()}x${d.heightDp.toInt()}@${d.scale} " +
                            "[${d.widthPx}x${d.heightPx}px] ${d.formFactor.name}$aliases"
                    )
                }
            }
        }
        return CliOutcome(exitCode = 0, stdout = out)
    }

    private fun handleListScenes(args: SnapshotArgs, catalog: SnapshotCatalog): CliOutcome {
        val manifest = catalog.toManifestJson()
        if (args.manifestPath != null) {
            SnapshotIo.ensureParentDirs(args.manifestPath)
            SnapshotIo.writeTextFile(args.manifestPath, manifest.toJsonString(pretty = true))
        }
        val out = if (args.json) {
            manifest.toJsonString(pretty = true) + "\n"
        } else {
            buildString {
                appendLine("${catalog.appName} screens (${catalog.screens.size}):")
                for (s in catalog.screens) {
                    val variants = if (s.variants.isEmpty()) "" else " variants=[${s.variants.joinToString { it.name }}]"
                    appendLine("  ${s.fullPath.padEnd(28)} ${s.defaultDevice.id} ${s.defaultTheme.name}$variants")
                }
            }
        }
        return CliOutcome(exitCode = 0, stdout = out)
    }

    private fun handlePlan(
        args: SnapshotArgs,
        catalog: SnapshotCatalog,
        engine: SnapshotEngine,
    ): CliOutcome {
        val planPath = args.plan!!
        val jsonText = if (planPath == "-") {
            SnapshotIo.readStdinText()
        } else {
            SnapshotIo.readTextFile(planPath)
        }
        val shots = SnapshotPlanParser.parse(jsonText, args, catalog)
        val results = engine.runPlan(catalog, shots)
        writeManifestIfRequested(args, catalog)
        return formatResultsOutcome(args, results)
    }

    private fun handleScript(
        args: SnapshotArgs,
        catalog: SnapshotCatalog,
        engine: SnapshotEngine,
    ): CliOutcome {
        val results = engine.runScript(catalog, args)
        writeManifestIfRequested(args, catalog)
        return formatResultsOutcome(args, results)
    }

    private fun handleSingleShot(
        args: SnapshotArgs,
        catalog: SnapshotCatalog,
        engine: SnapshotEngine,
    ): CliOutcome {
        val shot = ResolvedShot.fromSingleArgs(args, catalog)
        val results = engine.runPlan(catalog, listOf(shot))
        writeManifestIfRequested(args, catalog)
        return formatResultsOutcome(args, results)
    }

    private fun writeManifestIfRequested(args: SnapshotArgs, catalog: SnapshotCatalog) {
        val manifestPath = args.manifestPath ?: return
        SnapshotIo.ensureParentDirs(manifestPath)
        SnapshotIo.writeTextFile(manifestPath, catalog.toManifestJson().toJsonString(pretty = true))
    }

    private fun formatResultsOutcome(args: SnapshotArgs, results: List<ShotResult>): CliOutcome {
        val anyDiffFailed = results.any { it.diffResult?.passed == false }
        val stdout = if (args.json) {
            jsonObject {
                put("ok", !anyDiffFailed)
                put("count", results.size)
                putArray("shots") { results.forEach { add(it.toJson()) } }
            }.toJsonString(pretty = true) + "\n"
        } else {
            buildString {
                for (r in results) {
                    val dest = r.outPath ?: r.outDir ?: r.stripPath ?: r.treePath ?: r.auditPath ?: "(memory)"
                    val diffNote = r.diffResult?.let { d ->
                        val status = if (d.passed) "PASS" else "FAIL"
                        " diff=$status(${round3(d.diffPercent)}%)"
                    } ?: ""
                    appendLine("[${r.index}] ${r.screenId}${r.variant?.let { ":$it" } ?: ""} @ ${r.deviceId} -> $dest (${round2(r.wallMs)} ms)$diffNote")
                    for (w in r.warnings) {
                        appendLine("  warning: $w")
                    }
                }
            }
        }
        val stderr = if (anyDiffFailed) {
            val failed = results.count { it.diffResult?.passed == false }
            "snapshot diff failed: $failed shot(s) exceeded diff threshold\n"
        } else {
            ""
        }
        return CliOutcome(
            exitCode = if (anyDiffFailed) 1 else 0,
            stdout = stdout,
            stderr = stderr,
            results = results,
        )
    }
}

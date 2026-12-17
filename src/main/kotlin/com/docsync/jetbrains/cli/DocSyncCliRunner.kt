package com.docsync.jetbrains.cli

import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.google.gson.Gson
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import java.io.File
import java.nio.charset.StandardCharsets

data class CliResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
)

object DocSyncCliRunner {

    const val EXIT_CODE_CANCELED = 130
    private const val MAX_FILES_PER_BATCH = 30
    private const val EMPTY_REPORT_JSON =
        """{"checkedEndpoints":0,"driftedEndpoints":0,"breakingCount":0,"warningCount":0,"zombieCount":0,"endpoints":[]}"""
    private val gson = Gson()

    fun resolveExecutable(configured: String): String {
        val raw = configured.trim().ifBlank { "docsync" }
        if (raw != "docsync") return raw

        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val home = System.getProperty("user.home")
        val candidates = if (isWindows) {
            listOf(
                File(home, ".local\\bin\\docsync.exe"),
                File(home, "go\\bin\\docsync.exe")
            )
        } else {
            listOf(
                File("/usr/local/bin/docsync"),
                File(home, ".local/bin/docsync"),
                File(home, "go/bin/docsync")
            )
        }
        for (c in candidates) {
            if (c.isFile && c.canExecute()) return c.absolutePath
        }
        return raw
    }

    fun isNotFoundError(result: CliResult): Boolean {
        if (result.exitCode == 0) return false
        val msg = (result.stderr + "\n" + result.stdout).lowercase()
        if (msg.contains("error=206") || msg.contains("filename or extension is too long")) {
            return false
        }
        return msg.contains("createprocess error=2,") ||
            msg.contains("createprocess error=2 ") ||
            msg.contains("no such file or directory") ||
            (msg.contains("not found") && msg.contains("docsync"))
    }

    fun isOutdatedCliFlagError(result: CliResult): Boolean {
        if (result.exitCode == 0) return false
        val msg = (result.stderr + "\n" + result.stdout).lowercase()
        if (msg.contains("unknown command \"export\"") || msg.contains("unknown command 'export'")) {
            return true
        }
        return msg.contains("unknown flag:") && (
            msg.contains("--check-descriptions") ||
                msg.contains("--target-folder-path") ||
                msg.contains("--apifox-overwrite") ||
                msg.contains("--endpoints-file") ||
                msg.contains("--file") ||
                msg.contains("--no-cache") ||
                msg.contains("--allow-empty-files")
            )
    }

    fun isMatchedZeroEndpointsError(result: CliResult): Boolean {
        if (result.exitCode == 0) return false
        val msg = (result.stderr + "\n" + result.stdout).lowercase()
        return msg.contains("matched 0 endpoints")
    }

    fun checkVersion(project: Project, cliPath: String): CliResult {
        return exec(project, cliPath, listOf("--version"), emptyMap())
    }

    fun runCheck(
        project: Project,
        gitDiffBase: String? = null,
        target: ResolvedTarget? = null,
        fileFilter: String? = null
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val args = mutableListOf("check", "--no-color")
        appendCommonFlags(project, args, svc, target, syncApifox = false)
        if (!fileFilter.isNullOrBlank()) {
            args.addAll(listOf("--file", fileFilter.trim()))
        }
        if (!gitDiffBase.isNullOrBlank()) {
            args.addAll(listOf("--git-diff", gitDiffBase.trim()))
        }
        val env = buildEnv(svc)
        return exec(project, s.cliPath, args, env)
    }

    fun runCheckJson(
        project: Project,
        gitDiffBase: String? = null,
        target: ResolvedTarget? = null,
        noCache: Boolean = false,
        fileFilter: String? = null
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val args = mutableListOf("check", "--format", "json", "--fail-on", "none")
        appendCommonFlags(project, args, svc, target, syncApifox = false)
        if (!fileFilter.isNullOrBlank()) {
            args.addAll(listOf("--file", fileFilter.trim()))
        }
        if (noCache) {
            args.add("--no-cache")
        }
        if (!gitDiffBase.isNullOrBlank()) {
            args.addAll(listOf("--git-diff", gitDiffBase.trim()))
        }
        val env = buildEnv(svc)
        return exec(project, s.cliPath, args, env)
    }

    fun runCheckJsonForFiles(
        project: Project,
        files: List<String>,
        target: ResolvedTarget? = null,
        indicator: ProgressIndicator? = null
    ): CliResult {
        val cleanFiles = files.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanFiles.isEmpty()) {
            return CliResult(0, EMPTY_REPORT_JSON, "")
        }

        if (cleanFiles.size <= MAX_FILES_PER_BATCH) {
            return runCheckJsonForFileBatch(project, cleanFiles, target, indicator)
        }

        val batches = cleanFiles.chunked(MAX_FILES_PER_BATCH)
        var totalChecked = 0
        var totalBreaking = 0
        var totalWarning = 0
        var totalZombie = 0
        val mergedEndpoints = LinkedHashMap<String, EndpointDrift>()

        for ((idx, batch) in batches.withIndex()) {
            if (indicator?.isCanceled == true) {
                return CliResult(EXIT_CODE_CANCELED, "", "Canceled")
            }
            indicator?.text2 = "批次 ${idx + 1}/${batches.size} (${batch.size} 个文件)..."
            val res = runCheckJsonForFileBatch(project, batch, target, indicator)
            if (res.exitCode == EXIT_CODE_CANCELED) {
                return res
            }
            if (res.exitCode != 0 && isNotFoundError(res)) {
                return res
            }
            val parsed = DriftReportParser.parse(res.stdout)
            if (parsed == null) {
                return res
            }
            totalChecked += parsed.checkedEndpoints
            for (ep in parsed.endpoints) {
                mergedEndpoints.putIfAbsent(ep.key, ep)
            }
        }

        val deduped = mergedEndpoints.values.toList()
        for (ep in deduped) {
            when (ep.severity.uppercase()) {
                "BREAKING" -> totalBreaking++
                "WARNING" -> totalWarning++
                "ZOMBIE" -> totalZombie++
            }
        }
        val mergedReport = DriftReport(
            checkedEndpoints = totalChecked,
            driftedEndpoints = deduped.size,
            breakingCount = totalBreaking,
            warningCount = totalWarning,
            zombieCount = totalZombie,
            endpoints = deduped
        )
        return CliResult(0, gson.toJson(mergedReport), "")
    }

    private fun runCheckJsonForFileBatch(
        project: Project,
        batchFiles: List<String>,
        target: ResolvedTarget?,
        indicator: ProgressIndicator?
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val env = buildEnv(svc)

        fun buildArgs(includeAllowEmpty: Boolean): List<String> {
            val args = mutableListOf("check", "--format", "json", "--fail-on", "none")
            if (includeAllowEmpty) {
                args.add("--allow-empty-files")
            }
            appendCommonFlags(project, args, svc, target, syncApifox = false)
            for (f in batchFiles) {
                args.addAll(listOf("--file", f))
            }
            return args
        }

        var res = exec(project, s.cliPath, buildArgs(includeAllowEmpty = true), env, indicator, timeoutMs = 30_000)
        if (res.exitCode == EXIT_CODE_CANCELED) return res

        val errMsg = (res.stderr + "\n" + res.stdout).lowercase()
        if (res.exitCode != 0 && errMsg.contains("unknown flag:") && errMsg.contains("--allow-empty-files")) {
            res = exec(project, s.cliPath, buildArgs(includeAllowEmpty = false), env, indicator, timeoutMs = 30_000)
            if (res.exitCode == EXIT_CODE_CANCELED) return res
        }

        if (isMatchedZeroEndpointsError(res)) {
            return CliResult(0, EMPTY_REPORT_JSON, "")
        }
        return res
    }

    fun runExport(
        project: Project,
        endpointKey: String? = null,
        target: ResolvedTarget? = null,
        fileFilter: String? = null,
        indicator: ProgressIndicator? = null
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val args = mutableListOf("export", "--format", "json")
        appendSrcFlag(project, args, svc, target)
        if (!fileFilter.isNullOrBlank()) {
            args.addAll(listOf("--file", fileFilter.trim()))
        }
        if (!endpointKey.isNullOrBlank()) {
            args.addAll(listOf("--endpoints", endpointKey.trim()))
        }
        if (s.uiLang.isNotBlank() && s.uiLang != "auto") {
            args.addAll(listOf("--ui-lang", s.uiLang))
        }
        return exec(project, s.cliPath, args, emptyMap(), indicator, timeoutMs = 30_000)
    }

    fun runPatch(
        project: Project,
        endpointFilter: String? = null,
        syncApifox: Boolean = false,
        dryRun: Boolean = false,
        target: ResolvedTarget? = null,
        fileFilter: String? = null
    ): CliResult {
        val filters = if (endpointFilter.isNullOrBlank()) emptyList() else listOf(endpointFilter)
        return runPatchMultiple(project, filters, syncApifox, dryRun, target, fileFilter)
    }

    fun runPatchMultiple(
        project: Project,
        endpointFilters: List<String>,
        syncApifox: Boolean = false,
        dryRun: Boolean = false,
        target: ResolvedTarget? = null,
        fileFilter: String? = null,
        indicator: ProgressIndicator? = null
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val args = mutableListOf("patch", "--format", "json")
        appendCommonFlags(project, args, svc, target, syncApifox = syncApifox)
        if (!fileFilter.isNullOrBlank()) {
            args.addAll(listOf("--file", fileFilter.trim()))
        }
        val cleanFilters = endpointFilters.map { it.trim() }.filter { it.isNotEmpty() }
        var tempEndpointsFile: File? = null
        try {
            if (cleanFilters.size > 20) {
                val f = File.createTempFile("docsync-endpoints-", ".txt")
                f.writeText(cleanFilters.joinToString("\n") + "\n", StandardCharsets.UTF_8)
                tempEndpointsFile = f
                args.addAll(listOf("--endpoints-file", f.absolutePath))
            } else {
                for (ep in cleanFilters) {
                    args.addAll(listOf("--endpoints", ep))
                }
            }
            if (syncApifox) {
                args.add("--sync-apifox")
                if (dryRun) args.add("--dry-run")
                val folderVal = (target?.apifoxTargetFolderId?.ifBlank { null } ?: s.apifoxTargetFolderId).trim()
                if (folderVal.isNotBlank()) {
                    if (folderVal.all { it.isDigit() }) {
                        args.addAll(listOf("--target-folder", folderVal))
                    } else {
                        args.addAll(listOf("--target-folder-path", folderVal))
                    }
                }
                val overwrite = s.apifoxOverwriteBehavior.trim().uppercase()
                if (overwrite.isNotBlank() && overwrite != "OVERWRITE_EXISTING") {
                    args.addAll(listOf("--apifox-overwrite", overwrite))
                }
            }
            val env = buildEnv(svc)
            return exec(project, s.cliPath, args, env, indicator)
        } finally {
            tempEndpointsFile?.delete()
        }
    }

    private fun appendSrcFlag(
        project: Project,
        args: MutableList<String>,
        svc: DocSyncSettings,
        target: ResolvedTarget?
    ) {
        val s = svc.state
        val srcDir = target?.srcDir?.ifBlank { null } ?: s.srcDir
        if (srcDir.isNotBlank()) {
            args.addAll(listOf("--src", srcDir))
        } else {
            val base = project.basePath
            if (!base.isNullOrBlank()) {
                val hasRc = File(base, ".docsyncrc.yaml").isFile || File(base, ".docsyncrc.yml").isFile
                if (!hasRc) {
                    args.addAll(listOf("--src", base))
                }
            }
        }
    }

    private fun appendCommonFlags(
        project: Project,
        args: MutableList<String>,
        svc: DocSyncSettings,
        target: ResolvedTarget?,
        syncApifox: Boolean
    ) {
        val s = svc.state
        appendSrcFlag(project, args, svc, target)

        val sourceType = svc.effectiveDocSourceType()
        when (sourceType) {
            "spec" -> if (s.specPath.isNotBlank()) {
                args.addAll(listOf("--spec", s.specPath))
            }
            "spec_url" -> if (s.specUrl.isNotBlank()) {
                args.addAll(listOf("--spec-url", s.specUrl))
            }
            "apifox" -> if (s.apifoxProjectId.isNotBlank()) {
                args.addAll(listOf("--apifox-project", s.apifoxProjectId))
            }
            "config" -> {
                // Use .docsyncrc.yaml without overriding doc source
            }
        }

        if (syncApifox && s.apifoxProjectId.isNotBlank() && !args.contains("--apifox-project")) {
            args.addAll(listOf("--apifox-project", s.apifoxProjectId))
        }
        val moduleId = target?.apifoxModuleId?.ifBlank { null } ?: s.apifoxModuleId
        if (moduleId.isNotBlank() && (sourceType == "apifox" || syncApifox)) {
            args.addAll(listOf("--apifox-module", moduleId))
        }
        if (s.apifoxBaseUrl.isNotBlank() && (sourceType == "apifox" || syncApifox)) {
            args.addAll(listOf("--apifox-base-url", s.apifoxBaseUrl))
        }
        if (s.uiLang.isNotBlank() && s.uiLang != "auto") {
            args.addAll(listOf("--ui-lang", s.uiLang))
        }
        if (s.checkDescriptions) {
            args.add("--check-descriptions")
        }
    }

    private fun buildEnv(svc: DocSyncSettings): Map<String, String> {
        val token = svc.getApifoxToken()
        return if (token.isNotBlank()) mapOf("APIFOX_ACCESS_TOKEN" to token) else emptyMap()
    }

    private fun exec(
        project: Project,
        cliPath: String,
        args: List<String>,
        extraEnv: Map<String, String>,
        indicator: ProgressIndicator? = null,
        timeoutMs: Int = 60_000
    ): CliResult {
        return try {
            val exe = resolveExecutable(cliPath)
            val cmd = GeneralCommandLine(exe)
                .withParameters(args)
                .withCharset(StandardCharsets.UTF_8)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            project.basePath?.let { cmd.withWorkDirectory(it) }
            extraEnv.forEach { (k, v) -> cmd.withEnvironment(k, v) }

            val handler = CapturingProcessHandler(cmd)
            val output = if (indicator != null) {
                handler.runProcessWithProgressIndicator(indicator, timeoutMs, true)
            } else {
                handler.runProcess(timeoutMs)
            }
            when {
                output.isCancelled -> CliResult(EXIT_CODE_CANCELED, output.stdout, "DocSync CLI canceled")
                output.isTimeout -> CliResult(2, output.stdout, "DocSync CLI timed out after ${timeoutMs / 1000}s")
                else -> CliResult(output.exitCode, output.stdout, output.stderr)
            }
        } catch (e: Exception) {
            CliResult(2, "", e.message ?: e.toString())
        }
    }
}

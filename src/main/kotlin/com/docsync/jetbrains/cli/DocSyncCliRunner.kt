package com.docsync.jetbrains.cli

import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.PlatformTokens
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

data class CommandSpec(
    val args: List<String>,
    val env: Map<String, String>
)

object DocSyncCliRunner {

    const val EXIT_CODE_CANCELED = 130
    const val EXIT_CODE_CONFIG_CHANGED = 131
    private const val MAX_FILES_PER_BATCH = 30
    private const val EMPTY_REPORT_JSON =
        """{"checkedEndpoints":0,"driftedEndpoints":0,"breakingCount":0,"warningCount":0,"zombieCount":0,"endpoints":[]}"""
    private val gson = Gson()

    private val OUTDATED_FLAG_TOKENS = listOf(
        "--check-descriptions",
        "--target-folder-path",
        "--apifox-overwrite",
        "--endpoints-file",
        "--file",
        "--no-cache",
        "--allow-empty-files",
        "--postman-collection",
        "--postman-base-url",
        "--sync-postman",
        "--yapi-url",
        "--yapi-project",
        "--yapi-cat",
        "--yapi-merge",
        "--sync-yapi",
        "--apipost-project",
        "--apipost-url",
        "--apipost-overwrite",
        "--sync-apipost",
        "--sync"
    )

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
        return msg.contains("unknown flag:") && OUTDATED_FLAG_TOKENS.any { msg.contains(it) }
    }

    fun isMatchedZeroEndpointsError(result: CliResult): Boolean {
        if (result.exitCode == 0) return false
        val msg = (result.stderr + "\n" + result.stdout).lowercase()
        return msg.contains("matched 0 endpoints")
    }

    fun checkVersion(project: Project, cliPath: String): CliResult {
        return exec(project, cliPath, listOf("--version"), emptyMap())
    }

    /**
     * Tests connectivity against a live (possibly unsaved) document source configuration with --no-cache.
     * Must be invoked off EDT.
     */
    fun testDocSourceConnection(
        project: Project,
        state: DocSyncSettings.State,
        tokens: PlatformTokens,
        indicator: ProgressIndicator? = null
    ): CliResult {
        val spec = buildCheckCommandSpec(
            state = state,
            tokens = tokens,
            projectBasePath = project.basePath,
            jsonFormat = true,
            noCache = true
        )
        val raw = exec(project, state.cliPath, spec.args, spec.env, indicator, timeoutMs = 30_000)
        return raw.copy(
            stdout = redactSecrets(raw.stdout, tokens),
            stderr = redactSecrets(raw.stderr, tokens)
        )
    }

    fun runCheck(
        project: Project,
        gitDiffBase: String? = null,
        target: ResolvedTarget? = null,
        fileFilter: String? = null
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val tokens = svc.loadTokens()
        val files = if (fileFilter.isNullOrBlank()) emptyList() else listOf(fileFilter.trim())
        val spec = buildCheckCommandSpec(
            state = svc.state,
            tokens = tokens,
            projectBasePath = project.basePath,
            target = target,
            gitDiffBase = gitDiffBase,
            fileFilters = files,
            jsonFormat = false,
            noCache = false
        )
        return execRedacted(project, svc.state.cliPath, spec, tokens)
    }

    fun runCheckJson(
        project: Project,
        gitDiffBase: String? = null,
        target: ResolvedTarget? = null,
        noCache: Boolean = false,
        fileFilter: String? = null,
        indicator: ProgressIndicator? = null,
        stateOverride: DocSyncSettings.State? = null
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val effectiveState = stateOverride ?: svc.state
        val tokens = svc.loadTokens()
        val files = if (fileFilter.isNullOrBlank()) emptyList() else listOf(fileFilter.trim())
        val spec = buildCheckCommandSpec(
            state = effectiveState,
            tokens = tokens,
            projectBasePath = project.basePath,
            target = target,
            gitDiffBase = gitDiffBase,
            fileFilters = files,
            jsonFormat = true,
            noCache = noCache
        )
        return execRedacted(project, effectiveState.cliPath, spec, tokens, indicator)
    }

    fun runCheckJsonForFiles(
        project: Project,
        files: List<String>,
        target: ResolvedTarget? = null,
        indicator: ProgressIndicator? = null,
        stateOverride: DocSyncSettings.State? = null
    ): CliResult {
        val cleanFiles = files.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanFiles.isEmpty()) {
            return CliResult(0, EMPTY_REPORT_JSON, "")
        }

        if (cleanFiles.size <= MAX_FILES_PER_BATCH) {
            return runCheckJsonForFileBatch(project, cleanFiles, target, indicator, stateOverride)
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
            val res = runCheckJsonForFileBatch(project, batch, target, indicator, stateOverride)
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
        indicator: ProgressIndicator?,
        stateOverride: DocSyncSettings.State? = null
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val effectiveState = stateOverride ?: svc.state
        val tokens = svc.loadTokens()

        val specWithAllowEmpty = buildCheckCommandSpec(
            state = effectiveState,
            tokens = tokens,
            projectBasePath = project.basePath,
            target = target,
            fileFilters = batchFiles,
            jsonFormat = true,
            allowEmptyFiles = true
        )

        var res = execRedacted(project, effectiveState.cliPath, specWithAllowEmpty, tokens, indicator, timeoutMs = 30_000)
        if (res.exitCode == EXIT_CODE_CANCELED) return res

        val errMsg = (res.stderr + "\n" + res.stdout).lowercase()
        if (res.exitCode != 0 && errMsg.contains("unknown flag:") && errMsg.contains("--allow-empty-files")) {
            val fallbackSpec = buildCheckCommandSpec(
                state = effectiveState,
                tokens = tokens,
                projectBasePath = project.basePath,
                target = target,
                fileFilters = batchFiles,
                jsonFormat = true,
                allowEmptyFiles = false
            )
            res = execRedacted(project, effectiveState.cliPath, fallbackSpec, tokens, indicator, timeoutMs = 30_000)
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
        appendSrcFlag(project.basePath, args, s, target)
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
        syncTarget: Boolean = false,
        dryRun: Boolean = false,
        target: ResolvedTarget? = null,
        fileFilter: String? = null,
        indicator: ProgressIndicator? = null,
        stateOverride: DocSyncSettings.State? = null,
        preExecCheck: (() -> String?)? = null
    ): CliResult {
        val filters = if (endpointFilter.isNullOrBlank()) emptyList() else listOf(endpointFilter)
        return runPatchMultiple(
            project = project,
            endpointFilters = filters,
            syncTarget = syncTarget,
            dryRun = dryRun,
            target = target,
            fileFilter = fileFilter,
            indicator = indicator,
            stateOverride = stateOverride,
            preExecCheck = preExecCheck
        )
    }

    fun runPatchMultiple(
        project: Project,
        endpointFilters: List<String>,
        syncTarget: Boolean = false,
        dryRun: Boolean = false,
        target: ResolvedTarget? = null,
        fileFilter: String? = null,
        indicator: ProgressIndicator? = null,
        stateOverride: DocSyncSettings.State? = null,
        preExecCheck: (() -> String?)? = null
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val effectiveState = stateOverride ?: svc.state
        val tokens = svc.loadTokens()
        val abortReason = preExecCheck?.invoke()
        if (!abortReason.isNullOrBlank()) {
            return CliResult(EXIT_CODE_CONFIG_CHANGED, "", abortReason)
        }
        val cleanFilters = endpointFilters.map { it.trim() }.filter { it.isNotEmpty() }
        var tempEndpointsFile: File? = null
        try {
            val endpointsFilePath = if (cleanFilters.size > 20) {
                val f = File.createTempFile("docsync-endpoints-", ".txt")
                f.writeText(cleanFilters.joinToString("\n") + "\n", StandardCharsets.UTF_8)
                tempEndpointsFile = f
                f.absolutePath
            } else {
                null
            }
            val spec = buildPatchCommandSpec(
                state = effectiveState,
                tokens = tokens,
                projectBasePath = project.basePath,
                target = target,
                endpointFilters = if (endpointsFilePath == null) cleanFilters else emptyList(),
                endpointsFilePath = endpointsFilePath,
                syncTarget = syncTarget,
                dryRun = dryRun,
                fileFilter = fileFilter
            )
            return execRedacted(project, effectiveState.cliPath, spec, tokens, indicator)
        } finally {
            tempEndpointsFile?.delete()
        }
    }

    fun buildCheckCommandSpec(
        state: DocSyncSettings.State,
        tokens: PlatformTokens,
        projectBasePath: String?,
        target: ResolvedTarget? = null,
        gitDiffBase: String? = null,
        fileFilters: List<String> = emptyList(),
        jsonFormat: Boolean = false,
        noCache: Boolean = false,
        allowEmptyFiles: Boolean = false
    ): CommandSpec {
        val args = if (jsonFormat) {
            mutableListOf("check", "--format", "json", "--fail-on", "none")
        } else {
            mutableListOf("check", "--no-color")
        }
        if (allowEmptyFiles) {
            args.add("--allow-empty-files")
        }
        appendCommonFlags(projectBasePath, args, state, target, syncTarget = false)
        for (f in fileFilters) {
            val trimmed = f.trim()
            if (trimmed.isNotEmpty()) {
                args.addAll(listOf("--file", trimmed))
            }
        }
        if (noCache) {
            args.add("--no-cache")
        }
        if (!gitDiffBase.isNullOrBlank()) {
            args.addAll(listOf("--git-diff", gitDiffBase.trim()))
        }
        return CommandSpec(args = args, env = buildEnv(tokens))
    }

    fun buildPatchCommandSpec(
        state: DocSyncSettings.State,
        tokens: PlatformTokens,
        projectBasePath: String?,
        target: ResolvedTarget? = null,
        endpointFilters: List<String> = emptyList(),
        endpointsFilePath: String? = null,
        syncTarget: Boolean = false,
        dryRun: Boolean = false,
        fileFilter: String? = null
    ): CommandSpec {
        val args = mutableListOf("patch", "--format", "json")
        appendCommonFlags(projectBasePath, args, state, target, syncTarget = syncTarget)
        if (!fileFilter.isNullOrBlank()) {
            args.addAll(listOf("--file", fileFilter.trim()))
        }
        if (!endpointsFilePath.isNullOrBlank()) {
            args.addAll(listOf("--endpoints-file", endpointsFilePath))
        } else {
            for (ep in endpointFilters) {
                val trimmed = ep.trim()
                if (trimmed.isNotEmpty()) {
                    args.addAll(listOf("--endpoints", trimmed))
                }
            }
        }
        if (syncTarget) {
            val sourceType = DocSyncSettings.effectiveCliSourceType(state, projectBasePath)
            when (sourceType) {
                "apifox" -> {
                    args.add("--sync-apifox")
                    if (dryRun) args.add("--dry-run")
                    val folderVal = (target?.apifoxTargetFolderId?.ifBlank { null } ?: state.apifoxTargetFolderId).trim()
                    if (folderVal.isNotBlank()) {
                        if (folderVal.all { it.isDigit() }) {
                            args.addAll(listOf("--target-folder", folderVal))
                        } else {
                            args.addAll(listOf("--target-folder-path", folderVal))
                        }
                    }
                    val overwrite = state.apifoxOverwriteBehavior.trim().uppercase()
                    if (overwrite.isNotBlank() && overwrite != "OVERWRITE_EXISTING") {
                        args.addAll(listOf("--apifox-overwrite", overwrite))
                    }
                }
                "postman" -> {
                    args.add("--sync-postman")
                    if (dryRun) args.add("--dry-run")
                    val folderVal = (target?.apifoxTargetFolderId?.ifBlank { null } ?: state.postmanTargetFolder).trim()
                    if (folderVal.isNotBlank()) {
                        args.addAll(listOf("--target-folder-path", folderVal))
                    }
                }
                "yapi" -> {
                    args.add("--sync-yapi")
                    if (dryRun) args.add("--dry-run")
                    val mergeMode = state.yapiMerge.trim().lowercase()
                    if (mergeMode.isNotBlank()) {
                        args.addAll(listOf("--yapi-merge", mergeMode))
                    }
                }
                "apipost" -> {
                    args.add("--sync-apipost")
                    if (dryRun) args.add("--dry-run")
                    val folderVal = (target?.apifoxTargetFolderId?.ifBlank { null } ?: state.apipostTargetFolder).trim()
                    if (folderVal.isNotBlank()) {
                        args.addAll(listOf("--target-folder-path", folderVal))
                    }
                    val overwrite = state.apipostOverwriteBehavior.trim().uppercase()
                    if (overwrite.isNotBlank() && overwrite != "OVERWRITE_EXISTING") {
                        args.addAll(listOf("--apipost-overwrite", overwrite))
                    }
                }
                "spec" -> {
                    if (!dryRun) {
                        args.add("--apply")
                    }
                }
                "config" -> {
                    args.add("--sync")
                    if (dryRun) args.add("--dry-run")
                    val folderVal = target?.apifoxTargetFolderId?.trim().orEmpty()
                    if (folderVal.isNotBlank()) {
                        args.addAll(listOf("--target-folder-path", folderVal))
                    }
                }
            }
        }
        return CommandSpec(args = args, env = buildEnv(tokens))
    }

    fun buildEnv(tokens: PlatformTokens): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        if (tokens.apifoxToken.isNotBlank()) {
            env["APIFOX_ACCESS_TOKEN"] = tokens.apifoxToken.trim()
        }
        if (tokens.postmanApiKey.isNotBlank()) {
            env["POSTMAN_API_KEY"] = tokens.postmanApiKey.trim()
        }
        if (tokens.yapiToken.isNotBlank()) {
            env["YAPI_TOKEN"] = tokens.yapiToken.trim()
        }
        if (tokens.apipostToken.isNotBlank()) {
            env["APIPOST_TOKEN"] = tokens.apipostToken.trim()
        }
        return env
    }

    fun redactSecrets(text: String, tokens: PlatformTokens): String {
        if (text.isEmpty()) return text
        var out = text
        val secrets = listOf(
            tokens.apifoxToken.trim(),
            tokens.postmanApiKey.trim(),
            tokens.yapiToken.trim(),
            tokens.apipostToken.trim()
        ).filter { it.length >= 4 }
        for (secret in secrets) {
            out = out.replace(secret, "[REDACTED]")
            val encoded = java.net.URLEncoder.encode(secret, StandardCharsets.UTF_8)
            if (encoded != secret) {
                out = out.replace(encoded, "[REDACTED]")
                val pctEncoded = encoded.replace("+", "%20")
                if (pctEncoded != encoded) {
                    out = out.replace(pctEncoded, "[REDACTED]")
                }
            }
        }
        return out
    }

    private fun appendSrcFlag(
        projectBasePath: String?,
        args: MutableList<String>,
        s: DocSyncSettings.State,
        target: ResolvedTarget?
    ) {
        val srcDir = target?.srcDir?.ifBlank { null } ?: s.srcDir
        if (srcDir.isNotBlank()) {
            args.addAll(listOf("--src", srcDir))
        } else if (!projectBasePath.isNullOrBlank()) {
            val hasRc = File(projectBasePath, ".docsyncrc.yaml").isFile || File(projectBasePath, ".docsyncrc.yml").isFile
            if (!hasRc) {
                args.addAll(listOf("--src", projectBasePath))
            }
        }
    }

    private fun appendCommonFlags(
        projectBasePath: String?,
        args: MutableList<String>,
        s: DocSyncSettings.State,
        target: ResolvedTarget?,
        syncTarget: Boolean
    ) {
        appendSrcFlag(projectBasePath, args, s, target)

        val sourceType = DocSyncSettings.effectiveCliSourceType(s, projectBasePath)
        when (sourceType) {
            "spec" -> if (s.specPath.isNotBlank()) {
                args.addAll(listOf("--spec", s.specPath.trim()))
            }
            "spec_url" -> if (s.specUrl.isNotBlank()) {
                args.addAll(listOf("--spec-url", s.specUrl.trim()))
            }
            "apifox" -> {
                if (s.apifoxProjectId.isNotBlank()) {
                    args.addAll(listOf("--apifox-project", s.apifoxProjectId.trim()))
                }
                val mappedModule = target?.apifoxModuleId?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                val fallbackModule = s.apifoxModuleId.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                val moduleId = mappedModule ?: fallbackModule
                if (!moduleId.isNullOrBlank()) {
                    args.addAll(listOf("--apifox-module", moduleId))
                }
                if (s.apifoxBaseUrl.isNotBlank()) {
                    args.addAll(listOf("--apifox-base-url", s.apifoxBaseUrl.trim()))
                }
            }
            "postman" -> {
                if (s.postmanCollection.isNotBlank()) {
                    args.addAll(listOf("--postman-collection", s.postmanCollection.trim()))
                }
                if (s.postmanBaseUrl.isNotBlank()) {
                    args.addAll(listOf("--postman-base-url", s.postmanBaseUrl.trim()))
                }
            }
            "yapi" -> {
                if (s.yapiUrl.isNotBlank()) {
                    args.addAll(listOf("--yapi-url", s.yapiUrl.trim()))
                }
                val mappedProject = target?.apifoxModuleId?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                val fallbackProject = s.yapiProjectId.trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                val yapiProject = mappedProject ?: fallbackProject
                if (!yapiProject.isNullOrBlank()) {
                    args.addAll(listOf("--yapi-project", yapiProject))
                }
                val yapiCat = (target?.apifoxTargetFolderId?.ifBlank { null } ?: s.yapiCat).trim()
                if (yapiCat.isNotBlank()) {
                    args.addAll(listOf("--yapi-cat", yapiCat))
                }
            }
            "apipost" -> {
                if (s.apipostProjectId.isNotBlank()) {
                    args.addAll(listOf("--apipost-project", s.apipostProjectId.trim()))
                }
                if (s.apipostUrl.isNotBlank()) {
                    args.addAll(listOf("--apipost-url", s.apipostUrl.trim()))
                }
            }
            "config" -> {
                // Use .docsyncrc.yaml without overriding doc source
            }
        }

        if (syncTarget && sourceType == "apifox") {
            if (s.apifoxProjectId.isNotBlank() && !args.contains("--apifox-project")) {
                args.addAll(listOf("--apifox-project", s.apifoxProjectId.trim()))
            }
        }
        if (s.uiLang.isNotBlank() && s.uiLang != "auto") {
            args.addAll(listOf("--ui-lang", s.uiLang))
        }
        if (s.checkDescriptions) {
            args.add("--check-descriptions")
        }
    }

    private fun execRedacted(
        project: Project,
        cliPath: String,
        spec: CommandSpec,
        tokens: PlatformTokens,
        indicator: ProgressIndicator? = null,
        timeoutMs: Int = 60_000
    ): CliResult {
        val res = exec(project, cliPath, spec.args, spec.env, indicator, timeoutMs)
        return res.copy(
            stdout = redactSecrets(res.stdout, tokens),
            stderr = redactSecrets(res.stderr, tokens)
        )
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

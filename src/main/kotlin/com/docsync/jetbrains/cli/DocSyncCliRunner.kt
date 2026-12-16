package com.docsync.jetbrains.cli

import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.project.Project
import java.io.File
import java.nio.charset.StandardCharsets

data class CliResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
)

data class ApifoxFoldersResult(
    val endpointFolders: List<String> = emptyList(),
    val schemaFolders: List<String> = emptyList(),
    val error: String? = null
)

object DocSyncCliRunner {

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

    fun fetchApifoxFolders(
        project: Project,
        projectId: String,
        moduleId: String = "",
        baseUrl: String = "",
        tokenOverride: String = ""
    ): ApifoxFoldersResult {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val pid = projectId.trim().ifBlank { s.apifoxProjectId.trim() }
        if (pid.isBlank()) {
            return ApifoxFoldersResult(error = "请先填写 Apifox 项目 ID")
        }
        val args = mutableListOf("apifox-folders", "--apifox-project", pid)
        val mid = moduleId.trim()
        if (mid.isNotBlank() && mid.all { it.isDigit() }) {
            args.addAll(listOf("--apifox-module", mid))
        }
        val bu = baseUrl.trim().ifBlank { s.apifoxBaseUrl.trim() }
        if (bu.isNotBlank()) {
            args.addAll(listOf("--apifox-base-url", bu))
        }
        val tok = tokenOverride.trim().ifBlank { svc.getApifoxToken() }
        val env = if (tok.isNotBlank()) mapOf("APIFOX_ACCESS_TOKEN" to tok) else emptyMap()
        val res = exec(project, s.cliPath, args, env)
        if (res.exitCode != 0) {
            return ApifoxFoldersResult(error = res.stderr.ifBlank { res.stdout }.ifBlank { "拉取目录失败（退出码 ${res.exitCode}）" })
        }
        return parseFoldersJson(res.stdout)
    }

    private fun parseFoldersJson(raw: String): ApifoxFoldersResult {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) {
            return ApifoxFoldersResult(error = "无法解析 Apifox 目录响应")
        }
        return try {
            val root = JsonParser.parseString(raw.substring(start, end + 1)).asJsonObject
            val ep = mutableListOf<String>()
            root.getAsJsonArray("endpointFolders")?.forEach { if (!it.isJsonNull) ep.add(it.asString) }
            val sc = mutableListOf<String>()
            root.getAsJsonArray("schemaFolders")?.forEach { if (!it.isJsonNull) sc.add(it.asString) }
            ApifoxFoldersResult(endpointFolders = ep, schemaFolders = sc)
        } catch (e: Exception) {
            ApifoxFoldersResult(error = "解析目录 JSON 失败：${e.message}")
        }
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
        fileFilter: String? = null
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
            }
            val env = buildEnv(svc)
            return exec(project, s.cliPath, args, env)
        } finally {
            tempEndpointsFile?.delete()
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
    }

    private fun buildEnv(svc: DocSyncSettings): Map<String, String> {
        val token = svc.getApifoxToken()
        return if (token.isNotBlank()) mapOf("APIFOX_ACCESS_TOKEN" to token) else emptyMap()
    }

    private fun exec(project: Project, cliPath: String, args: List<String>, extraEnv: Map<String, String>): CliResult {
        return try {
            val exe = resolveExecutable(cliPath)
            val cmd = GeneralCommandLine(exe)
                .withParameters(args)
                .withCharset(StandardCharsets.UTF_8)
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            project.basePath?.let { cmd.withWorkDirectory(it) }
            extraEnv.forEach { (k, v) -> cmd.withEnvironment(k, v) }

            val handler = CapturingProcessHandler(cmd)
            val output = handler.runProcess(60_000)
            if (output.isTimeout) {
                CliResult(2, output.stdout, "DocSync CLI timed out after 60s")
            } else {
                CliResult(output.exitCode, output.stdout, output.stderr)
            }
        } catch (e: Exception) {
            CliResult(2, "", e.message ?: e.toString())
        }
    }
}

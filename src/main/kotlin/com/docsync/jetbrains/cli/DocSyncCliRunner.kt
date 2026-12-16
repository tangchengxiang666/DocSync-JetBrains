package com.docsync.jetbrains.cli

import com.docsync.jetbrains.settings.DocSyncSettings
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

    fun checkVersion(project: Project, cliPath: String): CliResult {
        return exec(project, cliPath, listOf("--version"), emptyMap())
    }

    fun runCheck(project: Project, gitDiffBase: String? = null): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val args = mutableListOf("check", "--no-color")
        appendCommonFlags(args, s, syncApifox = false)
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
        dryRun: Boolean = false
    ): CliResult {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val args = mutableListOf("patch", "--format", "json")
        appendCommonFlags(args, s, syncApifox = syncApifox)
        if (!endpointFilter.isNullOrBlank()) {
            args.addAll(listOf("--endpoints", endpointFilter))
        }
        if (syncApifox) {
            args.add("--sync-apifox")
            if (dryRun) args.add("--dry-run")
            if (s.apifoxTargetFolderId.isNotBlank()) {
                args.addAll(listOf("--target-folder", s.apifoxTargetFolderId))
            }
        }
        val env = buildEnv(svc)
        return exec(project, s.cliPath, args, env)
    }

    private fun appendCommonFlags(args: MutableList<String>, s: DocSyncSettings.State, syncApifox: Boolean) {
        if (s.srcDir.isNotBlank()) {
            args.addAll(listOf("--src", s.srcDir))
        }
        if (s.specPath.isNotBlank()) {
            args.addAll(listOf("--spec", s.specPath))
        } else if (s.specUrl.isNotBlank()) {
            args.addAll(listOf("--spec-url", s.specUrl))
        } else if (s.apifoxProjectId.isNotBlank()) {
            args.addAll(listOf("--apifox-project", s.apifoxProjectId))
        }
        if (syncApifox && s.apifoxProjectId.isNotBlank() && !args.contains("--apifox-project")) {
            args.addAll(listOf("--apifox-project", s.apifoxProjectId))
        }
        if (s.apifoxModuleId.isNotBlank()) {
            args.addAll(listOf("--apifox-module", s.apifoxModuleId))
        }
        if (s.apifoxBaseUrl.isNotBlank()) {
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

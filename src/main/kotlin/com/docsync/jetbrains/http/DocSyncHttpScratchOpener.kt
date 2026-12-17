package com.docsync.jetbrains.http

import com.docsync.jetbrains.cli.CliResult
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.docsync.jetbrains.ui.DocSyncPlatformSupport
import com.intellij.ide.scratch.ScratchFileService
import com.intellij.ide.scratch.ScratchRootType
import com.intellij.lang.Language
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project

/**
 * Exports an endpoint's OpenAPI contract via `docsync export` in the background,
 * converts it to a JetBrains `.http` request, and opens it as a Scratch file in the editor.
 */
object DocSyncHttpScratchOpener {

    fun openForEndpoint(
        project: Project,
        method: String,
        path: String,
        target: ResolvedTarget? = null,
        fileFilter: String? = null
    ) {
        val upperMethod = method.trim().uppercase()
        val normPath = path.trim()
        val endpointKey = "$upperMethod $normPath"

        DocSyncPlatformSupport.saveAllDocumentsNow()

        val defaultBaseUrl = HttpRequestGenerator.inferBaseUrl(
            DocSyncSettings.getInstance(project).state.specUrl
        )

        ProgressManager.getInstance().run(
            object : Task.Backgroundable(
                project,
                "DocSync: 正在提取 $endpointKey 接口契约并生成 .http 请求...",
                true
            ) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = true
                    indicator.text = "正在静态解析 $endpointKey 请求参数与 Body 结构..."

                    val res = DocSyncCliRunner.runExport(
                        project = project,
                        endpointKey = endpointKey,
                        target = target,
                        fileFilter = fileFilter,
                        indicator = indicator
                    )
                    if (indicator.isCanceled || res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED) {
                        return
                    }

                    val generated = if (res.exitCode == 0) {
                        HttpRequestGenerator.generateFromOpenApiJson(
                            openApiJson = res.stdout,
                            preferredMethod = upperMethod,
                            preferredPath = normPath,
                            defaultBaseUrl = defaultBaseUrl
                        )
                    } else {
                        null
                    }

                    val (httpContent, fallbackReason, cliErrorResult) = if (generated != null) {
                        Triple(generated, null, null)
                    } else {
                        val isCliIssue = DocSyncCliRunner.isNotFoundError(res) ||
                            DocSyncCliRunner.isOutdatedCliFlagError(res)
                        val note = when {
                            DocSyncCliRunner.isNotFoundError(res) ->
                                "DocSync CLI 未安装，已生成基础 .http 请求模板；安装 CLI 后可自动填充完整 DTO 字段。"
                            DocSyncCliRunner.isOutdatedCliFlagError(res) ->
                                "当前本地 DocSync CLI 版本较旧，不支持 export 子命令，已降级生成基础模板；升级 CLI 后可自动展开请求体。"
                            else ->
                                "未能从静态解析中精确匹配 $endpointKey，已生成基础 .http 请求模板供调试。"
                        }
                        val fallback = HttpRequestGenerator.generateFallbackTemplate(
                            method = upperMethod,
                            path = normPath,
                            defaultBaseUrl = defaultBaseUrl,
                            note = note
                        )
                        Triple(fallback, note, if (isCliIssue) res else null)
                    }

                    val fileName = HttpRequestGenerator.buildScratchFileName(upperMethod, normPath)

                    ApplicationManager.getApplication().invokeLater {
                        if (project.isDisposed) return@invokeLater
                        openScratchHttpFile(project, fileName, httpContent)
                        if (cliErrorResult != null) {
                            DocSyncPlatformSupport.notifyCliError(
                                project,
                                "DocSync CLI 提示（已生成基础 .http 模板）",
                                cliErrorResult
                            )
                        } else if (fallbackReason != null) {
                            DocSyncPlatformSupport.notifyInfo(
                                project,
                                "已生成基础 .http 请求模板",
                                fallbackReason
                            )
                        }
                    }
                }
            }
        )
    }

    private fun openScratchHttpFile(project: Project, fileName: String, content: String) {
        val httpLanguage = Language.findLanguageByID("HTTP Request")
            ?: (FileTypeManager.getInstance().getFileTypeByExtension("http") as? LanguageFileType)?.language

        val vf = ScratchRootType.getInstance().createScratchFile(
            project,
            fileName,
            httpLanguage,
            content,
            ScratchFileService.Option.create_if_missing
        )
        if (vf != null) {
            FileEditorManager.getInstance(project).openFile(vf, true)
        } else {
            DocSyncPlatformSupport.notifyInfo(
                project,
                "创建 .http Scratch 文件失败",
                "无法在 IDE Scratch 目录中创建 $fileName。"
            )
        }
    }
}

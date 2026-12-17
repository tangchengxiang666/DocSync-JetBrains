package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.cli.EndpointDrift
import com.docsync.jetbrains.settings.ResolvedTarget
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project

object EndpointDiffViewer {

    fun show(project: Project, drift: EndpointDrift, target: ResolvedTarget?) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        if (drift.isZombie) {
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                val left = buildDocumentSideSummary(drift)
                val right = """
                    此接口为僵尸端点（文档中存在但代码已移除）。
                    DocSync 不会为僵尸接口生成代码补丁。
                    可在工具窗口使用「标记废弃」或从 Apifox / OpenAPI 文档中下线该接口。
                """.trimIndent()
                showDiff(project, drift, left, right)
            }
            return
        }
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 加载 ${drift.key} 对比视图…",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val left = buildDocumentSideSummary(drift)
                val patchRes = DocSyncCliRunner.runPatch(
                    project = project,
                    endpointFilter = drift.key,
                    syncApifox = false,
                    target = target
                )
                val right = if (patchRes.exitCode == 0 && patchRes.stdout.isNotBlank()) {
                    patchRes.stdout
                } else {
                    patchRes.stderr.ifBlank { patchRes.stdout }.ifBlank { "（未能生成补丁，请检查 DocSync CLI 与项目配置）" }
                }
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    showDiff(project, drift, left, right)
                }
            }
        })
    }

    private fun showDiff(project: Project, drift: EndpointDrift, left: String, right: String) {
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(
            "DocSync · ${drift.key} 契约对比",
            factory.create(left, PlainTextFileType.INSTANCE, false),
            factory.create(right, PlainTextFileType.INSTANCE, false),
            "文档侧摘要",
            "代码补丁 JSON"
        )
        DiffManager.getInstance().showDiff(project, request)
    }

    private fun buildDocumentSideSummary(drift: EndpointDrift): String {
        val sb = StringBuilder()
        sb.appendLine("${drift.method} ${drift.path}")
        sb.appendLine("严重级别: ${drift.severity}")
        sb.appendLine()
        if (drift.items.isEmpty()) {
            sb.appendLine("（无字段级差异项；多为端点级漂移）")
            return sb.toString()
        }
        sb.appendLine("漂移明细（相对 OpenAPI 文档）:")
        for (item in drift.items) {
            sb.appendLine("- [${item.severity}] ${item.changeType} @ ${item.path}")
            if (item.message.isNotBlank()) sb.appendLine("  ${item.message}")
            if (item.oldType.isNotBlank() || item.newType.isNotBlank()) {
                sb.appendLine("  文档类型: ${item.oldType.ifBlank { "—" }}")
                sb.appendLine("  代码类型: ${item.newType.ifBlank { "—" }}")
            }
        }
        return sb.toString()
    }
}
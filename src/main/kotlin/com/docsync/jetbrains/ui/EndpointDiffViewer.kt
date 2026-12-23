package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.cli.EndpointDrift
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer

object EndpointDiffViewer {

    fun show(project: Project, drift: EndpointDrift, target: ResolvedTarget?) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        if (drift.isZombie) {
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                ZombieEndpointDialog(project, drift, buildDocumentSideSummary(drift)).show()
            }
            return
        }

        val settingsState = DocSyncSettings.getInstance(project).state.deepCopy()
        val projectBasePath = project.basePath

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 加载 ${drift.key} 对比视图…",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val summaryText = buildDocumentSideSummary(drift)
                val patchRes = DocSyncCliRunner.runPatch(
                    project = project,
                    endpointFilter = drift.key,
                    syncTarget = false,
                    target = target
                )
                if (patchRes.exitCode != 0 || patchRes.stdout.isBlank()) {
                    val errText = patchRes.stderr.ifBlank { patchRes.stdout }
                        .ifBlank { "未能生成补丁，请检查 DocSync CLI 与项目配置" }
                    ApplicationManager.getApplication().invokeLater {
                        if (project.isDisposed) return@invokeLater
                        DriftFallbackDialog(
                            project = project,
                            drift = drift,
                            reason = "生成代码侧补丁失败（退出码 ${patchRes.exitCode}），无法展示 JSON 补丁对比。",
                            summaryText = summaryText,
                            patchText = errText,
                            isJsonPatch = false
                        ).show()
                    }
                    return
                }

                val patchJson = patchRes.stdout
                val baseline = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                    state = settingsState,
                    projectBasePath = projectBasePath,
                    method = drift.method,
                    path = drift.path,
                    patchJson = patchJson
                )

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    when (baseline) {
                        is LocalBaselineResult.MatchedJson -> {
                            showStructuredJsonDiff(project, drift, baseline)
                        }
                        is LocalBaselineResult.Unavailable -> {
                            DriftFallbackDialog(
                                project = project,
                                drift = drift,
                                reason = baseline.reason,
                                summaryText = summaryText,
                                patchText = patchJson,
                                isJsonPatch = true
                            ).show()
                        }
                    }
                }
            }
        })
    }

    private fun showStructuredJsonDiff(
        project: Project,
        drift: EndpointDrift,
        matched: LocalBaselineResult.MatchedJson
    ) {
        val factory = DiffContentFactory.getInstance()
        val jsonType = PatchPreviewDialog.resolveJsonFileType()
        val request = SimpleDiffRequest(
            "DocSync · ${drift.key} 真实基线 JSON 对比",
            factory.create(project, matched.leftJson, jsonType),
            factory.create(project, matched.rightJson, jsonType),
            matched.leftTitle,
            matched.rightTitle
        )
        DiffManager.getInstance().showDiff(project, request)
    }

    internal fun buildDocumentSideSummary(drift: EndpointDrift): String {
        val sb = StringBuilder()
        sb.appendLine("${drift.method} ${drift.path}")
        sb.appendLine("严重级别: ${drift.severity}")
        if (drift.sourceFile.isNotBlank()) {
            sb.append("源码位置: ${drift.sourceFile}")
            if (drift.line > 0) sb.append(":${drift.line}")
            sb.appendLine()
        }
        sb.appendLine()
        if (drift.items.isEmpty()) {
            sb.appendLine("（无字段级差异项；多为端点级漂移）")
            return sb.toString()
        }
        sb.appendLine("真实漂移明细（共 ${drift.items.size} 项）：")
        for (item in drift.items) {
            sb.appendLine("- [${item.severity}] ${item.changeType} @ ${item.path.ifBlank { "-" }}")
            if (item.message.isNotBlank()) sb.appendLine("  说明: ${item.message}")
            if (item.oldType.isNotBlank() || item.newType.isNotBlank()) {
                sb.appendLine("  文档类型 → 代码类型: ${item.oldType.ifBlank { "—" }} → ${item.newType.ifBlank { "—" }}")
            }
        }
        return sb.toString()
    }
}

private class DriftFallbackDialog(
    private val project: Project,
    private val drift: EndpointDrift,
    private val reason: String,
    private val summaryText: String,
    private val patchText: String,
    private val isJsonPatch: Boolean
) : DialogWrapper(project) {

    private var viewerEditor: Editor? = null
    private var copyFeedbackTimer: Timer? = null

    init {
        title = "DocSync · ${drift.key} 漂移摘要与代码补丁"
        setCancelButtonText("关闭")
        init()
    }

    override fun getDimensionServiceKey(): String = "DocSync.EndpointDriftFallbackDialog"

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    override fun createLeftSideActions(): Array<Action> {
        if (!isJsonPatch) return emptyArray()
        val copyAction = object : AbstractAction("复制补丁 JSON") {
            override fun actionPerformed(e: ActionEvent?) {
                CopyPasteManager.getInstance().setContents(StringSelection(patchText))
                putValue(Action.NAME, "✓ 已复制")
                copyFeedbackTimer?.stop()
                copyFeedbackTimer = Timer(1800) {
                    putValue(Action.NAME, "复制补丁 JSON")
                }.apply {
                    isRepeats = false
                    start()
                }
            }
        }
        val exportAction = object : AbstractAction("导出 .json") {
            override fun actionPerformed(e: ActionEvent?) {
                PatchPreviewDialog.exportJsonToFile(project, drift.key, patchText)
            }
        }
        return arrayOf(copyAction, exportAction)
    }

    override fun createCenterPanel(): JComponent {
        val noticeBar = JPanel(BorderLayout()).apply {
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineBottom(JBColor.border()),
                JBUI.Borders.empty(6, 10)
            )
            add(JBLabel(reason, AllIcons.General.Information, JBLabel.LEFT).apply {
                font = JBFont.small()
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = reason
            }, BorderLayout.CENTER)
        }

        val summaryArea = JBTextArea(summaryText).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            font = JBFont.label()
            border = JBUI.Borders.empty(8, 10)
        }
        val leftPane = JPanel(BorderLayout()).apply {
            add(JBLabel("真实漂移摘要").apply {
                font = JBFont.small().asBold()
                border = BorderFactory.createCompoundBorder(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    JBUI.Borders.empty(4, 10)
                )
            }, BorderLayout.NORTH)
            add(JBScrollPane(summaryArea).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }

        val rightBody: JComponent = if (isJsonPatch) {
            val editor = PatchPreviewDialog.createReadOnlyJsonViewer(project, patchText)
            viewerEditor = editor
            editor.component
        } else {
            val errArea = JBTextArea(patchText).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                foreground = JBColor(Color(0xC62828), Color(0xFF6B68))
                border = JBUI.Borders.empty(8, 10)
            }
            JBScrollPane(errArea).apply { border = JBUI.Borders.empty() }
        }

        val rightPane = JPanel(BorderLayout()).apply {
            add(JBLabel(if (isJsonPatch) "代码侧补丁视图 (OpenAPI JSON)" else "补丁生成错误信息").apply {
                font = JBFont.small().asBold()
                border = BorderFactory.createCompoundBorder(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    JBUI.Borders.empty(4, 10)
                )
            }, BorderLayout.NORTH)
            add(rightBody, BorderLayout.CENTER)
        }

        val splitter = OnePixelSplitter(false, "DocSync.FallbackDiff.Splitter", 0.38f).apply {
            firstComponent = leftPane
            secondComponent = rightPane
        }

        return JPanel(BorderLayout()).apply {
            preferredSize = JBUI.size(940, 560)
            add(noticeBar, BorderLayout.NORTH)
            add(splitter, BorderLayout.CENTER)
        }
    }

    override fun dispose() {
        copyFeedbackTimer?.stop()
        copyFeedbackTimer = null
        viewerEditor?.let { editor ->
            if (!editor.isDisposed) {
                EditorFactory.getInstance().releaseEditor(editor)
            }
        }
        viewerEditor = null
        super.dispose()
    }
}

private class ZombieEndpointDialog(
    project: Project,
    private val drift: EndpointDrift,
    private val summaryText: String
) : DialogWrapper(project) {

    init {
        title = "DocSync · 僵尸接口说明 — ${drift.key}"
        setCancelButtonText("关闭")
        init()
    }

    override fun getDimensionServiceKey(): String = "DocSync.ZombieEndpointDialog"

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    override fun createCenterPanel(): JComponent {
        val banner = JPanel(BorderLayout()).apply {
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineBottom(JBColor.border()),
                JBUI.Borders.empty(8, 10)
            )
            add(JBLabel(
                "此接口为僵尸端点（文档中存在但代码已移除），不会生成代码侧同步补丁。",
                AllIcons.General.Warning,
                JBLabel.LEFT
            ).apply {
                font = JBFont.label().asBold()
                foreground = JBColor(Color(0x6D5D7E), Color(0xA695B8))
            }, BorderLayout.CENTER)
        }

        val content = buildString {
            appendLine(summaryText.trimEnd())
            appendLine()
            appendLine("处理建议：")
            appendLine("1. 若该接口已下线，请在目标文档平台或本地 OpenAPI 文件中将其标记为废弃或移除。")
            appendLine("2. 若该接口属于外部网关/非本仓库维护，可在工具窗口右键选择「忽略此接口（写入 .docsyncrc.yaml）」。")
        }
        val area = JBTextArea(content).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            font = JBFont.label()
            border = JBUI.Borders.empty(10, 12)
        }

        return JPanel(BorderLayout()).apply {
            preferredSize = JBUI.size(640, 360)
            add(banner, BorderLayout.NORTH)
            add(JBScrollPane(area).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }
    }
}

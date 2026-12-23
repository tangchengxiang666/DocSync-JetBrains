package com.docsync.jetbrains.ui

import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.docsync.jetbrains.spring.SpringEndpoint
import com.docsync.jetbrains.spring.SpringEndpointLineMarkerProvider
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.fileTypes.UnknownFileType
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.nio.charset.StandardCharsets
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer

data class PatchPreviewGroupTab(
    val groupLabel: String,
    val endpointCount: Int,
    val target: ResolvedTarget?,
    val patchJson: String,
    val errorMessage: String? = null,
    val coverage: PatchCoverageResult? = null
) {
    val hasExportableJson: Boolean
        get() = errorMessage.isNullOrBlank() && patchJson.isNotBlank() && (coverage == null || coverage.validJson)

    val isValidForSync: Boolean
        get() = hasExportableJson && (coverage == null || coverage.isCompleteAndExact)

    fun validationIssueText(): String? {
        if (!errorMessage.isNullOrBlank()) return errorMessage
        val cov = coverage ?: return null
        if (!cov.validJson || cov.errorReason != null) {
            return cov.errorReason ?: "补丁 JSON 无效"
        }
        val parts = mutableListOf<String>()
        if (cov.ambiguousEndpoints.isNotEmpty()) {
            parts.add("存在歧义/重复模板匹配（${cov.ambiguousEndpoints.take(2).joinToString(", ")}）")
        }
        if (cov.missingEndpoints.isNotEmpty()) {
            parts.add("缺少已选接口 ${cov.missingEndpoints.size} 个（${cov.missingEndpoints.take(3).joinToString(", ")}）")
        }
        if (cov.extraEndpoints.isNotEmpty()) {
            parts.add("包含未选接口 ${cov.extraEndpoints.size} 个（${cov.extraEndpoints.take(3).joinToString(", ")}）")
        }
        return if (parts.isEmpty()) null else parts.joinToString("；")
    }
}

class PatchPreviewDialog private constructor(
    private val project: Project,
    private val titleLabel: String,
    private val groupTabs: List<PatchPreviewGroupTab>,
    private val onConfirmSync: (() -> Unit)?,
    private val hiddenSelectedCount: Int,
    private val extraScopeNote: String?,
    stateSnapshot: DocSyncSettings.State?
) : DialogWrapper(project) {

    private val settings = DocSyncSettings.getInstance(project)
    private val effectiveState = stateSnapshot?.deepCopy() ?: settings.state.deepCopy()
    private val platformName = DocSyncSettings.activePlatformDisplayName(effectiveState, project.basePath)
    private val syncDisabledReason = settings.syncDisabledReason()
    private val allGroupsValid = groupTabs.isNotEmpty() && groupTabs.all { it.isValidForSync }
    private val canSync = onConfirmSync != null && settings.isSyncTargetConfigured() && allGroupsValid

    private val viewerEditors = mutableListOf<Editor>()
    private var tabbedPane: JBTabbedPane? = null
    private var copyFeedbackTimer: Timer? = null
    private var copyJsonAction: AbstractAction? = null
    private var exportJsonAction: AbstractAction? = null

    constructor(
        project: Project,
        titleLabel: String,
        patchJson: String,
        onConfirmSync: (() -> Unit)? = null,
        target: ResolvedTarget? = null,
        extraScopeNote: String? = null,
        expectedEndpoints: List<String>? = null,
        hiddenSelectedCount: Int = 0,
        stateSnapshot: DocSyncSettings.State? = null
    ) : this(
        project = project,
        titleLabel = titleLabel,
        groupTabs = listOf(
            PatchPreviewGroupTab(
                groupLabel = target?.matchedRule ?: "默认范围",
                endpointCount = expectedEndpoints?.size ?: 1,
                target = target,
                patchJson = patchJson,
                errorMessage = null,
                coverage = expectedEndpoints?.let { DocSyncUiHelpers.validatePatchCoverage(it, patchJson) }
            )
        ),
        onConfirmSync = onConfirmSync,
        hiddenSelectedCount = hiddenSelectedCount,
        extraScopeNote = extraScopeNote,
        stateSnapshot = stateSnapshot
    )

    constructor(
        project: Project,
        endpoint: SpringEndpoint,
        patchJson: String,
        target: ResolvedTarget? = null
    ) : this(
        project = project,
        titleLabel = endpoint.key + (target?.matchedRule?.let { " [$it]" }.orEmpty()),
        patchJson = patchJson,
        onConfirmSync = {
            SpringEndpointLineMarkerProvider.syncSingleEndpoint(project, endpoint.key, target)
        },
        target = target,
        expectedEndpoints = listOf(endpoint.key)
    )

    companion object {
        fun createGrouped(
            project: Project,
            titleLabel: String,
            groups: List<PatchPreviewGroupTab>,
            onConfirmSync: (() -> Unit)?,
            hiddenSelectedCount: Int = 0,
            extraScopeNote: String? = null,
            stateSnapshot: DocSyncSettings.State? = null
        ): PatchPreviewDialog {
            return PatchPreviewDialog(
                project = project,
                titleLabel = titleLabel,
                groupTabs = groups,
                onConfirmSync = onConfirmSync,
                hiddenSelectedCount = hiddenSelectedCount,
                extraScopeNote = extraScopeNote,
                stateSnapshot = stateSnapshot
            )
        }

        internal fun resolveJsonFileType(): FileType {
            val ft = FileTypeManager.getInstance().getFileTypeByExtension("json")
            return if (ft is UnknownFileType) PlainTextFileType.INSTANCE else ft
        }

        internal fun normalizeLineEndings(text: String): String =
            text.replace("\r\n", "\n").replace('\r', '\n')

        internal fun createReadOnlyJsonViewer(project: Project, text: String): Editor {
            val doc = EditorFactory.getInstance().createDocument(normalizeLineEndings(text))
            doc.setReadOnly(true)
            val editor = EditorFactory.getInstance().createViewer(doc, project, EditorKind.MAIN_EDITOR)
            editor.settings.apply {
                isLineNumbersShown = true
                isFoldingOutlineShown = true
                isLineMarkerAreaShown = false
                isIndentGuidesShown = true
                isRightMarginShown = false
                isUseSoftWraps = false
                additionalLinesCount = 1
                additionalColumnsCount = 2
            }
            if (editor is EditorEx) {
                val ft = resolveJsonFileType()
                editor.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, ft)
                editor.setCaretVisible(true)
            }
            return editor
        }

        internal fun exportJsonToFile(project: Project, label: String, content: String) {
            if (content.isBlank()) return
            val safeName = label.replace(Regex("[^A-Za-z0-9._-]+"), "_")
                .trim('_')
                .ifBlank { "docsync-patch" }
                .take(48) + ".json"
            val descriptor = FileSaverDescriptor("导出 OpenAPI 补丁 JSON", "选择导出文件路径", "json")
            val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            val baseDir = project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }
            val wrapper = dialog.save(baseDir, safeName) ?: return
            try {
                wrapper.file.writeText(content, StandardCharsets.UTF_8)
                LocalFileSystem.getInstance().refreshAndFindFileByIoFile(wrapper.file)
                DocSyncPlatformSupport.notifyInfo(project, "导出成功", "已导出补丁到：${wrapper.file.absolutePath}")
            } catch (ex: Exception) {
                DocSyncPlatformSupport.notifyInfo(project, "导出失败", "无法写入文件：${ex.message}")
            }
        }
    }

    init {
        title = "DocSync OpenAPI 3.0.3 补丁预览 — $titleLabel"
        setOKButtonText(if (groupTabs.size > 1) "按分组同步到 $platformName" else "同步到 $platformName")
        setCancelButtonText("关闭")
        init()
        if (!canSync) {
            isOKActionEnabled = false
            val blockReason = when {
                !allGroupsValid -> "存在补丁生成失败或接口覆盖不全的分组，已禁止从残缺预览确认写入"
                !settings.isSyncTargetConfigured() ->
                    syncDisabledReason ?: "当前文档源为只读或未配置同步目标，仅支持预览、复制与导出 JSON"
                else -> "当前仅支持预览与导出"
            }
            okAction.putValue(Action.SHORT_DESCRIPTION, blockReason)
        } else {
            okAction.putValue(Action.SHORT_DESCRIPTION, "增量同步已校验通过的补丁到 $platformName")
        }
        updateLeftActionStates()
    }

    override fun getDimensionServiceKey(): String = "DocSync.PatchPreviewDialog"

    override fun createCenterPanel(): JComponent {
        val topBox = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.customLineBottom(JBColor.border())
        }

        val primaryTarget = if (groupTabs.size == 1) groupTabs.first().target else null
        val statusInfo = DocSyncUiHelpers.describeTargetStatus(
            state = effectiveState,
            projectBasePath = project.basePath,
            isDocConfigured = settings.isDocSourceConfigured(),
            isSyncConfigured = settings.isSyncTargetConfigured(),
            syncDisabledReason = syncDisabledReason,
            activeTarget = primaryTarget,
            groupedMode = groupTabs.size > 1,
            groupedCount = groupTabs.size
        )

        val bannerText = buildString {
            append(statusInfo.bannerSummary)
            if (!extraScopeNote.isNullOrBlank()) {
                append(" · $extraScopeNote")
            }
            if (hiddenSelectedCount > 0) {
                append(" · 含 $hiddenSelectedCount 个被筛选隐藏的已勾选接口")
            }
        }
        val bannerIcon = when {
            !allGroupsValid -> AllIcons.General.Error
            statusInfo.level == TargetStatusLevel.READY -> AllIcons.General.InspectionsOK
            statusInfo.level == TargetStatusLevel.READ_ONLY -> AllIcons.Nodes.Padlock
            else -> AllIcons.General.Warning
        }
        val bannerFg = when {
            !allGroupsValid -> JBColor(Color(0xC62828), Color(0xFF6B68))
            statusInfo.level == TargetStatusLevel.READY -> UIUtil.getLabelForeground()
            statusInfo.level == TargetStatusLevel.READ_ONLY -> JBColor(Color(0x6D4C00), Color(0xFFD54F))
            else -> JBColor(Color(0xB26A00), Color(0xFFC66D))
        }
        topBox.add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(6, 10)
            add(JBLabel(bannerText, bannerIcon, JBLabel.LEFT).apply {
                font = JBFont.small()
                foreground = bannerFg
                toolTipText = statusInfo.tooltipText
            }, BorderLayout.CENTER)
        })

        if (!allGroupsValid) {
            val badCount = groupTabs.count { !it.isValidForSync }
            topBox.add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(0, 10, 6, 10)
                add(JBLabel(
                    "有 $badCount/${groupTabs.size} 个分组的补丁校验未通过（生成失败或覆盖范围不一致），已禁用确认同步，请检查下方明细。",
                    AllIcons.General.Warning,
                    JBLabel.LEFT
                ).apply {
                    font = JBFont.small().asBold()
                    foreground = JBColor(Color(0xC62828), Color(0xFF6B68))
                }, BorderLayout.CENTER)
            })
        }

        val body: JComponent = if (groupTabs.size == 1) {
            buildSingleGroupPane(groupTabs.first(), showGroupTargetHeader = !groupTabs.first().isValidForSync)
        } else {
            val tabs = JBTabbedPane()
            for (tab in groupTabs) {
                val tabIcon = if (tab.isValidForSync) AllIcons.General.InspectionsOK else AllIcons.General.Error
                val tabTitle = "${tab.groupLabel} (${tab.endpointCount})"
                val pane = buildSingleGroupPane(tab, showGroupTargetHeader = true)
                tabs.addTab(tabTitle, tabIcon, pane)
            }
            tabs.addChangeListener { updateLeftActionStates() }
            tabbedPane = tabs
            tabs
        }

        return JPanel(BorderLayout()).apply {
            preferredSize = JBUI.size(860, 580)
            add(topBox, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    private fun buildSingleGroupPane(tab: PatchPreviewGroupTab, showGroupTargetHeader: Boolean): JComponent {
        val container = JPanel(BorderLayout())
        if (showGroupTargetHeader) {
            val headerCol = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = BorderFactory.createCompoundBorder(
                    JBUI.Borders.customLineBottom(JBColor.border()),
                    JBUI.Borders.empty(5, 10)
                )
            }
            val targetLines = DocSyncUiHelpers.describeEffectiveTargetLines(
                state = effectiveState,
                projectBasePath = project.basePath,
                target = tab.target
            )
            val summaryLine = "分组：${tab.groupLabel}（${tab.endpointCount} 个接口）" +
                if (targetLines.isNotEmpty()) "  ·  ${targetLines.joinToString(" | ")}" else ""
            headerCol.add(JBLabel(summaryLine).apply {
                font = JBFont.small()
                foreground = UIUtil.getContextHelpForeground()
                toolTipText = summaryLine
            })
            val issue = tab.validationIssueText()
            if (!issue.isNullOrBlank()) {
                headerCol.add(Box.createVerticalStrut(JBUI.scale(3)))
                headerCol.add(JBLabel("校验异常：$issue", AllIcons.General.Error, JBLabel.LEFT).apply {
                    font = JBFont.small().asBold()
                    foreground = JBColor(Color(0xC62828), Color(0xFF6B68))
                })
            }
            container.add(headerCol, BorderLayout.NORTH)
        }

        val centerComp: JComponent = if (!tab.errorMessage.isNullOrBlank()) {
            val errArea = JBTextArea(tab.errorMessage).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                foreground = JBColor(Color(0xC62828), Color(0xFF6B68))
                border = JBUI.Borders.empty(10, 12)
            }
            JBScrollPane(errArea).apply { border = JBUI.Borders.empty() }
        } else {
            val editor = createReadOnlyJsonViewer(project, tab.patchJson.ifBlank { "{}" })
            viewerEditors.add(editor)
            editor.component
        }
        container.add(centerComp, BorderLayout.CENTER)
        return container
    }

    private fun currentTab(): PatchPreviewGroupTab {
        val idx = tabbedPane?.selectedIndex ?: 0
        return groupTabs.getOrNull(idx) ?: groupTabs.first()
    }

    private fun updateLeftActionStates() {
        val tab = currentTab()
        val exportable = tab.hasExportableJson
        val copyLabel = if (groupTabs.size > 1) "复制当前组 JSON" else "复制 JSON"
        copyFeedbackTimer?.stop()
        copyJsonAction?.apply {
            isEnabled = exportable
            putValue(Action.NAME, copyLabel)
            putValue(
                Action.SHORT_DESCRIPTION,
                if (exportable) "复制当前分组的有效 OpenAPI JSON" else "当前分组补丁无效或生成失败，无法复制为 JSON"
            )
        }
        exportJsonAction?.apply {
            isEnabled = exportable
            putValue(
                Action.SHORT_DESCRIPTION,
                if (exportable) "导出当前分组的 OpenAPI JSON 到文件" else "当前分组补丁无效或生成失败，无法导出 .json"
            )
        }
    }

    override fun getPreferredFocusedComponent(): JComponent? {
        return viewerEditors.firstOrNull()?.contentComponent ?: super.getPreferredFocusedComponent()
    }

    override fun createActions(): Array<Action> {
        return if (onConfirmSync == null) {
            arrayOf(cancelAction)
        } else {
            super.createActions()
        }
    }

    override fun createLeftSideActions(): Array<Action> {
        val copyLabel = if (groupTabs.size > 1) "复制当前组 JSON" else "复制 JSON"
        val copyAction = object : AbstractAction(copyLabel) {
            override fun actionPerformed(e: ActionEvent?) {
                val tab = currentTab()
                if (!tab.hasExportableJson) return
                CopyPasteManager.getInstance().setContents(StringSelection(tab.patchJson))
                putValue(Action.NAME, "✓ 已复制")
                copyFeedbackTimer?.stop()
                copyFeedbackTimer = Timer(1800) {
                    putValue(Action.NAME, copyLabel)
                }.apply {
                    isRepeats = false
                    start()
                }
            }
        }
        val exportLabel = if (groupTabs.size > 1) "导出当前组 .json" else "导出 .json"
        val exportAction = object : AbstractAction(exportLabel) {
            override fun actionPerformed(e: ActionEvent?) {
                val tab = currentTab()
                if (!tab.hasExportableJson) return
                val label = if (groupTabs.size > 1) "${titleLabel}_${tab.groupLabel}" else titleLabel
                exportJsonToFile(project, label, tab.patchJson)
            }
        }
        copyJsonAction = copyAction
        exportJsonAction = exportAction
        updateLeftActionStates()
        return arrayOf(copyAction, exportAction)
    }

    override fun doOKAction() {
        if (!canSync) return
        val liveFp = DocSyncUiHelpers.computeStateFingerprint(settings.state)
        val expectedFp = DocSyncUiHelpers.computeStateFingerprint(effectiveState)
        if (liveFp != expectedFp) {
            DocSyncPlatformSupport.notifyInfo(
                project,
                "DocSync 同步已中止",
                "检测到插件文档源或模块映射配置已变更，已中止写入，请重新预览后再同步。"
            )
            doCancelAction()
            return
        }
        super.doOKAction()
        onConfirmSync?.invoke()
    }

    override fun dispose() {
        copyFeedbackTimer?.stop()
        copyFeedbackTimer = null
        for (editor in viewerEditors) {
            if (!editor.isDisposed) {
                EditorFactory.getInstance().releaseEditor(editor)
            }
        }
        viewerEditors.clear()
        super.dispose()
    }
}
